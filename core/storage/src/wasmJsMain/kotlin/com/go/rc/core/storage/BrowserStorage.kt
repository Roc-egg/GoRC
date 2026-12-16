@file:OptIn(ExperimentalEncodingApi::class, ExperimentalWasmJsInterop::class)

package com.go.rc.core.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.Promise

internal actual val storageIoDispatcher: CoroutineDispatcher = Dispatchers.Default

/**
 * 浏览器端文档存储用 IndexedDB 而不是 localStorage：安全存储的包装密钥是不可导出的 CryptoKey，
 * 只能以结构化克隆存进 IndexedDB；文档与机密放在同一个数据库里，清除站点数据时一起消失，状态一致。
 */
internal actual fun browserDocumentStore(): DocumentStore = IndexedDbDocumentStore

actual fun platformSecretStore(directories: AppDirectories?): SecretStore = WebCryptoSecretStore

/** IndexedDB 数据库 `gorc` 的 `documents` 表。 */
private object IndexedDbDocumentStore : DocumentStore {
    override suspend fun read(key: String): String? {
        requireStorageName(key)
        return GoRcIdb.docGet(key).awaitOr { IllegalStateException("读取文档 $key 失败", it) }?.toString()
    }

    override suspend fun write(
        key: String,
        value: String,
    ) {
        requireStorageName(key)
        GoRcIdb.docPut(key, value).awaitOr { IllegalStateException("写入文档 $key 失败", it) }
    }

    override suspend fun delete(key: String) {
        requireStorageName(key)
        GoRcIdb.docDelete(key).awaitOr { IllegalStateException("删除文档 $key 失败", it) }
    }
}

/**
 * Web 安全存储（docs/03 §4.1）：首次使用时生成不可导出的 AES-256-GCM CryptoKey 存入 IndexedDB 的 `keys` 表，
 * 机密用它加密（随机 12 字节 IV，附加数据绑定条目名）后存入 `secrets` 表。脚本拿不到密钥原文，
 * 但同源脚本仍可调用解密：Web 端的保护上限是浏览器的同源隔离，防不住同源的恶意脚本。
 */
private object WebCryptoSecretStore : SecretStore {
    override suspend fun get(name: String): ByteArray? {
        requireStorageName(name)
        val encoded = GoRcIdb.secretGet(name).awaitOr { SecretStoreException("读取安全存储条目 $name 失败", it) } ?: return null
        return Base64.decode(encoded.toString())
    }

    override suspend fun put(
        name: String,
        value: ByteArray,
    ) {
        requireStorageName(name)
        GoRcIdb.secretPut(name, Base64.encode(value)).awaitOr { SecretStoreException("写入安全存储条目 $name 失败", it) }
    }

    override suspend fun delete(name: String) {
        requireStorageName(name)
        GoRcIdb.secretDelete(name).awaitOr { SecretStoreException("删除安全存储条目 $name 失败", it) }
    }
}

/** 浏览器拒绝（隐私模式禁用 IndexedDB、配额不足、解密失败）时转为调用方给定的异常；消息不含数据内容。 */
private suspend fun <T : JsAny?> Promise<T>.awaitOr(error: (Throwable) -> Exception): T =
    try {
        await()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw error(e)
    }

private external interface GoRcIdbApi : JsAny {
    fun docGet(key: String): Promise<JsString?>

    fun docPut(
        key: String,
        value: String,
    ): Promise<JsAny?>

    fun docDelete(key: String): Promise<JsAny?>

    /** 返回 Base64 编码的明文；条目不存在时为 null。 */
    fun secretGet(name: String): Promise<JsString?>

    fun secretPut(
        name: String,
        base64: String,
    ): Promise<JsAny?>

    fun secretDelete(name: String): Promise<JsAny?>
}

/**
 * IndexedDB 与 WebCrypto 的 JS 实现。每个请求单独开事务：IndexedDB 事务在等待 WebCrypto 的 Promise 时会自动提交，
 * 不能跨异步步骤复用。写操作等待事务 complete 才算成功，保证落盘。字节在 Kotlin 与 JS 之间以 Base64 传递。
 */
private val GoRcIdb: GoRcIdbApi =
    js(
        """(() => {
  const DB = "gorc", VERSION = 1, WRAP_KEY = "secret-wrap";
  let dbPromise = null;
  const open = () => {
    if (!dbPromise) {
      dbPromise = new Promise((resolve, reject) => {
        const req = indexedDB.open(DB, VERSION);
        req.onupgradeneeded = () => {
          const db = req.result;
          for (const name of ["documents", "secrets", "keys"]) {
            if (!db.objectStoreNames.contains(name)) db.createObjectStore(name);
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => { dbPromise = null; reject(req.error); };
      });
    }
    return dbPromise;
  };
  const read = async (store, key) => {
    const db = await open();
    return new Promise((resolve, reject) => {
      const req = db.transaction(store, "readonly").objectStore(store).get(key);
      req.onsuccess = () => resolve(req.result === undefined ? null : req.result);
      req.onerror = () => reject(req.error);
    });
  };
  const change = async (store, fn) => {
    const db = await open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(store, "readwrite");
      fn(tx.objectStore(store));
      tx.oncomplete = () => resolve(null);
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error);
    });
  };
  const wrapKey = async () => {
    const existing = await read("keys", WRAP_KEY);
    if (existing) return existing;
    const key = await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
    try {
      await change("keys", (s) => s.add(key, WRAP_KEY));
      return key;
    } catch (e) {
      const raced = await read("keys", WRAP_KEY);
      if (raced) return raced;
      throw e;
    }
  };
  const aad = (name) => new TextEncoder().encode("gorc-secret-v1:" + name);
  const toBase64 = (bytes) => {
    let s = "";
    for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return btoa(s);
  };
  const fromBase64 = (text) => {
    const s = atob(text);
    const bytes = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) bytes[i] = s.charCodeAt(i);
    return bytes;
  };
  return {
    docGet: (key) => read("documents", key),
    docPut: (key, value) => change("documents", (s) => s.put(value, key)),
    docDelete: (key) => change("documents", (s) => s.delete(key)),
    secretGet: async (name) => {
      const entry = await read("secrets", name);
      if (!entry) return null;
      const key = await read("keys", WRAP_KEY);
      if (!key) throw new Error("wrap key missing");
      const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: entry.iv, additionalData: aad(name) }, key, entry.data);
      return toBase64(new Uint8Array(plain));
    },
    secretPut: async (name, base64) => {
      const key = await wrapKey();
      const iv = crypto.getRandomValues(new Uint8Array(12));
      const data = await crypto.subtle.encrypt({ name: "AES-GCM", iv: iv, additionalData: aad(name) }, key, fromBase64(base64));
      await change("secrets", (s) => s.put({ iv: iv, data: data }, name));
      return null;
    },
    secretDelete: (name) => change("secrets", (s) => s.delete(name)),
  };
})()""",
    )
