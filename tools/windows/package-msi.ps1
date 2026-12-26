# 打 Windows 安装包（MSI）：Compose 生成的应用目录（内置 JRE 与引擎）+ jpackage。
#
# 用法（PowerShell 7）：tools/windows/package-msi.ps1 [-Version <版本>]
#   先编译引擎：tools/native/build-windows.ps1。需要 JDK 21（JAVA_HOME）与 WiX 3。-Version 只在测试升级时用。
#
# 产物写到 build/windows/：
#   GoRC-<版本>-windows-x64-setup.msi          双击安装
#   GoRC-<版本>-windows-x64-setup.msi.sha256   SHA-256 校验值
# 文件名是应用内更新的约定（ADR-037），不能改回没有 -setup 的旧名字：0.3.0 按旧名字找安装包，它的应用内更新会把自己卸载掉却装不上新版。
#
# 不用 Compose 的 packageMsi：jpackage 生成的安装包在卸载与升级时会删掉整个安装目录，里面不是 GoRC 的文件也一起删。安装目录能由
# 用户选之后，选了“D:\软件”这样已有内容的文件夹就会丢东西，所以要改安装包的模板，而 Compose 不让换模板。
param([string]$Version)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$PSNativeCommandUseErrorActionPreference = $true

$Root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
Set-Location $Root

# 版本号唯一来源是 libs.versions.toml（docs/05 §9）。
if (-not $Version) {
    $match = Select-String -Path 'gradle/libs.versions.toml' -Pattern '^app-versionName\s*=\s*"([^"]+)"'
    if (-not $match) { throw '无法从 gradle/libs.versions.toml 读取 app-versionName' }
    $Version = $match.Matches[0].Groups[1].Value
}

$App = 'desktopApp/build/compose/binaries/main/app/GoRC'
if (-not (Test-Path "$App/GoRC.exe")) {
    Write-Host '==> 生成应用目录'
    ./gradlew.bat :desktopApp:createDistributable
}

$Out = Join-Path $Root 'build/windows'
$Work = Join-Path $Out 'work'
if (Test-Path $Work) { Remove-Item -Recurse -Force $Work }
New-Item -ItemType Directory -Force "$Work/resources" | Out-Null

# 应用靠这个文件认出自己是安装版（应用内更新、开机启动的默认值）：装在哪里由用户选，不能再看路径。免安装版里没有它。
Copy-Item -Recurse $App "$Work/GoRC"
Set-Content -Path "$Work/GoRC/app/installed-by-msi" -Value 'GoRC' -Encoding ascii

# ---- 安装包模板 ----
# 从当前 JDK 里取出原模板再加几项，不在仓库里放一份副本：JDK 升级后模板与它生成的其他部分始终配套。
& "$env:JAVA_HOME/bin/jimage" extract --dir "$Work/jdk" `
    --include 'regex:/jdk\.jpackage/jdk/jpackage/internal/resources/main\.wxs' "$env:JAVA_HOME/lib/modules"
$Template = Get-Content -Raw -Encoding utf8 "$Work/jdk/jdk.jpackage/jdk/jpackage/internal/resources/main.wxs"
$Extras = @'
    <!-- 记住装在哪里：升级时（应用内更新、手动装新版）还装到原处。 -->
    <Property Id="INSTALLDIR" Secure="yes">
      <RegistrySearch Id="GorcPreviousInstallDir" Root="HKCU" Key="Software\GoRC\Install" Name="Path" Type="raw" />
    </Property>
    <DirectoryRef Id="INSTALLDIR">
      <Component Id="GorcInstallDirRecord" Guid="*">
        <RegistryKey Root="HKCU" Key="Software\GoRC\Install">
          <RegistryValue Name="Path" Type="string" Value="[INSTALLDIR]" KeyPath="yes" />
        </RegistryKey>
      </Component>
    </DirectoryRef>
    <!-- 总是装进名为 GoRC 的文件夹：卸载时整个安装目录都会删掉，不能是用户放着别的东西的文件夹。 -->
    <CustomAction Id="GorcInstallSubfolder" Directory="INSTALLDIR" Value="[INSTALLDIR]GoRC\" />
    <InstallExecuteSequence>
      <Custom Action="GorcInstallSubfolder" Before="JpSetARPINSTALLLOCATION"><![CDATA[NOT Installed AND NOT (INSTALLDIR ~>> "\GoRC\")]]></Custom>
    </InstallExecuteSequence>
'@
# 组件要列在功能里才会安装；功能在模板里定义，不能在别处用 FeatureRef 再引用一次（LGHT0095）。
$Feature = '<ComponentGroupRef Id="Files"/>'
$End = '</Product>'
foreach ($anchor in $Feature, $End) {
    if ($Template.Split($anchor).Count -ne 2) { throw "jpackage 的 main.wxs 与预期不同（$anchor），检查 JDK 版本" }
}
$Template.Replace($Feature, "$Feature<ComponentRef Id=`"GorcInstallDirRecord`" />").Replace($End, "$Extras`n  $End") |
    Set-Content -Path "$Work/resources/main.wxs" -Encoding utf8NoBOM

# ---- 打包 ----
Write-Host "==> 打包 $Version"
# 参数放在 UTF-8 文件里：命令行上的中文会按系统代码页转换，英文系统上变成问号。反斜杠在里面是转义符，路径用正斜杠。
$Slash = $Work.Replace('\', '/')
@"
--type msi
--app-image "$Slash/GoRC"
--resource-dir "$Slash/resources"
--dest "$Slash/msi"
--name GoRC
--app-version $Version
--vendor GoRC
--description "开源、端到端加密的跨平台远程控制"
--license-file "$($Root.Replace('\', '/'))/LICENSE"
--win-per-user-install
--win-dir-chooser
--win-shortcut
--win-menu
--win-menu-group "Go远程"
--win-upgrade-uuid D6CE87F0-2FEA-4CA3-B3DC-27EFCAB338BF
--verbose
"@ | Set-Content -Path "$Work/jpackage.args" -Encoding utf8NoBOM
# 上面的升级标识跨版本不变，不得修改：改了之后新版会和旧版并存。

# 安装包里有中文（开始菜单组、说明）：jpackage 按自身 JVM 的区域设置选 WiX 的语言与代码页，英文系统的代码页 1252 放不下中文，
# 固定用简体中文（代码页 936），安装界面也随之是中文。
$Previous = $env:JAVA_TOOL_OPTIONS
$env:JAVA_TOOL_OPTIONS = '-Duser.language=zh -Duser.country=CN'
try {
    & "$env:JAVA_HOME/bin/jpackage" "@$Slash/jpackage.args" > "$Out/jpackage.log" 2>&1
} catch {
    Get-Content "$Out/jpackage.log" -Tail 80
    throw
} finally {
    $env:JAVA_TOOL_OPTIONS = $Previous
}

$Package = "GoRC-$Version-windows-x64-setup.msi"
Move-Item -Force "$Work/msi/GoRC-$Version.msi" "$Out/$Package"
$Hash = (Get-FileHash -Algorithm SHA256 "$Out/$Package").Hash.ToLower()
Set-Content -Path "$Out/$Package.sha256" -Value "$Hash  $Package" -Encoding ascii
Remove-Item -Recurse -Force $Work

Write-Host "==> 完成：$Out/$Package"
