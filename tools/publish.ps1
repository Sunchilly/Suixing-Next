# 发布：校验 CHANGELOG → 由 APK 产物生成 update.json（versionCode/sizeBytes/sha256）→ 校验同名 tag 资产 → 提交 → 打 tag → 推送
#
# 用法：
#   pwsh -File tools\publish.ps1 -VerName 5.3.2
#   pwsh -File tools\publish.ps1 -VerName 5.3.2 -SkipAssetCheck      # 首次发版、远端还没有该 tag 资产时
#   pwsh -File tools\publish.ps1 -VerName 5.3.2 -CheckAssetOnly      # 只对远端资产与本地包做一致性校验
#
# 约定：dist\Suixing-UNI-V-<版本>.apk 必须是本次要发布的那个文件；
#       清单里的三个数字全部由它现算，绝不手填。
param(
    [Parameter(Mandatory = $true)][string]$VerName,
    [string]$VerCode = "",
    [string]$Title = "",
    [int]$Retry = 3,
    [switch]$SkipAssetCheck,
    [switch]$CheckAssetOnly
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$git = "C:\Program Files\Git\cmd\git.exe"
if (-not (Test-Path $git)) { $git = (Get-Command git).Source }
Set-Location $repo

function Run($args2, [switch]$AllowFail) {
    $out = & $git -C $repo @args2 2>&1
    if ($LASTEXITCODE -ne 0 -and -not $AllowFail) { throw "git $($args2 -join ' ') 失败：$out" }
    return $out
}

# ---------- 0. 版本号唯一来源：build.gradle.kts ----------
$gradle = Get-Content -LiteralPath (Join-Path $repo 'android/app/build.gradle.kts') -Raw
$gVc = [int]([regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$gVn = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if ($gVc -le 0 -or [string]::IsNullOrWhiteSpace($gVn)) { throw "build.gradle.kts 里没读到 versionCode/versionName" }
if ($gVn -ne $VerName) { throw "版本号不一致：build.gradle.kts=$gVn，参数=$VerName（先改 build.gradle.kts 再发布）" }
if ($VerCode -and [int]$VerCode -ne $gVc) { throw "versionCode 不一致：build.gradle.kts=$gVc，参数=$VerCode" }

# ---------- 1. CHANGELOG 顶部条目 ----------
$cl = Join-Path $repo 'CHANGELOG.md'
$line = (Select-String -Path $cl -Pattern "^## v$([regex]::Escape($VerName))（" | Select-Object -First 1)
if (-not $line) { throw "CHANGELOG.md 缺少 v$VerName 条目，先补「## v$VerName（versionCode N，标题）」" }
$heading = $line.Line.TrimStart('#').Trim()
if (-not $Title) {
    $Title = if ($heading -like "v$VerName*") { $heading.Substring("v$VerName".Length).TrimStart('（', ' ', ':', '：') } else { $heading }
}
$msg = if ($heading -like "v$VerName*") { $heading } else { "v${VerName}: $heading" }

# ---------- 2. 交付包 ----------
$apk = Join-Path $repo "dist\Suixing-UNI-V-$VerName.apk"
if (-not (Test-Path $apk)) {
    $alt = Get-ChildItem -Path (Join-Path $repo 'dist') -Filter "Suixing-UNI-V-v$VerName.apk" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($alt) { $apk = $alt.FullName }
}
if (-not (Test-Path $apk)) { throw "缺少交付包：$apk（先 assembleRelease 并归档到 dist）" }
$apkItem = Get-Item $apk
$apkSha = (Get-FileHash -LiteralPath $apkItem.FullName -Algorithm SHA256).Hash.ToLower()
Write-Output "产物：$($apkItem.Name)  $($apkItem.Length) 字节  sha256=$apkSha  versionCode=$gVc"

# ---------- 3. 校验同名 tag 资产（远端已有则必须与本地包一致） ----------
function Get-TagAsset {
    $url = "https://api.github.com/repos/Sunchilly/Suixing-Key/releases/tags/v$VerName"
    try {
        $rel = Invoke-RestMethod -Uri $url -Headers @{ 'User-Agent' = 'Suixing-Publish' } -TimeoutSec 20
    } catch {
        if ("$($_.Exception.Message)" -match '404') { return $null }
        Write-Output "资产校验跳过：GitHub API 不可用（$($_.Exception.Message)）"
        return $null
    }
    if (-not $rel.assets -or $rel.assets.Count -eq 0) { return $null }
    return $rel.assets[0]
}

if (-not $SkipAssetCheck) {
    $asset = Get-TagAsset
    if ($null -ne $asset) {
        $same = $true
        if ([int64]$asset.size -ne $apkItem.Length) { $same = $false }
        if ($asset.digest -and $asset.digest -ne "sha256:$apkSha") { $same = $false }
        if (-not $same) {
            throw ("tag v$VerName 的资产与本地包不一致：远端 $($asset.name) $($asset.size) 字节 digest=$($asset.digest)；本地 $($apkItem.Length) 字节 sha256=$apkSha。" +
                "说明本地这个包不是线上那个文件，别用它覆盖清单；确属新包请先删旧 Release 再发。")
        }
        Write-Output "资产校验通过：远端 $($asset.name) 与本地包一致（$($asset.digest)）"
    } else {
        Write-Output "远端暂无 v$VerName 的 Release/资产，跳过一致性校验（首次发版属正常）"
    }
}
if ($CheckAssetOnly) { Write-Output "仅校验模式结束"; return }

# ---------- 4. 由产物生成 update/update.json ----------
$notesFile = Join-Path $env:TEMP "sx-notes-$VerName.txt"
$lines = @(); $inEntry = $false
foreach ($l in Get-Content -LiteralPath $cl) {
    if ($l -match "^## v$([regex]::Escape($VerName))（") { $inEntry = $true; continue }
    if ($inEntry -and $l -match '^## ') { break }
    if ($inEntry -and $l -match '^\s*[-*]\s+(.+)$') { $lines += $Matches[1].Trim() }
}
if ($lines.Count -gt 0) { [IO.File]::WriteAllLines($notesFile, $lines, (New-Object Text.UTF8Encoding($false))) }
$manifestArgs = @{ Apk = $apkItem.FullName; Tag = "v$VerName"; Write = $true }
if ($lines.Count -gt 0) { $manifestArgs['NotesFile'] = $notesFile }
& pwsh -NoProfile -File (Join-Path $repo 'tools/update-manifest.ps1') @manifestArgs | Out-Null
$manifest = Get-Content -LiteralPath (Join-Path $repo 'update/update.json') -Raw | ConvertFrom-Json
if ($manifest.sha256 -ne $apkSha -or [int64]$manifest.sizeBytes -ne $apkItem.Length -or $manifest.versionCode -ne $gVc) {
    throw "update.json 与产物不一致（生成后又被动过？）"
}
Write-Output "清单已生成：versionCode=$($manifest.versionCode) size=$($manifest.sizeBytes) sha256=$($manifest.sha256)"

# ---------- 5. 提交 / 打 tag / 推送 ----------
Run @('add', '-A')
& $git -C $repo diff --cached --quiet
if ($LASTEXITCODE -ne 0) {
    Run @('commit', '-q', '-m', $msg)
    Write-Output "已提交：$msg"
} else {
    Write-Output "工作区无改动，跳过提交"
}

Run @('tag', '-f', '-a', "v${VerName}", '-m', "v$VerName $Title")

function Push-WithRetry($args2) {
    for ($i = 1; $i -le $Retry; $i++) {
        $out = & $git -C $repo @args2 2>&1
        if ($LASTEXITCODE -eq 0) { return $true }
        Write-Output "推送失败（第 $i/$Retry 次）：$out"
        if ($i -lt $Retry) { Start-Sleep -Seconds (3 * $i) }
    }
    return $false
}
$okMain = Push-WithRetry @('push', 'origin', 'HEAD:main')
$okTag = Push-WithRetry @('push', '--force', 'origin', "refs/tags/v${VerName}")
if (-not ($okMain -and $okTag)) { throw "推送未完成：本地已提交并打 tag v$VerName" }

$head = (& $git -C $repo rev-parse --short HEAD).Trim()
Write-Output "已发布：$head  v$VerName（$gVc）  → origin/main（tag v$VerName）"
Write-Output "CI 出包后，用 -CheckAssetOnly 复核远端资产与本地包是否一致"
