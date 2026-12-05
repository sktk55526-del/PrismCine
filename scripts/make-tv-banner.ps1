# 生成 PrismCine Android TV 横幅 (640x360, xhdpi = 320x180dp)
Add-Type -AssemblyName System.Drawing
$out = "e:\ant\tv\android\app\src\main\res\drawable-xhdpi\tv_banner.png"
New-Item -ItemType Directory -Force (Split-Path $out) | Out-Null

$W = 640; $H = 360
$bmp = New-Object System.Drawing.Bitmap $W, $H
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.SmoothingMode = 'AntiAlias'
$g.TextRenderingHint = 'AntiAliasGridFit'
$g.InterpolationMode = 'HighQualityBicubic'

function C($a, $hex) {
    $r = [Convert]::ToInt32($hex.Substring(0,2),16)
    $gg = [Convert]::ToInt32($hex.Substring(2,2),16)
    $b = [Convert]::ToInt32($hex.Substring(4,2),16)
    return [System.Drawing.Color]::FromArgb($a, $r, $gg, $b)
}
function P($x, $y) { return New-Object System.Drawing.PointF ([single]$x), ([single]$y) }

# 背景
$rect = New-Object System.Drawing.Rectangle 0, 0, $W, $H
$bg = New-Object System.Drawing.Drawing2D.LinearGradientBrush $rect, (C 255 '1B2C4E'), (C 255 '070A12'), 30
$g.FillRectangle($bg, $rect)

# 冰蓝光晕
$gp = New-Object System.Drawing.Drawing2D.GraphicsPath
$gp.AddEllipse(-80, -140, 460, 460)
$pgb = New-Object System.Drawing.Drawing2D.PathGradientBrush $gp
$pgb.CenterColor = C 110 '7DD3FC'
$pgb.SurroundColors = @((C 0 '7DD3FC'))
$g.FillPath($pgb, $gp)

# 暖金光晕
$gp2 = New-Object System.Drawing.Drawing2D.GraphicsPath
$gp2.AddEllipse(40, 160, 320, 260)
$pgb2 = New-Object System.Drawing.Drawing2D.PathGradientBrush $gp2
$pgb2.CenterColor = C 50 'F59E0B'
$pgb2.SurroundColors = @((C 0 'F59E0B'))
$g.FillPath($pgb2, $gp2)

# 水晶棱镜（240 坐标系）
$g.TranslateTransform(-51, 0)
$g.ScaleTransform(1.5, 1.5)

$cp = New-Object System.Drawing.Drawing2D.GraphicsPath
$cp.AddBezier(74,64, 74,52, 87,45, 97,51)
$cp.AddLine(97,51, 179,106)
$cp.AddBezier(179,106, 189,112, 189,128, 179,134)
$cp.AddLine(179,134, 97,189)
$cp.AddBezier(97,189, 87,195, 74,188, 74,176)
$cp.CloseFigure()

$g.SetClip($cp)
$top = New-Object System.Drawing.Drawing2D.LinearGradientBrush (P 60 36), (P 204 120), (C 245 'FFFFFF'), (C 173 '93C5FD')
$g.FillPolygon($top, [System.Drawing.PointF[]]@((P 60 36), (P 204 120), (P 114 120)))
$left = New-Object System.Drawing.Drawing2D.LinearGradientBrush (P 60 36), (P 60 204), (C 158 '38BDF8'), (C 107 '1D4ED8')
$g.FillPolygon($left, [System.Drawing.PointF[]]@((P 60 36), (P 114 120), (P 60 204)))
$bot = New-Object System.Drawing.Drawing2D.LinearGradientBrush (P 60 120), (P 205 120), (C 209 'FDE68A'), (C 107 'F59E0B')
$g.FillPolygon($bot, [System.Drawing.PointF[]]@((P 60 204), (P 114 120), (P 204 120)))
$g.DrawLine((New-Object System.Drawing.Pen (C 166 'FFFFFF'), 1.8), 74, 54, 114, 120)
$g.DrawLine((New-Object System.Drawing.Pen (C 102 'FFFFFF'), 1.5), 74, 186, 114, 120)
$g.DrawLine((New-Object System.Drawing.Pen (C 184 'FFFFFF'), 1.8), 114, 120, 188, 120)
$g.ResetClip()

$g.DrawPath((New-Object System.Drawing.Pen (C 184 'FFFFFF'), 2.2), $cp)
$g.FillEllipse((New-Object System.Drawing.SolidBrush (C 255 'FFFFFF')), 110, 116, 8, 8)
$g.ResetTransform()

# 文字
$titleFont = New-Object System.Drawing.Font 'Segoe UI Semibold', 56, ([System.Drawing.FontStyle]::Regular), ([System.Drawing.GraphicsUnit]::Pixel)
$subFont = New-Object System.Drawing.Font 'Microsoft YaHei UI', 22, ([System.Drawing.FontStyle]::Regular), ([System.Drawing.GraphicsUnit]::Pixel)
$g.DrawString('PrismCine', $titleFont, (New-Object System.Drawing.SolidBrush (C 255 'F5F7FA')), 256, 122)
$g.DrawString('棱镜影视', $subFont, (New-Object System.Drawing.SolidBrush (C 170 'B8C0CC')), 262, 200)

$bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose()
Write-Output "BANNER_OK: $out"
