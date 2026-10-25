param([switch]$Disconnected)
Add-Type -AssemblyName System.Drawing
$bitmap = [System.Drawing.Bitmap]::new(1120, $(if ($Disconnected) { 1090 } else { 970 }))
$graphics = [System.Drawing.Graphics]::FromImage($bitmap)
$graphics.Clear([System.Drawing.ColorTranslator]::FromHtml('#233128'))
$graphics.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::SingleBitPerPixelGridFit
$font = [System.Drawing.Font]::new('Consolas', 19, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
$bold = [System.Drawing.Font]::new('Consolas', 19, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
function Label([string]$value, [int]$x, [int]$y, [string]$color, [bool]$strong = $false) {
    $chosen = if ($strong) { $bold } else { $font }
    $brush = [System.Drawing.SolidBrush]::new([System.Drawing.ColorTranslator]::FromHtml($color))
    $shadow = [System.Drawing.SolidBrush]::new([System.Drawing.Color]::FromArgb(180,0,0,0))
    $graphics.DrawString($value,$chosen,$shadow,$x+2,$y+2)
    $graphics.DrawString($value,$chosen,$brush,$x,$y)
    $brush.Dispose(); $shadow.Dispose()
}
$panel = [System.Drawing.SolidBrush]::new([System.Drawing.Color]::FromArgb(205,12,15,18))
$graphics.FillRectangle($panel,30,28,1060,902)
Label 'STRAFEMC' 500 45 '#00CBFB' $true
Label '12 PLAYERS ONLINE' 455 78 '#AAAAAA'
Label 'Match in progress (2:34)' 420 128 '#00CBFB'
Label '/match leave - Forfeit the match and die' 335 161 '#AAAAAA'
Label '/match draw - Request a draw' 390 194 '#AAAAAA'
Label 'TPS: 20.0 | PING: 38ms' 430 243 '#00CBFB'
Label '#2' 55 300 '#C0C0C0'
Label 'CerbsIsland' 92 300 '#FFAA00' $true
Label '[1000]' 230 300 '#55FFFF'
Label ('/' * 44) 55 332 '#FFAA00'
Label '#4 Cerberooz' 55 364 '#55FF55'
Label '[1048]' 215 364 '#55FFFF'
Label '38ms' 480 364 '#BBFF55'
Label '#9 Zoorebrec' 55 396 '#55FF55'
Label '[1000]' 215 396 '#55FFFF'
if ($Disconnected) { Label '[Offline]' 300 396 '#555555' }
Label '56s' 480 396 '#FF5555'
Label 'Spectators (1)' 610 300 '#00CBFB'
Label 'Observer' 610 332 '#FFFFFF'
Label '45ms' 1005 332 '#CFFF55'
Label '#3' 55 620 '#CD7F32'
Label 'Dew' 92 620 '#FF55FF' $true
Label '[980]' 145 620 '#55FFFF'
Label ('/' * 44) 55 652 '#FFAA00'
Label '#6 DewPlayer' 55 684 '#FF5555'
Label '[1020]' 215 684 '#55FFFF'
Label '42ms' 480 684 '#C7FF55'
Label '#8 Teammate' 55 716 '#FF5555'
Label '[990]' 215 716 '#55FFFF'
Label '51ms' 480 716 '#DFFF55'
if ($Disconnected) {
    $graphics.FillRectangle($panel,30,947,1060,100)
    Label 'STRAFEMC >>' 52 961 '#55FFFF' $true
    Label 'Zoorebrec has disconnected and will be eliminated in 60s' 196 961 '#FFFF55'
    Label "if they don't reconnect." 52 992 '#FFFF55'
    Label 'Preview mockup - countdown shown four seconds after disconnect.' 105 1056 '#CCCCCC'
} else {
    Label 'Illustrative mockup: CerbsIsland = default gold; Dew = custom purple.' 100 938 '#CCCCCC'
}
$outputName = if ($Disconnected) { 'team-tab-disconnect-preview.png' } else { 'team-tab-preview.png' }
$bitmap.Save((Join-Path $PSScriptRoot $outputName),[System.Drawing.Imaging.ImageFormat]::Png)
$graphics.Dispose(); $bitmap.Dispose(); $panel.Dispose(); $font.Dispose(); $bold.Dispose()
