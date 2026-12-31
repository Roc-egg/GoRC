# 原生引擎 Windows x64 构建（docs/02 §4.4、native/README.md）：OpenSSL 3.5（MSVC 静态库）+ 引擎 gorc_engine.dll（含 JNI），
# 并运行引擎单元测试。产物汇集到 native/out/windows-x64/lib/，desktopApp 打包与 jvmTest 从那里取。
#
# 用法（PowerShell）：tools/native/build-windows.ps1 [-Debug]
# 需要：Visual Studio 2022（含“使用 C++ 的桌面开发”）、Strawberry Perl、CMake 3.25+、Ninja、JDK（JAVA_HOME）；
# 可选 NASM（OpenSSL 汇编优化，没有时以 no-asm 编译，加解密会慢一些）。
# 不在“x64 Native Tools”命令行里运行时，脚本用 vswhere 找到 vcvars64.bat 并导入编译环境。
param([switch]$Debug)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$Native = Join-Path $Root 'native'
$OpenSslSrc = Join-Path $Native 'third_party\openssl'
$Platform = 'windows-x64'
$BuildType = if ($Debug) { 'Debug' } else { 'Release' }
$Base = Join-Path $Native "build\$Platform"
$OpenSslPrefix = Join-Path $Base 'openssl'
$OpenSslWork = Join-Path $Base 'openssl-build'
$EngineWork = Join-Path $Base ("engine-" + $BuildType.ToLower())
$Out = Join-Path $Native "out\$Platform"

function Fail([string]$Message) { Write-Error "错误：$Message"; exit 1 }

# 子模块在 CI 里浅克隆且不带标签，git describe 会失败；与 build.sh 一样退回提交号。
function Describe-Revision([string]$Repo) {
    $tag = git -C $Repo describe --tags 2>$null
    if ($LASTEXITCODE -eq 0 -and $tag) { return "$tag".Trim() }
    return "$(git -C $Repo rev-parse --short HEAD)".Trim()
}
function Step([string]$Message) { Write-Host "==> [$Platform] $Message" }

if (-not (Test-Path (Join-Path $OpenSslSrc 'Configure'))) { Fail '缺少第三方源码：git submodule update --init --recursive' }

# ---- MSVC 编译环境 ----
if (-not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (-not (Test-Path $vswhere)) { Fail '找不到 Visual Studio 2022（vswhere.exe）' }
    $vs = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $vs) { Fail '找不到带 C++ 工具集的 Visual Studio' }
    $vcvars = Join-Path $vs 'VC\Auxiliary\Build\vcvars64.bat'
    Step '导入 MSVC x64 编译环境'
    cmd /c "`"$vcvars`" >nul && set" | ForEach-Object {
        if ($_ -match '^([^=]+)=(.*)$') { Set-Item -Path "env:$($Matches[1])" -Value $Matches[2] }
    }
}
foreach ($tool in 'cl.exe', 'nmake.exe', 'perl.exe', 'cmake.exe', 'ninja.exe') {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { Fail "找不到 $tool" }
}
# OpenSSL 的 Configure 必须用 Windows 原生 Perl（Strawberry），Git 自带的 MSYS Perl 生成的 makefile 不能用 nmake 构建。
if ((& perl -e 'print $^O') -ne 'MSWin32') { Fail 'PATH 中的 perl 不是 Windows 原生 Perl：安装 Strawberry Perl 并放在 Git 自带 Perl 之前' }
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'include\jni.h'))) { Fail '找不到 JDK（需要 jni.h）：设置 JAVA_HOME' }

# ---- OpenSSL ----
$revision = (git -C $OpenSslSrc rev-parse HEAD).Trim()
$stamp = Join-Path $OpenSslPrefix ".gorc-openssl-$revision"
if (Test-Path $stamp) {
    Step 'OpenSSL 已是最新'
} else {
    Step '编译 OpenSSL'
    Remove-Item -Recurse -Force $OpenSslWork, $OpenSslPrefix -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $OpenSslWork | Out-Null
    $options = @('VC-WIN64A', 'no-shared', 'no-tests', 'no-apps', 'no-docs', 'no-ui-console', 'no-legacy', 'no-module',
        'no-dso', 'no-engine', 'no-quic', 'no-comp', "--prefix=$OpenSslPrefix", "--openssldir=$OpenSslPrefix\ssl", '--libdir=lib')
    if (-not (Get-Command nasm.exe -ErrorAction SilentlyContinue)) {
        Write-Warning '未找到 NASM，OpenSSL 以 no-asm 编译（AES-GCM 等会慢一些）'
        $options += 'no-asm'
    }
    $log = Join-Path $OpenSslWork 'build.log'
    Push-Location $OpenSslWork
    try {
        & perl (Join-Path $OpenSslSrc 'Configure') @options *> $log
        if ($LASTEXITCODE -ne 0) { Get-Content $log -Tail 40; Fail "OpenSSL 配置失败，日志：$log" }
        & nmake /nologo build_libs *>> $log
        if ($LASTEXITCODE -ne 0) { Get-Content $log -Tail 40; Fail "OpenSSL 编译失败，日志：$log" }
        & nmake /nologo install_dev *>> $log
        if ($LASTEXITCODE -ne 0) { Get-Content $log -Tail 40; Fail "OpenSSL 安装失败，日志：$log" }
    } finally {
        Pop-Location
    }
    New-Item -ItemType File -Force $stamp | Out-Null
}

# ---- 引擎 ----
Step "编译引擎（$BuildType）"
$cmakeArgs = @('-S', $Native, '-B', $EngineWork, '-G', 'Ninja', "-DCMAKE_BUILD_TYPE=$BuildType",
    '-DCMAKE_C_COMPILER=cl', '-DCMAKE_CXX_COMPILER=cl',
    "-DOPENSSL_ROOT_DIR=$OpenSslPrefix", "-DOPENSSL_INCLUDE_DIR=$OpenSslPrefix\include",
    "-DOPENSSL_SSL_LIBRARY=$OpenSslPrefix\lib\libssl.lib", "-DOPENSSL_CRYPTO_LIBRARY=$OpenSslPrefix\lib\libcrypto.lib",
    '-DGORC_WITH_JNI=ON', "-DJAVA_HOME=$env:JAVA_HOME", '-DGORC_BUILD_TESTS=ON')
& cmake @cmakeArgs
if ($LASTEXITCODE -ne 0) { Fail '引擎 CMake 配置失败' }
& cmake --build $EngineWork --target gorc_engine gorc_redact_test gorc_sps_test gorc_frame_assembler_test gorc_jitter_buffer_test gorc_congestion_test gorc_loopback_test gorc_secret_test gorc_crypto_test gorc_peer_test gorc_audio_test
if ($LASTEXITCODE -ne 0) { Fail '引擎编译失败' }

Step '运行引擎单元测试'
& ctest --test-dir $EngineWork --output-on-failure
if ($LASTEXITCODE -ne 0) { Fail '引擎单元测试失败' }

Remove-Item -Recurse -Force $Out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force (Join-Path $Out 'lib') | Out-Null
Copy-Item (Join-Path $EngineWork 'gorc_engine.dll') (Join-Path $Out 'lib')
@(
    "platform=$Platform"
    "buildType=$BuildType"
    "openssl=$(Describe-Revision $OpenSslSrc)"
    "libdatachannel=$(Describe-Revision (Join-Path $Native 'third_party\libdatachannel'))"
    "engineCommit=$((git -C $Root rev-parse --short HEAD).Trim())"
) | Set-Content -Encoding utf8 (Join-Path $Out 'BUILD_INFO')
Step "完成：$(Join-Path $Out 'lib\gorc_engine.dll')"
