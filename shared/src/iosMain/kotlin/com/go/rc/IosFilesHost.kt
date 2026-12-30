package com.go.rc

import com.go.rc.files.PhotoFiles
import com.go.rc.files.PhotosAndFiles
import com.go.rc.files.SandboxFiles
import com.go.rc.files.SandboxSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * iOS 的文件能力（ADR-041）：应用只能读写自己的文件夹，它在系统的“文件”应用里显示成“Go远程”，收到的文件在里面，要发的也可以
 * 从那里放进来；别处的文件经系统的选择器复制进来。照片与视频从系统相册里取（[IosPhotoLibrary]）。[presenter] 为弹出选择器的界面。
 */
internal class IosFilesHost(
    private val presenter: () -> UIViewController?,
) : FilesHost {
    private val root = userDirectory(NSDocumentDirectory)
    private val own =
        SandboxFiles(
            Dispatchers.IO,
            NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleDisplayName") as? String ?: "GoRC",
            IosSystem,
        ) { root }
    private val library = IosPhotoLibrary()
    override val store = PhotosAndFiles(own, PhotoFiles(Dispatchers.IO, library, IosSystem, Path(NSTemporaryDirectory(), "photos")))

    override val photosBlocked = library.blocked

    override fun requestPhotos() = library.requestAccess()

    override val importer =
        FileImporter { folder ->
            val picked = pick()
            for (url in picked) url.path?.let { own.adopt(it, folder) }
            picked.isNotEmpty()
        }

    /** 选中的文件由系统先复制到应用的临时文件夹，拿到的就是自己的副本。 */
    private suspend fun pick(): List<NSURL> =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val controller = presenter()
                if (controller == null) {
                    continuation.resume(emptyList())
                    return@suspendCancellableCoroutine
                }
                val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeItem), asCopy = true)
                picker.allowsMultipleSelection = true
                val delegate = PickerDelegate(continuation)
                picker.delegate = delegate
                // 系统只弱引用代理，选完之前要有人拿着它。
                this@IosFilesHost.delegate = delegate
                controller.presentViewController(picker, animated = true, completion = null)
            }
        }.also { delegate = null }

    private var delegate: PickerDelegate? = null

    private class PickerDelegate(
        private val continuation: CancellableContinuation<List<NSURL>>,
    ) : NSObject(),
        UIDocumentPickerDelegateProtocol {
        override fun documentPicker(
            controller: UIDocumentPickerViewController,
            didPickDocumentsAtURLs: List<*>,
        ) = finish(didPickDocumentsAtURLs.filterIsInstance<NSURL>())

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = finish(emptyList())

        private fun finish(urls: List<NSURL>) {
            if (continuation.isActive) continuation.resume(urls)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal object IosSystem : SandboxSystem {
    private val files get() = NSFileManager.defaultManager

    override fun modifiedMillis(path: String): Long? =
        (
            files
                .attributesOfItemAtPath(
                    path,
                    null,
                )?.get(NSFileModificationDate) as? NSDate
        )?.let { (it.timeIntervalSince1970 * 1000).toLong() }

    override fun setModifiedMillis(
        path: String,
        millis: Long,
    ) {
        files.setAttributes(mapOf<Any?, Any?>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(millis / 1000.0)), path, null)
    }

    override fun freeBytes(path: String): Long? =
        (files.attributesOfFileSystemForPath(path, null)?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue
}
