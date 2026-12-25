package com.go.rc.update

import kotlinx.coroutines.await
import kotlin.js.Promise

/**
 * 网页版的更新（ADR-037）：看网站上现在部署的版本（webApp 构建时生成的 `version.json`，不走缓存），刷新就能用上。
 * 刷新前先把入口文件重新取一遍：它们的文件名不随版本变，直接刷新可能还用浏览器缓存里的旧文件。
 */
fun browserWebUpdate(): WebUpdate = WebUpdate(deployedVersion = { jsFetchVersion().await<JsString>().toString() }, reload = ::jsReload)

private fun jsFetchVersion(): Promise<JsString> =
    js("fetch('version.json', { cache: 'no-store' }).then((r) => { if (!r.ok) throw new Error('HTTP ' + r.status); return r.text(); })")

private fun jsReload() {
    js("Promise.allSettled(['./', 'gorc.js'].map((u) => fetch(u, { cache: 'reload' }))).then(() => location.reload())")
}
