# 构建前资源准备：把仓库真源（web/ 与 local/native/）铺到 android 模块的打包目录。
# 本地与 GitHub Actions 共用：pwsh -File tools\prepare-assets.ps1
# 私密件（应用凭证）不写入仓库，由环境变量 SX_APPKEYS_JSON 注入或本地已存在则保留。
#
# 关键：打包目录里原生库与许可材料必须是库内置原名（libcywall_wrapper.so / libdkcore.so /
# license-prod.cywall / 440ACCEE….cywall），否则原生侧按原名找不到文件，初始化会直接失败。
# 真源里原名与中性名都可存在（两者字节相同），映射表只负责把中性名落成原名。
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$assets = Join-Path $root 'android/app/src/main/assets'
$libs = Join-Path $root 'android/app/src/main/libs'

function New-Dir([string]$p) { if (-not (Test-Path $p)) { New-Item -ItemType Directory -Path $p -Force | Out-Null } }

# 真源文件名 -> 打包文件名（原生侧按原名读取）
$assetRename = @{
    'license-prod.sxkey'                                                       = 'license-prod.cywall'
    '440ACCEE28AC5E0BDC5D461F17FEFB2080D0244678B9C3E345407EBB451D2041.sxkey' = '440ACCEE28AC5E0BDC5D461F17FEFB2080D0244678B9C3E345407EBB451D2041.cywall'
}
$libRename = @{
    'libsxcark_wrapper.so' = 'libcywall_wrapper.so'
    'libsxcore.so'         = 'libdkcore.so'
}

New-Dir $assets
New-Dir $libs

# 当前车况页与桌面小组件使用 status/*.webp 静态车图；旧 GLB 模型不再打包。
# 清理历史构建目录，避免本地残留模型被 mergeAssets 带进 APK。
$legacyModelDir = Join-Path $assets '3D'
if (Test-Path -LiteralPath $legacyModelDir) {
    Remove-Item -LiteralPath $legacyModelDir -Recurse -Force
}

# 钥匙许可材料：先清掉打包目录里的旧副本，再按真源重建（避免旧命名残留）
Get-ChildItem -LiteralPath $assets -File -ErrorAction SilentlyContinue |
    Where-Object { $_.Extension -in '.cywall', '.sxkey' } |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
$nrCount = 0
$keyAssets = Join-Path $root 'local/native/assets'
if (Test-Path $keyAssets) {
    Get-ChildItem -LiteralPath $keyAssets -File -Force | ForEach-Object {
        $dstName = if ($assetRename.ContainsKey($_.Name)) { $assetRename[$_.Name] } else { $_.Name }
        Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $assets $dstName) -Force
        $nrCount++
    }
}

# 原生库：同样先清空打包目录里的 so，再从真源按原名重建
# 注意：libc++_shared.so 由 NDK 与 -DANDROID_STL=c++_shared 提供，复制进来会与 CMake 产物在
# mergeNativeLibs 阶段撞成「2 files found with path lib/arm64-v8a/libc++_shared.so」，因此跳过。
Get-ChildItem -LiteralPath $libs -Recurse -File -Filter *.so -ErrorAction SilentlyContinue |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
$libCount = 0
$libSrc = Join-Path $root 'local/native/libs'
if (Test-Path $libSrc) {
    Get-ChildItem -LiteralPath $libSrc -Recurse -File -Force | ForEach-Object {
        if ($_.Name -eq 'libc++_shared.so') { return }
        $rel = [System.IO.Path]::GetRelativePath($libSrc, $_.DirectoryName)
        $dstDir = if ($rel -eq '.') { $libs } else { Join-Path $libs $rel }
        New-Dir $dstDir
        $dstName = if ($libRename.ContainsKey($_.Name)) { $libRename[$_.Name] } else { $_.Name }
        Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $dstDir $dstName) -Force
        $libCount++
    }
}

# 应用级凭证：CI 由 Secrets 传入；本地已有文件则保留不动
$injected = $false
if ($env:SX_APPKEYS_JSON) {
    $appkeysPath = Join-Path $assets 'appkeys.json'
    [IO.File]::WriteAllText($appkeysPath, $env:SX_APPKEYS_JSON, (New-Object Text.UTF8Encoding($false)))
    $injected = $true
}

$hasKeys = Test-Path (Join-Path $assets 'appkeys.json')
$statusDir = Join-Path $assets 'status'
$statusCount = if (Test-Path -LiteralPath $statusDir) {
    @(Get-ChildItem -LiteralPath $statusDir -Filter *.webp -File).Count
} else { 0 }
Write-Host ("prepare-assets: status-webp={0} libs={1} native-assets={2} appkeys={3}{4}" -f `
    $statusCount, $libCount, $nrCount, `
    ($(if ($hasKeys) { 'present' } else { 'missing' })), ($(if ($injected) { '(injected)' } else { '' })))
