Add-Type -AssemblyName System.Drawing
$bitmap = [System.Drawing.Bitmap]::new(1080, 760)
$g = [System.Drawing.Graphics]::FromImage($bitmap)
$g.Clear([System.Drawing.ColorTranslator]::FromHtml('#17251f'))
$g.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::SingleBitPerPixelGridFit
function CenterText([string]$text,[int]$y,[int]$size,[string]$color,[bool]$bold=$false) {
    $style = if($bold){[System.Drawing.FontStyle]::Bold}else{[System.Drawing.FontStyle]::Regular}
    $font=[System.Drawing.Font]::new('Consolas',$size,$style,[System.Drawing.GraphicsUnit]::Pixel)
    $x=(1080-$g.MeasureString($text,$font).Width)/2
    $brush=[System.Drawing.SolidBrush]::new([System.Drawing.ColorTranslator]::FromHtml($color))
    $shadow=[System.Drawing.SolidBrush]::new([System.Drawing.Color]::FromArgb(190,0,0,0))
    $g.DrawString($text,$font,$shadow,$x+3,$y+3)
    $g.DrawString($text,$font,$brush,$x,$y)
    $font.Dispose();$brush.Dispose();$shadow.Dispose()
}
function CenterRuns($runs,[int]$y,[int]$size,[bool]$strong=$false) {
    $style=if($strong){[System.Drawing.FontStyle]::Bold}else{[System.Drawing.FontStyle]::Regular}
    $font=[System.Drawing.Font]::new('Consolas',$size,$style,[System.Drawing.GraphicsUnit]::Pixel)
    $format=[System.Drawing.StringFormat]::GenericTypographic
    $format.FormatFlags=$format.FormatFlags -bor [System.Drawing.StringFormatFlags]::MeasureTrailingSpaces
    $width=0
    foreach($run in $runs){$width+=$g.MeasureString($run.Text,$font,10000,$format).Width}
    $x=(1080-$width)/2
    foreach($run in $runs){
        $brush=[System.Drawing.SolidBrush]::new([System.Drawing.ColorTranslator]::FromHtml($run.Color))
        $shadow=[System.Drawing.SolidBrush]::new([System.Drawing.Color]::FromArgb(190,0,0,0))
        $g.DrawString($run.Text,$font,$shadow,$x+3,$y+3,$format)
        $g.DrawString($run.Text,$font,$brush,$x,$y,$format)
        $x+=$g.MeasureString($run.Text,$font,10000,$format).Width
        $brush.Dispose();$shadow.Dispose()
    }
    $font.Dispose()
}
$panel=[System.Drawing.SolidBrush]::new([System.Drawing.ColorTranslator]::FromHtml('#233b2d'))
$g.FillRectangle($panel,20,20,1040,345)
$g.FillRectangle($panel,20,385,1040,345)
CenterRuns @(@{Text='STRAFE';Color='#FFFFFF'},@{Text='MC';Color='#00CBFB'}) 37 22 $true
CenterRuns @(@{Text='Teleporting to ';Color='#FFFFFF'},@{Text='team home';Color='#00CBFB'}) 105 44 $true
CenterText 'Stand still!' 164 27 '#FFFFFF'
CenterRuns @(@{Text='[';Color='#FFFFFF'},@{Text='========';Color='#00CBFB'},@{Text='------------';Color='#555555'},@{Text=']  ';Color='#FFFFFF'},@{Text='3s';Color='#00CBFB'}) 290 25
CenterRuns @(@{Text='STRAFE';Color='#FFFFFF'},@{Text='MC';Color='#00CBFB'}) 402 22 $true
CenterRuns @(@{Text='Teleporting to ';Color='#FFFFFF'},@{Text='RaidBase';Color='#00CBFB'}) 470 44 $true
CenterText 'Stand still!' 529 27 '#FFFFFF'
CenterRuns @(@{Text='[';Color='#FFFFFF'},@{Text='================';Color='#00CBFB'},@{Text='----';Color='#555555'},@{Text=']  ';Color='#FFFFFF'},@{Text='1s';Color='#00CBFB'}) 655 25
CenterText 'Design mockup - progress bar appears above the hotbar in game.' 735 16 '#AAAAAA'
$bitmap.Save((Join-Path $PSScriptRoot 'team-teleport-strafe-preview.png'),[System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose();$bitmap.Dispose();$panel.Dispose()
