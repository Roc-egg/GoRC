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
function Wait-Until([scriptblock]$Condition, [string]$Message) {
    $deadline = (Get-Date).AddSeconds(60)
    while (-not (& $Condition)) {
        if ((Get-Date) -gt $deadline) {
            Get-Process GoRC -ErrorAction SilentlyContinue | Format-Table Id, MainWindowHandle, MainWindowTitle, Responding | Out-Host
            Get-Content "$env:LOCALAPPDATA\GoRC\Cache\logs\gorc.log" -Tail 40 -Encoding utf8 -ErrorAction SilentlyContinue | Out-Host
            throw "等不到：$Message"
        }
        Start-Sleep -Milliseconds 300
    }
    Write-Host "  ✓ $Message"
}
# 有窗口的 GoRC。启动器会再开一个子进程，所以按名字找。
function Get-Windowed { Get-Process GoRC -ErrorAction SilentlyContinue | Where-Object MainWindowHandle -ne 0 }
# 函数返回空集合时得到的是空值，计数前都要包一层 @()。
function Measure-Windowed { @(Get-Windowed).Count }
function Measure-Running { @(Get-Process GoRC -ErrorAction SilentlyContinue).Count }
# 关闭窗口只是收起，再打开一次叫出原来的窗口（ADR-038）。
function Test-Background([string]$Directory) {
    Start-Process "$Directory\GoRC.exe"
    Wait-Until { (Measure-Windowed) -eq 1 } '打开后有窗口'
    Start-Sleep -Seconds 3
    $app = @(Get-Windowed)[0]
    $before = Measure-Running
    [void]$app.CloseMainWindow()
    Wait-Until { (Measure-Windowed) -eq 0 } '关闭后窗口收起'
    Start-Sleep -Seconds 2
    Assert ((Measure-Running) -eq $before) '收起后还在运行'
    Start-Process "$Directory\GoRC.exe"
    Wait-Until { (Measure-Windowed) -eq 1 } '再打开一次，窗口回来了'
    Assert (@(Get-Windowed)[0].Id -eq $app.Id) '还是原来的那一个'
    Wait-Until { (Measure-Running) -eq $before } '没有多开'
    Get-Process GoRC | Stop-Process -Force
    Start-Sleep -Seconds 2
}
function Assert-Removed([string]$Directory) {
    Assert (-not (Test-Path "$Directory\GoRC.exe")) "程序已从 $Directory 删除"
    Assert (-not (Test-Path $Desktop)) '桌面快捷方式已删除'
}

Write-Host '==> 默认目录'
Invoke-Msi '/i', "`"$Old`"", '/qn'
Assert-Installed $Default
Test-Background $Default
# 与应用内更新的做法一样：安装包下载在缓存目录，而缓存目录就在默认的安装目录里，升级时会一起删掉，所以先复制出来再装。
# 0.3.0 没有复制，旧版卸载了、新版却装不上（1316），因此安装包改了名字，让它找不到（package-msi.ps1）。
$Updates = New-Item -ItemType Directory -Force "$Default\Cache\updates"
$Cached = Join-Path $Updates 'update.msi'
$Copy = Join-Path ([IO.Path]::GetTempPath()) 'GoRC-update-test.msi'
Copy-Item $New $Cached
Copy-Item $Cached $Copy
Invoke-Msi '/i', "`"$Copy`"", '/passive'
Remove-Item $Copy
Assert-Installed $Default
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
