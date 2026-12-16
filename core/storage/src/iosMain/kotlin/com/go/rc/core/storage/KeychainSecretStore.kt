@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.go.rc.core.storage

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy

actual fun platformSecretStore(directories: AppDirectories?): SecretStore = KeychainSecretStore()

/**
 * iOS 安全存储：Keychain 通用密码项，`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`——
 * 开机首次解锁后可读（后台重连需要），不随备份迁移到其他设备（docs/03 §4.1）。
 *
 * 用户重签安装（ADR-022）时访问组随签名团队变化，换签名后旧条目读不到，表现为条目不存在。
 */
internal class KeychainSecretStore(
    private val service: String = SERVICE,
) : SecretStore {
    private val mutex = Mutex()

    override suspend fun get(name: String): ByteArray? =
        keychain(name) { query ->
            CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
            CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
            memScoped {
                val result = alloc<CFTypeRefVar>()
                when (val status = SecItemCopyMatching(query, result.ptr)) {
                    errSecSuccess -> (CFBridgingRelease(result.value) as NSData).toByteArray()
                    errSecItemNotFound -> null
                    else -> throw SecretStoreException("读取 Keychain 条目 $name 失败（OSStatus $status）")
                }
            }
        }

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) = keychain(name) { query ->
        // 先删后加：SecItemUpdate 不能修改可访问性属性，删掉重建最简单。
        SecItemDelete(query)
        CFDictionaryAddValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        addBridged(query, kSecValueData, value.toNSData())
        val status = SecItemAdd(query, null)
        if (status != errSecSuccess) throw SecretStoreException("写入 Keychain 条目 $name 失败（OSStatus $status）")
    }

    override suspend fun delete(name: String) =
        keychain(name) { query ->
            val status = SecItemDelete(query)
            if (status != errSecSuccess && status != errSecItemNotFound) {
                throw SecretStoreException("删除 Keychain 条目 $name 失败（OSStatus $status）")
            }
        }

    /** 构造只含类别、服务名、账户名的基础查询，交给 [block] 补充后执行；Keychain 调用可能阻塞，放到 IO 线程。 */
    private suspend fun <T> keychain(
        name: String,
        block: (CFMutableDictionaryRef) -> T,
    ): T {
        requireStorageName(name)
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val query =
                    requireNotNull(
                        CFDictionaryCreateMutable(
                            kCFAllocatorDefault,
                            0,
                            kCFTypeDictionaryKeyCallBacks.ptr,
                            kCFTypeDictionaryValueCallBacks.ptr,
                        ),
                    )
                try {
                    CFDictionaryAddValue(query, kSecClass, kSecClassGenericPassword)
                    addBridged(query, kSecAttrService, service)
                    addBridged(query, kSecAttrAccount, name)
                    block(query)
                } finally {
                    CFRelease(query)
                }
            }
        }
    }

    /** 把 Objective-C 对象放进 CF 字典：字典自行持有一份引用，这里释放桥接时多出的那份。 */
    private fun addBridged(
        dictionary: CFMutableDictionaryRef,
        key: CFStringRef?,
        value: Any,
    ) {
        val ref = CFBridgingRetain(value)
        CFDictionaryAddValue(dictionary, key, ref)
        CFRelease(ref)
    }

    private companion object {
        const val SERVICE = "com.go.rc.secret"
    }
}

private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { NSData.create(bytes = it.addressOf(0), length = size.convert()) }
    }

private fun NSData.toByteArray(): ByteArray {
    val result = ByteArray(length.toInt())
    if (result.isNotEmpty()) result.usePinned { memcpy(it.addressOf(0), bytes, length) }
    return result
}
