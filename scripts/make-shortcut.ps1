# Build desktop icon: green gradient background + white artistic "niu" character (rendered locally, no AI image needed)
# Keep this file pure ASCII; the Chinese character is embedded via unicode escape.
Add-Type -AssemblyName System.Drawing

$icoPath = 'd:\GIT\wxyd\scripts\wxyd-niu-art2.ico'
$size = 256

$bmp = New-Object System.Drawing.Bitmap($size, $size)

# rounded-corner shape + 45deg gradient from top-left (light) to bottom-right (deeper)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.SmoothingMode = 'AntiAlias'
$rect = New-Object System.Drawing.Rectangle(0, 0, $size, $size)
$rr = New-Object System.Drawing.Drawing2D.GraphicsPath
$cr = 44; $cd = 2 * $cr
$rr.AddArc(0, 0, $cd, $cd, 180, 90)
$rr.AddArc($size - $cd, 0, $cd, $cd, 270, 90)
$rr.AddArc($size - $cd, $size - $cd, $cd, $cd, 0, 90)
$rr.AddArc(0, $size - $cd, $cd, $cd, 90, 90)
$rr.CloseFigure()
$g.SetClip($rr)
$c1 = [System.Drawing.Color]::FromArgb(185, 232, 175)
$c2 = [System.Drawing.Color]::FromArgb(86, 190, 105)
$bgBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, $c1, $c2, [System.Drawing.Drawing2D.LinearGradientMode]::ForwardDiagonal)
$g.FillPath($bgBrush, $rr)

# artistic "niu": hand-drawn bent strokes (pie: short left-falling, two horizontals, long bending vertical)
# white round-cap thick strokes on a ~20deg tilt, forming a pictogram-like niu letterform
$pen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 20)
$pen.StartCap = 'Round'
$pen.EndCap = 'Round'
$pen.LineJoin = 'Round'

# whole glyph tilted
$g.TranslateTransform($size / 2, $size / 2)
$g.RotateTransform(-20)

# pie stroke (top-left, curving down-left)
$p1 = New-Object System.Drawing.Drawing2D.GraphicsPath
$p1.AddBezier(-10, -92, -40, -72, -52, -55, -60, -36)
$g.DrawPath($pen, $p1)
$p1.Dispose()

# short horizontal (gentle arc)
$p2 = New-Object System.Drawing.Drawing2D.GraphicsPath
$p2.AddBezier(-60, -34, -20, -46, 20, -46, 48, -40)
$g.DrawPath($pen, $p2)
$p2.Dispose()

# long horizontal (sweeping arc)
$p3 = New-Object System.Drawing.Drawing2D.GraphicsPath
$p3.AddBezier(-84, 12, -20, -2, 30, -2, 88, 6)
$g.DrawPath($pen, $p3)
$p3.Dispose()

# vertical stroke: starts above short horizontal, bends left at the bottom (the signature curve)
$p4 = New-Object System.Drawing.Drawing2D.GraphicsPath
$p4.AddBezier(22, -82, 26, -10, 18, 50, -24, 94)
$g.DrawPath($pen, $p4)
$p4.Dispose()

$g.ResetTransform()
$g.Dispose()

# Bitmap -> PNG bytes -> 256px PNG-frame ICO (crisp at desktop sizes)
$ms = New-Object System.IO.MemoryStream
$bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
$pngBytes = $ms.ToArray()
$ms.Dispose()
$bmp.Dispose()
# ICONDIRENTRY (16B): width=0(means 256), height=0, colorcount=0, reserved=0, planes=1, bitcount=32
$bytesInRes = [uint32]$pngBytes.Length
$entry = [byte[]](0,0,0,0,1,0,32,0) + [BitConverter]::GetBytes($bytesInRes) + [BitConverter]::GetBytes([uint32]22)
[IO.File]::WriteAllBytes($icoPath, ([byte[]](0,0,1,0,1,0)) + $entry + $pngBytes)
Write-Output "ico written: $icoPath ($([IO.FileInfo]::new($icoPath).Length) bytes)"

# validate via shell32 (same path Explorer uses)
Add-Type -MemberDefinition '[DllImport("shell32.dll")] public static extern IntPtr ExtractIcon(IntPtr hInst, string path, uint index); [DllImport("user32.dll")] public static extern bool DestroyIcon(IntPtr hIcon);' -Name Sh3 -Namespace Native
$h = [Native.Sh3]::ExtractIcon([IntPtr]::Zero, $icoPath, 0)
if ($h -ne [IntPtr]::Zero -and $h -ne [IntPtr]::Minus1) {
    Write-Output "shell can load icon: OK"
    [Native.Sh3]::DestroyIcon($h) | Out-Null
} else {
    Write-Output "shell CANNOT load icon"
}

# recreate desktop shortcut (shortcut name built via unicode escapes to keep this file ASCII-safe)
$desktop = [Environment]::GetFolderPath('Desktop')
$ws = New-Object -ComObject WScript.Shell
$lnkName = [string]([char]0x5C0F) + [char]0x6CFD + [char]0x52A9 + [char]0x624B   # xiao ze zhu shou
if (Test-Path "$desktop\WXYD.lnk") { Remove-Item "$desktop\WXYD.lnk" -Force }
# remove mojibake shortcut created earlier when the name got GBK-mangled:
# utf8-bytes of the correct name read as GBK(936) reproduce the garbled file name
$gbk = [Text.Encoding]::GetEncoding(936)
$mojibake = $gbk.GetString([Text.Encoding]::UTF8.GetBytes($lnkName))
Get-ChildItem $desktop -Filter '*.lnk' | Where-Object { $_.BaseName -eq $mojibake } | Remove-Item -Force -ErrorAction SilentlyContinue
$lnk = $ws.CreateShortcut("$desktop\$lnkName.lnk")
$lnk.TargetPath = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
$lnk.Arguments = '-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "d:\GIT\wxyd\scripts\wxyd-gui.ps1"'
$lnk.WorkingDirectory = 'd:\GIT\wxyd\scripts'
$lnk.IconLocation = "$icoPath,0"
$lnk.Description = 'Xiaoze helper one-click start (WSL + MySQL + app)'
$lnk.WindowStyle = 7
$lnk.Save()
Write-Output "shortcut: $desktop\$lnkName.lnk"
