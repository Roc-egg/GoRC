# 在干净的 Windows 上真的装一遍 MSI（CI 用）：默认目录与自选目录各走一次“安装 → 升级 → 卸载”。
#
# 用法（PowerShell 7）：tools/windows/test-msi.ps1 -Old <旧版.msi> -New <新版.msi>
# 会安装并卸载 GoRC，不要在装着 GoRC 的电脑上运行。
param(
    [Parameter(Mandatory)][string]$Old,
    [Parameter(Mandatory)][string]$New
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$Default = Join-Path $env:LOCALAPPDATA 'GoRC'
$Desktop = Join-Path ([Environment]::GetFolderPath('Desktop')) 'GoRC.lnk'
$Menu = Join-Path ([Environment]::GetFolderPath('Programs')) 'Go远程\GoRC.lnk'
$Log = Join-Path ([IO.Path]::GetTempPath()) 'gorc-msi.log'
if (Test-Path "$Default\GoRC.exe") { throw '这台电脑上装着 GoRC' }

function Invoke-Msi([string[]]$Arguments) {
    $process = Start-Process msiexec.exe -ArgumentList ($Arguments + @('/norestart', '/l*v', "`"$Log`"")) -Wait -PassThru
    if ($process.ExitCode -ne 0) {
        Select-String -Path $Log -Pattern 'Return value 3', 'Error \d{4}', 'SECREPAIR' -Context 12, 2 | Select-Object -Last 4 | Out-Host
        throw "msiexec $Arguments 退出码 $($process.ExitCode)"
    }
}
function Assert([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw "不符合预期：$Message" }
    Write-Host "  ✓ $Message"
}
function Assert-Installed([string]$Directory) {
    Assert (Test-Path "$Directory\GoRC.exe") "程序在 $Directory"
    Assert (Test-Path "$Directory\app\installed-by-msi") '认得出是安装版'
    Assert (Test-Path $Desktop) '桌面上有快捷方式'
    Assert (Test-Path $Menu) '开始菜单里有快捷方式'
    $target = (New-Object -ComObject WScript.Shell).CreateShortcut($Desktop).TargetPath
    Assert ($target -eq "$Directory\GoRC.exe") "桌面快捷方式指向 $target"
}
function Assert-Removed([string]$Directory) {
    Assert (-not (Test-Path "$Directory\GoRC.exe")) "程序已从 $Directory 删除"
    Assert (-not (Test-Path $Desktop)) '桌面快捷方式已删除'
}

Write-Host '==> 默认目录'
Invoke-Msi '/i', "`"$Old`"", '/qn'
Assert-Installed $Default
# 0.3.0 的应用内更新直接从缓存目录安装，而缓存目录就在默认的安装目录里，升级时会一起删掉。0.3.0 已经发布、改不了，
# 所以不成功也不算测试失败，只给出警告，发布说明里要写明。
$Updates = New-Item -ItemType Directory -Force "$Default\Cache\updates"
$Cached = Join-Path $Updates 'update.msi'
Copy-Item $New $Cached
try {
    Invoke-Msi '/i', "`"$Cached`"", '/passive'
    Assert-Installed $Default
    Write-Host '  ✓ 从安装目录里的缓存升级成功（0.3.0 的应用内更新）'
} catch {
    Write-Host "::warning::从安装目录里的缓存升级不成功，0.3.0 的应用内更新会失败：$_"
    Invoke-Msi '/i', "`"$New`"", '/qn'
    Assert-Installed $Default
}
Invoke-Msi '/x', "`"$New`"", '/qn'
Assert-Removed $Default

Write-Host '==> 自己选的、已有别的文件的目录'
# 不用临时目录：它可能是 RUNNER~1 这样的短路径，与快捷方式里的长路径对不上。
$Base = Join-Path $env:SystemDrive 'gorc-msi-test'
$Chosen = Join-Path $Base 'my apps'
New-Item -ItemType Directory -Force $Chosen | Out-Null
Set-Content "$Chosen\keep.txt" 'keep'
Invoke-Msi '/i', "`"$Old`"", '/qn', "INSTALLDIR=`"$Chosen`""
Assert-Installed "$Chosen\GoRC"
Invoke-Msi '/i', "`"$New`"", '/passive'
Assert-Installed "$Chosen\GoRC"
Assert (-not (Test-Path "$Default\GoRC.exe")) '升级后没有跑回默认目录'
Assert (Test-Path "$Chosen\keep.txt") '升级没有动别的文件'
Invoke-Msi '/x', "`"$New`"", '/qn'
Assert-Removed "$Chosen\GoRC"
Assert (Test-Path "$Chosen\keep.txt") '卸载没有动别的文件'
Remove-Item -Recurse -Force $Base
Write-Host '==> 全部通过'
