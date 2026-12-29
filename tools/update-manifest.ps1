# 用构建产物直接生成 update/update.json，避免手填 sizeBytes / sha256 与线上资产对不上。
#
# 用法（只打印，不落盘）：
#   pwsh -File tools\update-manifest.ps1 -Apk dist\星驭-1.0.0.apk
# 写入（发版后执行，务必先确认 APK 就是刚上传的那一个）：
#   pwsh -File tools\update-manifest.ps1 -Apk dist\星驭-1.0.0.apk -NotesFile notes.txt -Write
#
# -NotesFile 每行一条更新公告；不传则沿用仓库里现有的 notes。

param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [string]$Tag = "",
    [string]$NotesFile = "",
    [switch]$Write
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent

if (-not (Test-Path -LiteralPath $Apk)) { throw "找不到 APK：$Apk" }
$apkItem = Get-Item -LiteralPath $Apk

# 版本号唯一来源是 build.gradle.kts，清单不再手写
$gradle = Get-Content -LiteralPath (Join-Path $root 'android/app/build.gradle.kts') -Raw
$vc = [int]([regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$vn = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if ($vc -le 0 -or [string]::IsNullOrWhiteSpace($vn)) { throw "build.gradle.kts 里没读到 versionCode/versionName" }

if ([string]::IsNullOrWhiteSpace($Tag)) { $Tag = "v$vn" }

$sha = (Get-FileHash -LiteralPath $apkItem.FullName -Algorithm SHA256).Hash.ToLower()
$size = $apkItem.Length

$notes = @()
if (-not [string]::IsNullOrWhiteSpace($NotesFile)) {
    if (-not (Test-Path -LiteralPath $NotesFile)) { throw "找不到公告文件：$NotesFile" }
    $notes = Get-Content -LiteralPath $NotesFile | Where-Object { $_.Trim() -ne '' } | ForEach-Object { $_.Trim() }
} else {
    # 不传公告文件时，从 CHANGELOG 顶部这一版的「改动要点」里提（与 CI 回填同一口径）。
    # 以前这里沿用旧清单的 notes，结果每版都顶着上一版甚至更早的公告
    $clPath = Join-Path $root 'CHANGELOG.md'
    if (Test-Path -LiteralPath $clPath) {
        $cl = Get-Content -LiteralPath $clPath -Raw
        $blk = [regex]::Match($cl, '(?ms)^## .*?\n(.*?)(?=^## |\z)')
        if ($blk.Success) {
            # 优先「### 公告」（面向用户的说法），没有才退回「### 改动要点」
            $seg = [regex]::Match($blk.Groups[1].Value, '(?ms)^###?\s*公告\n(.*?)(?=^###? |\z)')
            if (-not $seg.Success) {
                $seg = [regex]::Match($blk.Groups[1].Value, '(?ms)^###?\s*改动要点\n(.*?)(?=^###? |\z)')
            }
            if ($seg.Success) {
                foreach ($line in ($seg.Groups[1].Value -split "`r?`n")) {
                    $s = $line.Trim()
                    if (-not $s.StartsWith('- ')) { continue }
                    $s = $s.Substring(2).Trim()
                    $s = ($s -replace '`([^`]*)`', '$1') -replace '\*\*', ''
                    $s = ($s -replace '\s+', ' ').Trim()
                    if ($s.Length -gt 90) { $s = $s.Substring(0, 88).TrimEnd([char[]]@('，', '。', '；', '、', ' ')) + '…' }
                    if ($s) { $notes += $s }
                }
            }
        }
    }
}
$notes = @($notes | Select-Object -First 6)
if ($notes.Count -eq 0) { $notes = @("星驭 v$vn：本次为正式版本，安装后即可使用") }

# GitHub Release 资产名会过滤非 ASCII 字符；本地归档仍保留中文文件名。
$assetName = "Suixing-$vn.apk"
$encodedAssetName = [Uri]::EscapeDataString($assetName)
$manifest = [ordered]@{
    versionCode = $vc
    versionName = $vn
    apkUrl      = "https://github.com/Sunchilly/Suixing-Next/releases/download/$Tag/$encodedAssetName"
    sizeBytes   = $size
    sha256      = $sha
    pageUrl     = "https://github.com/Sunchilly/Suixing-Next/releases"
    publishedAt = (Get-Date -Format 'yyyy-MM-dd')
    notes       = @($notes)
}

$json = $manifest | ConvertTo-Json -Depth 5
if ($Write) {
    $out = Join-Path $root 'update/update.json'
    [IO.File]::WriteAllText($out, $json + "`n", (New-Object Text.UTF8Encoding($false)))
    "written: $out"
} else {
    $json
}

"apk    : $($apkItem.Name)"
"size   : $size"
"sha256 : $sha"
"version: $vn ($vc)  tag: $Tag"
