# 星驭图标：深海军蓝底 + 冷青双箭头
# 产出：mipmap-*/ic_launcher.png、ic_launcher_bg.png、ic_launcher_fg.png
# 自适应图标主资源为 drawable/ic_launcher_*.xml；本脚本只补 legacy PNG。
param(
    [int]$MasterSize = 512,
    [string]$MasterPath = ""
)

Add-Type -AssemblyName System.Drawing.Common
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$res = Join-Path $root 'android\app\src\main\res'

function New-RoundedRectPath([double]$x, [double]$y, [double]$w, [double]$h, [double]$r) {
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = $r * 2
    $path.AddArc($x, $y, $d, $d, 180, 90)
    $path.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
    $path.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
    $path.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
    $path.CloseFigure()
    return $path
}

function Add-Chevron([System.Drawing.Graphics]$g, [double[]]$points, [double]$width, [System.Drawing.Color]$c1, [System.Drawing.Color]$c2, [double]$glowAlpha) {
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $path.AddLine($points[0], $points[1], $points[2], $points[3])
    $path.AddLine($points[2], $points[3], $points[4], $points[5])

    if ($glowAlpha -gt 0) {
        foreach ($extra in @(10.0, 5.0)) {
            $glowColor = [System.Drawing.Color]::FromArgb([int]($glowAlpha * ($extra -eq 10 ? 0.45 : 0.75)), $c2.R, $c2.G, $c2.B)
            $glowPen = New-Object System.Drawing.Pen($glowColor, [float]($width + $extra))
            $glowPen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
            $glowPen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
            $glowPen.LineJoin = [System.Drawing.Drawing2D.LineJoin]::Round
            $g.DrawPath($glowPen, $path)
            $glowPen.Dispose()
        }
    }

    $rect = New-Object System.Drawing.RectangleF([float]($points[0] - 8), [float]($points[1] - 8), [float]($points[2] - $points[0] + 24), [float]($points[5] - $points[1] + 16))
    $brush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, $c1, $c2, 55.0)
    $pen = New-Object System.Drawing.Pen($brush, [float]$width)
    $pen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
    $pen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
    $pen.LineJoin = [System.Drawing.Drawing2D.LineJoin]::Round
    $g.DrawPath($pen, $path)
    $pen.Dispose()
    $brush.Dispose()
    $path.Dispose()
}

function Draw-IconContent([System.Drawing.Graphics]$g, [bool]$rounded, [bool]$background) {
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic

    if ($background) {
        $bgRect = New-Object System.Drawing.Rectangle(0, 0, 108, 108)
        $bgBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
            $bgRect,
            [System.Drawing.ColorTranslator]::FromHtml('#0B1422'),
            [System.Drawing.ColorTranslator]::FromHtml('#050912'),
            52.0
        )
        if ($rounded) {
            $clip = New-RoundedRectPath 0 0 108 108 24
            $g.SetClip($clip)
            $g.FillPath($bgBrush, $clip)
            $clip.Dispose()
        } else {
            $g.FillRectangle($bgBrush, $bgRect)
        }
        $bgBrush.Dispose()

        $glowPath = New-Object System.Drawing.Drawing2D.GraphicsPath
        $glowPath.AddEllipse(15, 10, 78, 78)
        $glowBrush = New-Object System.Drawing.Drawing2D.PathGradientBrush($glowPath)
        $glowBrush.CenterColor = [System.Drawing.Color]::FromArgb(38, 110, 242, 200)
        $glowBrush.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 110, 242, 200))
        $g.FillPath($glowBrush, $glowPath)
        $glowBrush.Dispose()
        $glowPath.Dispose()

        $sheenBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
            (New-Object System.Drawing.Rectangle(0, 0, 108, 58)),
            [System.Drawing.Color]::FromArgb(13, 255, 255, 255),
            [System.Drawing.Color]::FromArgb(0, 255, 255, 255),
            90.0
        )
        $g.FillRectangle($sheenBrush, 0, 0, 108, 58)
        $sheenBrush.Dispose()
    }

    Add-Chevron $g @(36,42,48,54,36,66) 10.5 `
        ([System.Drawing.ColorTranslator]::FromHtml('#7898AA')) `
        ([System.Drawing.ColorTranslator]::FromHtml('#426478')) 8

    Add-Chevron $g @(54,36,72,54,54,72) 12.5 `
        ([System.Drawing.ColorTranslator]::FromHtml('#A9FFE9')) `
        ([System.Drawing.ColorTranslator]::FromHtml('#35D8B1')) 12

    $g.ResetClip()
}

function New-IconBitmap([int]$size, [bool]$rounded, [bool]$background) {
    $bmp = New-Object System.Drawing.Bitmap($size, $size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.ScaleTransform($size / 108.0, $size / 108.0)
    $g.Clear([System.Drawing.Color]::Transparent)
    Draw-IconContent $g $rounded $background
    $g.Dispose()
    return $bmp
}

$densities = [ordered]@{
    'mdpi'    = 48
    'hdpi'    = 72
    'xhdpi'   = 96
    'xxhdpi'  = 144
    'xxxhdpi' = 192
}

foreach ($density in $densities.Keys) {
    $dir = Join-Path $res ("mipmap-" + $density)
    if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }

    $full = New-IconBitmap $densities[$density] $true $true
    $full.Save((Join-Path $dir 'ic_launcher.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $full.Dispose()

    $bg = New-IconBitmap $densities[$density] $false $true
    $bg.Save((Join-Path $dir 'ic_launcher_bg.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $bg.Dispose()

    $fgSize = [int]($densities[$density] * 108 / 48)
    $fg = New-IconBitmap $fgSize $false $false
    $fg.Save((Join-Path $dir 'ic_launcher_fg.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $fg.Dispose()
}

if ($MasterPath) {
    $master = New-IconBitmap $MasterSize $true $true
    $master.Save($MasterPath, [System.Drawing.Imaging.ImageFormat]::Png)
    $master.Dispose()
}

"ICON_OK"
