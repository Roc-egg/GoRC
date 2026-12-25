package com.go.rc

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.geist_medium
import gorc.shared.generated.resources.geist_regular
import gorc.shared.generated.resources.noto_sans_sc_regular
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.preloadFont

/**
 * Web 的应用根界面：先加载随应用打包的中文字体，再显示界面（docs/02 §3.6）。
 *
 * 浏览器里的 Compose 用不了系统字体，遇到自带字体里没有的字会从 fonts.gstatic.com 按需下载 Noto 字体分片——国内可能连不上，
 * 也是一个对外请求。字体加载完之前就渲染文字会先触发这个下载，所以加载完才显示（页面背景同色，约几百毫秒）。
 * 字体是 GB2312 加界面文案的子集（tools/fonts/subset-noto-sans-sc.py），罕用字仍会走在线回退。
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun WebApp(environment: AppEnvironment) {
    val regular by preloadFont(Res.font.noto_sans_sc_regular)
    // 数字字体也先加载好，免得设备码显示出来之后再换一次字形。
    val numbers by preloadFont(Res.font.geist_regular)
    val mediumNumbers by preloadFont(Res.font.geist_medium, FontWeight.Medium)
    val font = regular ?: return
    if (numbers == null || mediumNumbers == null) return
    App(environment, FontFamily(font))
}
