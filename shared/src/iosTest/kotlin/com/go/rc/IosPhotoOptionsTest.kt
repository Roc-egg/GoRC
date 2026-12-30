package com.go.rc

import platform.Foundation.NSNumber
import platform.Foundation.valueForKey
import platform.Photos.PHFetchOptions
import platform.UIKit.UIDevice
import kotlin.test.Test
import kotlin.test.assertEquals

/** 只看接口在不在、名字有没有写错：Kotlin 的绑定里没有，写错了编译不会报。不读相册。 */
class IosPhotoOptionsTest {
    @Test
    fun namesComeWithThePhotosFromIos27() {
        val options = PHFetchOptions()
        val expected =
            UIDevice.currentDevice.systemVersion
                .substringBefore('.')
                .toInt() >= 27
        assertEquals(expected, options.prefetchNames())
        if (expected) assertEquals(true, (options.valueForKey("prefetchAssetExtendedMetadata") as? NSNumber)?.boolValue)
    }
}
