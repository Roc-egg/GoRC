package com.go.rc.system

import java.util.Base64

/**
 * 运行一段 PowerShell 的命令行。脚本以编码形式传入，路径等数据经环境变量给，都不拼进命令：用户名里有空格、引号也不会出错。
 */
internal fun powerShell(
    script: String,
    environment: Map<String, String>,
): ProcessBuilder {
    val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
    return ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encoded)
        .apply { environment().putAll(environment) }
}
