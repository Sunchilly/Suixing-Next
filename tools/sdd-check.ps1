# 星驭 · SDD 自检脚本（对应 .sdd.yaml 的 checks 段）
# 用法：pwsh -File tools\sdd-check.ps1
# 退出码：0 全绿；1 有 FAIL
# 说明：界面已全原生（Kotlin + Compose），检查对象从 H5 换到 Compose 令牌；
#       存量债务走 ratchet（tools\sdd-baseline.json），只允许变少，不允许新增。
param([switch]$Quiet, [switch]$UpdateBaseline)

$ErrorActionPreference = 'Stop'
$ROOT = Split-Path -Parent $PSScriptRoot
$KT   = Join-Path $ROOT 'android\app\src\main\kotlin'
$CL   = Join-Path $ROOT 'CHANGELOG.md'
$DIST = Join-Path $ROOT 'dist'
$JAVA = Join-Path $ROOT 'android\app\src\main\java'
$BASE = Join-Path $PSScriptRoot 'sdd-baseline.json'

$baseline = if (Test-Path $BASE) { Get-Content $BASE -Raw | ConvertFrom-Json } else { [pscustomobject]@{ long_lines = 0; kt_long_lines = 0; ui_hard_radius = 0; ui_hard_color = 0 } }
$fail = 0
function Ok([string]$name, [string]$detail = '') {
    Write-Host ("  PASS  {0}{1}" -f $name, $(if ($detail) { "  $detail" } else { '' })) -ForegroundColor Green
}
function Bad([string]$name, [string]$detail = '') {
    $script:fail++
    Write-Host ("  FAIL  {0}{1}" -f $name, $(if ($detail) { "  $detail" } else { '' })) -ForegroundColor Red
}
function Section([string]$t) { if (-not $Quiet) { Write-Host "`n[$t]" -ForegroundColor Cyan } }

$ktFiles = @(Get-ChildItem $KT -Recurse -Filter *.kt)
$tokenFiles = @('SxTheme.kt', 'SxKit.kt')
function Scan([scriptblock]$pred, [string]$filter = '*.kt') {
    $hits = @()
    foreach ($f in $ktFiles) {
        if ($tokenFiles -contains $f.Name) { continue }   # 令牌定义文件本身允许字面量
        $n = 0
        foreach ($line in [System.IO.File]::ReadLines($f.FullName)) {
            $n++
            if (& $pred $line) { $hits += "$($f.Name):$n" }
        }
    }
    return , $hits
}

Section 'UI 令牌'
# 圆角只能取 SxTokens 里的值，禁止 6/9/10 这类散落数字
$hardRadius = Scan { param($l) $l -match 'RoundedCornerShape\(\s*\d+\.?\d*\.dp' }
$radiusBaseline = [int]($baseline.ui_hard_radius ?? 0)
if ($hardRadius.Count -le $radiusBaseline) { Ok '圆角只用令牌（存量棘轮）' "当前 $($hardRadius.Count) 处，基线 $radiusBaseline" } else {
    Bad '圆角只用令牌' ("新增硬编码：当前 $($hardRadius.Count) > 基线 $radiusBaseline -> " + (($hardRadius | Select-Object -First 6) -join ', '))
}

# 颜色同理：新代码不写 0xFF 十六进制字面量，统一走 SxTokens / SxUi / MaterialTheme
$hardColor = Scan { param($l) $l -match 'Color\(0x[0-9A-Fa-f]{8}\)' }
$colorBaseline = [int]($baseline.ui_hard_color ?? 0)
if ($hardColor.Count -le $colorBaseline) { Ok '颜色只用令牌（存量棘轮）' "当前 $($hardColor.Count) 处，基线 $colorBaseline" } else {
    Bad '颜色只用令牌' ("新增硬编码：当前 $($hardColor.Count) > 基线 $colorBaseline -> " + (($hardColor | Select-Object -First 6) -join ', '))
}

# 单卡分层：速览区必须由统一容器承载，不允许页面各画各的
$pages = Join-Path $KT 'com\suixing\carctrl\ui\SxTheme.kt'
if ((Test-Path $pages) -and ((Get-Content $pages -Raw) -match 'SxCard')) { Ok '单卡分层结构' } else { Bad '单卡分层结构' '缺少 SxCard 容器' }

Section '版本与记录'
$gradlePath = Join-Path $ROOT 'android\app\build.gradle.kts'
$gradleText = if (Test-Path $gradlePath) { Get-Content -LiteralPath $gradlePath -Raw } else { '' }
$gVc = [int]([regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$gVn = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if ($gVc -le 0 -or [string]::IsNullOrWhiteSpace($gVn)) {
    Bad 'Gradle 版本号' '未读到有效的 versionCode/versionName'
}

$clText = if (Test-Path $CL) { [System.IO.File]::ReadAllText($CL) } else { '' }
$topLine = ($clText -split "`r?`n" | Where-Object { $_ -match '^##\s' } | Select-Object -First 1)
$pat = '^## v(\d+\.\d+\.\d+)（versionCode (\d+)，(.+)）$'
$topVer = $null
$topCode = 0
if ($topLine -and $topLine -match $pat) {
    $topVer = $Matches[1]; $topCode = [int]$Matches[2]
    Ok 'CHANGELOG 顶部格式' "v$topVer / vc$topCode"
} else {
    Bad 'CHANGELOG 顶部格式' $(if ($topLine) { "实际: $topLine" } else { 'CHANGELOG 为空或无 ## 标题' })
}

$isDebugVersion = $gVn -match '^\d+\.\d+\.\d+\.\d+$'
$apk = $null
if ($isDebugVersion) {
    Ok '调试包四段版本号' "$gVn / $gVc"
    $unreleasedPath = Join-Path $ROOT 'docs\未发布改动.md'
    $unreleased = if (Test-Path $unreleasedPath) { Get-Content -LiteralPath $unreleasedPath -Raw } else { '' }
    if ($unreleased -match [regex]::Escape($gVn) -or $unreleased -match [string]$gVc) {
        Ok '未发布改动已记录' $gVn
    } else {
        Bad '未发布改动已记录' "docs/未发布改动.md 缺少 $gVn/$gVc"
    }
    $apk = Get-ChildItem $DIST -Filter "星驭-$gVn.apk" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($apk) { Ok '调试 APK 已归档' "$($apk.Name)  $($apk.Length) 字节" }
    else { Bad '调试 APK 已归档' "dist 下没有 星驭-$gVn.apk" }
} else {
    Ok '正式包三段版本号' "$gVn / $gVc"
    if ($topVer -eq $gVn -and $topCode -eq $gVc) {
        Ok 'CHANGELOG 与 Gradle 一致' "v$gVn / $gVc"
    } else {
        Bad 'CHANGELOG 与 Gradle 一致' "Gradle=$gVn/$gVc，CHANGELOG=$topVer/$topCode"
    }
    $apk = Get-ChildItem $DIST -Filter "星驭-$gVn.apk" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($apk) { Ok '正式 APK 已归档' "$($apk.Name)  $($apk.Length) 字节" }
    else { Bad '正式 APK 已归档' "dist 下没有 星驭-$gVn.apk" }

    $manifestPath = Join-Path $ROOT 'update\update.json'
    if (Test-Path $manifestPath) {
        $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
        $apkSha = if ($apk) { (Get-FileHash -LiteralPath $apk.FullName -Algorithm SHA256).Hash.ToLower() } else { '' }
        $manifestOk = $manifest.versionCode -eq $gVc -and $manifest.versionName -eq $gVn -and
            (-not $apk -or $manifest.sizeBytes -eq $apk.Length) -and
            (-not $apk -or $manifest.sha256 -eq $apkSha)
        if ($manifestOk) { Ok '更新清单与 APK 一致' "vc$($manifest.versionCode) / $($manifest.sizeBytes) 字节" }
        else { Bad '更新清单与 APK 一致' "manifest=$($manifest.versionName)/$($manifest.versionCode)/$($manifest.sizeBytes)；apk=$gVn/$gVc/$($apk.Length)" }
    } else {
        Bad '更新清单存在' '缺少 update/update.json'
    }
}

if ($apk) {
    $sdkRoot = $env:ANDROID_HOME
    if (-not $sdkRoot) { $sdkRoot = $env:ANDROID_SDK_ROOT }
    if (-not $sdkRoot) { $sdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $aapt2 = Get-ChildItem (Join-Path $sdkRoot 'build-tools') -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'aapt2.exe' } |
        Where-Object { Test-Path $_ } | Select-Object -First 1
    if ($aapt2) {
        $badging = & $aapt2 dump badging $apk.FullName 2>$null | Select-Object -First 1
        if ($badging -match "versionCode='$gVc'" -and $badging -match "versionName='$([regex]::Escape($gVn))'") {
            Ok 'APK 版本信息一致' $gVn
        } else {
            Bad 'APK 版本信息一致' $badging
        }
    } else {
        Write-Host '  WARN  未找到 aapt2，跳过 APK 内版本核对' -ForegroundColor Yellow
    }
}

Section '代码规范'
$long = @()
Get-ChildItem $JAVA -Recurse -Filter *.java | ForEach-Object {
    $f = $_
    $n = 0
    foreach ($line in [System.IO.File]::ReadLines($f.FullName)) {
        $n++
        if ($line.Length -gt 140) { $long += "$($f.Name):$n($($line.Length))" }
    }
}
if ($long.Count -le [int]$baseline.long_lines) {
    Ok 'Java 单行 ≤140（存量棘轮）' "当前 $($long.Count) 行超长，基线 $($baseline.long_lines)"
} else {
    Bad 'Java 单行 ≤140' ("新增超长行，当前 $($long.Count) > 基线 $($baseline.long_lines)： " + (($long | Select-Object -First 5) -join '; '))
}

$ktLong = @()
foreach ($f in $ktFiles) {
    $n = 0
    foreach ($line in [System.IO.File]::ReadLines($f.FullName)) {
        $n++
        if ($line.Length -gt 160) { $ktLong += "$($f.Name):$n($($line.Length))" }
    }
}
if ($ktLong.Count -le [int]$baseline.kt_long_lines) {
    Ok 'Kotlin 单行 ≤160（存量棘轮）' "当前 $($ktLong.Count) 行超长，基线 $($baseline.kt_long_lines)"
} else {
    Bad 'Kotlin 单行 ≤160' ("新增超长行： " + (($ktLong | Select-Object -First 5) -join '; '))
}

$todo = @(Get-ChildItem $JAVA -Recurse -Filter *.java | Select-String -Pattern 'TODO|FIXME' -CaseSensitive)
if ($todo.Count -eq 0) { Ok '无 TODO/FIXME 残留' } else { Bad '无 TODO/FIXME 残留' "$($todo.Count) 处" }

# 界面必须是原生：出现 WebView / 网页资源即视为回退
$web = @(Get-ChildItem (Join-Path $ROOT 'android\app\src\main') -Recurse -Include *.kt,*.java,*.xml -File |
    Select-String -Pattern 'android\.webkit|WebView')
if ($web.Count -eq 0) { Ok '界面无 WebView 依赖' } else { Bad '界面无 WebView 依赖' "$($web.Count) 处引用" }

$leak = @()
foreach ($p in @('local\keys\appkeys.json', 'local\signing\carctrl.jks', 'android\app\src\main\assets\appkeys.json')) {
    if (Test-Path (Join-Path $ROOT $p)) {
        git -C $ROOT ls-files --error-unmatch $p 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) { $leak += $p }
    }
}
if ($leak.Count -eq 0) { Ok '密钥/签名未入库' } else { Bad '密钥/签名未入库' ($leak -join ', ') }

if ($UpdateBaseline) {
    [pscustomobject]@{
        long_lines = $long.Count
        kt_long_lines = $ktLong.Count
        ui_hard_radius = $hardRadius.Count
        ui_hard_color = $hardColor.Count
    } | ConvertTo-Json | Set-Content $BASE -Encoding utf8
    Write-Host "`n已写入基线：$BASE" -ForegroundColor Yellow
}

Write-Host ''
if ($fail -eq 0) { Write-Host 'SDD 自检：全部通过' -ForegroundColor Green; exit 0 }
else { Write-Host "SDD 自检：$fail 项未通过" -ForegroundColor Red; exit 1 }
