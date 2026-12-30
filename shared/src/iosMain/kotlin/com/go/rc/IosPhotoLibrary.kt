@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.go.rc

import com.go.rc.core.log.Logger
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileStoreException
import com.go.rc.files.Photo
import com.go.rc.files.PhotoAlbum
import com.go.rc.files.PhotoLibrary
import com.go.rc.files.PhotoList
import com.go.rc.files.PhotoQuery
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_photos_months
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSMutableArray
import platform.Foundation.NSNumber
import platform.Foundation.NSPredicate
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSSortDescriptor
import platform.Foundation.NSURL
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForKey
import platform.Foundation.valueForKeyPath
import platform.Photos.PHAccessLevelReadWrite
import platform.Photos.PHAsset
import platform.Photos.PHAssetCollection
import platform.Photos.PHAssetCollectionChangeRequest
import platform.Photos.PHAssetCollectionSubtypeAny
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumAllHidden
import platform.Photos.PHAssetCollectionSubtypeSmartAlbumUserLibrary
import platform.Photos.PHAssetCollectionTypeAlbum
import platform.Photos.PHAssetCollectionTypeSmartAlbum
import platform.Photos.PHAssetCreationRequest
import platform.Photos.PHAssetMediaTypeVideo
import platform.Photos.PHAssetResource
import platform.Photos.PHAssetResourceCreationOptions
import platform.Photos.PHAssetResourceManager
import platform.Photos.PHAssetResourceRequestOptions
import platform.Photos.PHAssetResourceTypeFullSizePhoto
import platform.Photos.PHAssetResourceTypeFullSizeVideo
import platform.Photos.PHAssetResourceTypePhoto
import platform.Photos.PHAssetResourceTypeVideo
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHAuthorizationStatusNotDetermined
import platform.Photos.PHCollectionEditOperationAddContent
import platform.Photos.PHFetchOptions
import platform.Photos.PHFetchResult
import platform.Photos.PHPhotoLibrary
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UIKit.UIApplicationState
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.UniformTypeIdentifiers.UTTypeMovie
import platform.UniformTypeIdentifiers.conformsToType
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * iOS 的系统相册（ADR-041，docs/02 §3.2）。照片不是文件：名字、大小在“资源”里，内容要请系统写出来，存进去也要由系统来做。
 */
internal class IosPhotoLibrary : PhotoLibrary {
    private val log = Logger("photos")
    private val mutableBlocked = MutableStateFlow(false)

    /** 有人想看，而系统还没有允许。 */
    val blocked: StateFlow<Boolean> = mutableBlocked.asStateFlow()

    override suspend fun ensureAccess() {
        // 应用在后台时系统的窗口弹不出来，等用户回到 GoRC 再点。
        if (status() == PHAuthorizationStatusNotDetermined && withContext(Dispatchers.Main) { isActive() }) ask()
        mutableBlocked.value = !isAllowed()
        if (mutableBlocked.value) throw FileStoreException(FileProblem.NO_ACCESS)
    }

    /** 从界面上的“去允许”来，在主线程上调用。拒绝过的系统不会再问，只能去设置里打开。 */
    fun requestAccess() {
        if (status() == PHAuthorizationStatusNotDetermined) {
            PHPhotoLibrary.requestAuthorizationForAccessLevel(PHAccessLevelReadWrite) { mutableBlocked.value = !isAllowed() }
            return
        }
        val settings = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
        UIApplication.sharedApplication.openURL(settings, emptyMap<Any?, Any>(), null)
    }

    private fun status() = PHPhotoLibrary.authorizationStatusForAccessLevel(PHAccessLevelReadWrite)

    /** 用户只选了部分照片时，就只看得到那些。 */
    private fun isAllowed() = status().let { it == PHAuthorizationStatusAuthorized || it == PHAuthorizationStatusLimited }

    private fun isActive() = UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive

    private suspend fun ask() =
        suspendCancellableCoroutine { continuation ->
            PHPhotoLibrary.requestAuthorizationForAccessLevel(
                PHAccessLevelReadWrite,
            ) { if (continuation.isActive) continuation.resume(Unit) }
        }

    override suspend fun monthsTitle(): String = getString(Res.string.files_photos_months)

    override fun albums(): List<PhotoAlbum> {
        val collections =
            listOf(PHAssetCollectionTypeSmartAlbum, PHAssetCollectionTypeAlbum).flatMap { type ->
                PHAssetCollection.fetchAssetCollectionsWithType(type, PHAssetCollectionSubtypeAny, null).items<PHAssetCollection>()
            }
        return collections
            // 用户藏起来的不列；没有公开的种类（“最近删除”）编号很大，也不列。
            .filter { it.assetCollectionSubtype != PHAssetCollectionSubtypeSmartAlbumAllHidden && it.isPublic() }
            .sortedBy { if (it.assetCollectionSubtype == PHAssetCollectionSubtypeSmartAlbumUserLibrary) 0 else 1 }
            .mapNotNull { collection ->
                val found = PHAsset.fetchAssetsInAssetCollection(collection, newestFirst(limit = 1))
                val newest = found.items<PHAsset>().firstOrNull() ?: return@mapNotNull null
                PhotoAlbum(collection.localIdentifier, collection.localizedTitle ?: "Album", newest.taken(), collection.canAdd())
            }
    }

    override suspend fun takenTimes(): List<Long> {
        val started = TimeSource.Monotonic.markNow()
        val assets = PHAsset.fetchAssetsWithOptions(newestFirst())
        val times = mutableListOf<Long>()
        assets.each { asset ->
            asset.taken()?.let { times += it }
            true
        }
        log.i { "按月份：${assets.count} 张，用时 ${started.elapsedNow().inWholeMilliseconds} ms" }
        return times
    }

    override suspend fun photos(
        query: PhotoQuery,
        limit: Int,
    ): PhotoList {
        val started = TimeSource.Monotonic.markNow()
        val options = newestFirst(limit + 1)
        val bulk = options.prefetchNames()
        val assets =
            when (query) {
                is PhotoQuery.Album -> {
                    PHAsset.fetchAssetsInAssetCollection(collection(query.id), options)
                }

                is PhotoQuery.Taken -> {
                    options.predicate =
                        NSPredicate.predicateWithFormat(
                            "creationDate >= %@ AND creationDate < %@",
                            argumentArray = listOf(query.from.toDate(), query.until.toDate()),
                        )
                    PHAsset.fetchAssetsWithOptions(options)
                }
            }
        val photos = mutableListOf<Photo>()
        val sources = mutableListOf<PHAsset>()
        var seen = 0uL
        assets.each { asset ->
            seen += 1uL
            val name = (if (bulk) asset.bulkName() else null) ?: asset.parts()?.name
            if (name != null) {
                photos += Photo(asset.localIdentifier, name, size = null, asset.taken())
                sources += asset
            }
            // 旧系统只能逐张问名字，几千张要很久：先把来得及的给出去。
            photos.size < limit && started.elapsedNow() < NAMES_LIMIT
        }
        val named = started.elapsedNow()
        val sized = if (HAS_SIZE) fillSizes(photos, sources) else 0
        log.i {
            "相册：列出 ${photos.size} 张，名字 ${named.inWholeMilliseconds} ms，问到 $sized 张的大小，共 ${started.elapsedNow().inWholeMilliseconds} ms"
        }
        return PhotoList(photos, truncated = seen < assets.count)
    }

    /** 大小没有批量的接口：从最新的问起，到时间就停，剩下的不显示大小。 */
    private suspend fun fillSizes(
        photos: MutableList<Photo>,
        sources: List<PHAsset>,
    ): Int {
        val started = TimeSource.Monotonic.markNow()
        for ((index, asset) in sources.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (started.elapsedNow() > SIZES_LIMIT) return index
            autoreleasepool { photos[index] = photos[index].run { Photo(id, name, asset.parts()?.shown?.bytes(), taken) } }
        }
        return sources.size
    }

    override suspend fun size(id: String): Long? = asset(id)?.parts()?.shown?.bytes()

    override fun accepts(name: String): Boolean {
        val type = UTType.typeWithFilenameExtension(name.substringAfterLast('.', "")) ?: return false
        return type.conformsToType(UTTypeImage) || type.conformsToType(UTTypeMovie)
    }

    override suspend fun export(
        id: String,
        file: String,
    ) {
        val resource = asset(id)?.parts()?.shown ?: throw FileStoreException(FileProblem.NOT_FOUND)
        val options = PHAssetResourceRequestOptions().apply { networkAccessAllowed = true }
        val error =
            suspendCancellableCoroutine { continuation ->
                PHAssetResourceManager.defaultManager().writeDataForAssetResource(
                    resource,
                    NSURL.fileURLWithPath(file),
                    options,
                ) { continuation.finish(it) }
            }
        if (error != null) fail("导出", error, FileProblem.READ_FAILED)
    }

    override suspend fun save(
        file: String,
        album: String,
    ) {
        val collection = collection(album)
        val url = NSURL.fileURLWithPath(file)
        val isVideo = UTType.typeWithFilenameExtension(file.substringAfterLast('.', ""))?.conformsToType(UTTypeMovie) == true
        val error =
            suspendCancellableCoroutine { continuation ->
                PHPhotoLibrary.sharedPhotoLibrary().performChanges(
                    changeBlock = {
                        val request = PHAssetCreationRequest.creationRequestForAsset()
                        val type = if (isVideo) PHAssetResourceTypeVideo else PHAssetResourceTypePhoto
                        request.addResourceWithType(
                            type,
                            fileURL = url,
                            options =
                                PHAssetResourceCreationOptions().apply {
                                    shouldMoveFile =
                                        true
                                },
                        )
                        // “最近项目”里总有全部照片，不用另外放。
                        val created = request.placeholderForCreatedAsset
                        if (collection.assetCollectionType == PHAssetCollectionTypeAlbum && created != null) {
                            PHAssetCollectionChangeRequest
                                .changeRequestForAssetCollection(collection)
                                ?.addAssets(NSMutableArray().apply { addObject(created) })
                        }
                    },
                    completionHandler = { done, error ->
                        continuation.finish(
                            if (done) {
                                null
                            } else {
                                error
                                    ?: NSError.errorWithDomain("GoRC", 0, null)
                            },
                        )
                    },
                )
            }
        if (error != null) fail("存入", error, FileProblem.WRITE_FAILED)
    }

    private fun CancellableContinuation<NSError?>.finish(error: NSError?) {
        if (isActive) resume(error)
    }

    /** 系统的说明里可能带着文件名，只记错误码。 */
    private fun fail(
        what: String,
        error: NSError,
        problem: FileProblem,
    ): Nothing {
        log.w { "照片没有$what（${error.domain} ${error.code}）" }
        throw FileStoreException(problem)
    }

    private fun asset(id: String): PHAsset? = PHAsset.fetchAssetsWithLocalIdentifiers(listOf(id), null).items<PHAsset>().firstOrNull()

    private fun collection(id: String): PHAssetCollection =
        PHAssetCollection.fetchAssetCollectionsWithLocalIdentifiers(listOf(id), null).items<PHAssetCollection>().firstOrNull()
            ?: throw FileStoreException(FileProblem.NOT_FOUND)

    private fun newestFirst(limit: Int = 0) =
        PHFetchOptions().apply {
            sortDescriptors = listOf(NSSortDescriptor.sortDescriptorWithKey("creationDate", ascending = false))
            fetchLimit = limit.toULong()
        }

    private fun PHAssetCollection.isPublic() =
        assetCollectionSubtype < PRIVATE_SUBTYPES || assetCollectionSubtype == PHAssetCollectionSubtypeAny

    private fun PHAssetCollection.canAdd() =
        assetCollectionSubtype == PHAssetCollectionSubtypeSmartAlbumUserLibrary ||
            (assetCollectionType == PHAssetCollectionTypeAlbum && canPerformEditOperation(PHCollectionEditOperationAddContent))

    private fun PHAsset.taken(): Long? = creationDate?.let { (it.timeIntervalSince1970 * 1000).toLong() }

    private fun Long.toDate() = NSDate.dateWithTimeIntervalSince1970(this / 1000.0)

    /** 一张照片的原件，与在相册里看到的样子（编辑过的为编辑后的那一份）。每问一次系统都要几毫秒，所以一起取。 */
    private class Parts(
        val original: PHAssetResource,
        val shown: PHAssetResource,
    ) {
        /** 编辑后的都叫 FullSizeRender，用原件的名字配上它自己的扩展名（HEIC 编辑后可能变成 JPG）。 */
        val name: String
            get() {
                val extension = shown.originalFilename.substringAfterLast('.', "")
                val whole = original.originalFilename
                return if (original == shown || extension.isEmpty()) whole else "${whole.substringBeforeLast('.')}.$extension"
            }
    }

    private fun PHAsset.parts(): Parts? {
        val all = PHAssetResource.assetResourcesForAsset(this).filterIsInstance<PHAssetResource>()
        val video = mediaType == PHAssetMediaTypeVideo
        val original =
            all.firstOrNull { it.type == if (video) PHAssetResourceTypeVideo else PHAssetResourceTypePhoto } ?: all.firstOrNull()
                ?: return null
        val edited = all.firstOrNull { it.type == if (video) PHAssetResourceTypeFullSizeVideo else PHAssetResourceTypeFullSizePhoto }
        return Parts(original, edited ?: original)
    }

    /** 取照片时已经一起取来的名字，不用再问系统。编辑过的扩展名可能变了，按现在的格式改。 */
    private fun PHAsset.bulkName(): String? {
        val name = (valueForKeyPath("extendedMetadata.originalFilename") as? String)?.takeIf { it.isNotBlank() } ?: return null
        if (!hasAdjustments) return name
        val type = if (respondsToSelector(NSSelectorFromString("contentType"))) valueForKey("contentType") as? UTType else null
        // 说不准时逐张问，扩展名错了在 Windows 上打不开。
        if (type == null) return null
        if (UTType.typeWithFilenameExtension(name.substringAfterLast('.', "")) == type) return name
        val extension = type.preferredFilenameExtension?.let { if (it == "jpeg") "jpg" else it } ?: return null
        return "${name.substringBeforeLast('.')}.$extension"
    }

    /** 依次处理，[block] 返回 false 时停下。逐张放掉临时对象：几千张攒到最后才放会占很多内存。 */
    private suspend inline fun PHFetchResult.each(block: (PHAsset) -> Boolean) {
        for (index in 0uL until count) {
            if (index % 64uL == 0uL) currentCoroutineContext().ensureActive()
            if (!autoreleasepool { block(objectAtIndex(index) as PHAsset) }) return
        }
    }

    /** iOS 27 起才有公开的接口，Kotlin 自带的绑定里还没有它。 */
    private fun PHAssetResource.bytes(): Long? = if (HAS_SIZE) (valueForKey("dataSize") as? NSNumber)?.longLongValue else null

    private inline fun <reified T : Any> PHFetchResult.items(): List<T> = (0uL until count).mapNotNull { objectAtIndex(it) as? T }

    private companion object {
        const val PRIVATE_SUBTYPES = 1_000_000L
        val NAMES_LIMIT = 20.seconds
        val SIZES_LIMIT = 1.5.seconds
        val HAS_SIZE = PHAssetResource.instancesRespondToSelector(NSSelectorFromString("dataSize"))
    }
}

/** iOS 27 起取照片时可以把文件名一起取来，省得逐张去问；返回系统支不支持。Kotlin 自带的绑定里还没有这个接口。 */
internal fun PHFetchOptions.prefetchNames(): Boolean {
    if (!respondsToSelector(NSSelectorFromString("setPrefetchAssetExtendedMetadata:"))) return false
    setValue(NSNumber(bool = true), forKey = "prefetchAssetExtendedMetadata")
    return true
}
