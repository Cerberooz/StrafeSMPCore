param(
    [string]$SourceArt = "$PSScriptRoot/amethyst-elytra-source.png",
    [string]$MinecraftJar = 'C:/Users/ongma/AppData/Roaming/.dawn/cache/minecraft/versions/1.21.11/1.21.11.jar'
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.IO.Compression.FileSystem
$assetRoot = [IO.Path]::GetFullPath("$PSScriptRoot/../src/main/resources/custom-items/pack/assets/strafesmpcore")
foreach ($folder in @('items','models/item','equipment','textures/item','textures/entity/equipment/wings')) {
    [IO.Directory]::CreateDirectory("$assetRoot/$folder") | Out-Null
}
function Write-JsonAsset($path, $value) {
    [IO.File]::WriteAllText("$assetRoot/$path", ($value | ConvertTo-Json -Depth 15), [Text.UTF8Encoding]::new($false))
}
# Format the generated two-icon sheet into Minecraft's square 32px inventory textures.
# This is mechanical asset preparation; the icon artwork comes from imagegen.
$source = [Drawing.Bitmap]::new($SourceArt)
for ($half = 0; $half -lt 2; $half++) {
    $minX=$source.Width; $minY=$source.Height; $maxX=-1; $maxY=-1
    $fromX=[int]($half*$source.Width/2); $untilX=[int](($half+1)*$source.Width/2)
    for($y=0;$y -lt $source.Height;$y++) { for($x=$fromX;$x -lt $untilX;$x++) {
        if ($source.GetPixel($x,$y).A -ge 64) {
            $minX=[Math]::Min($minX,$x);$maxX=[Math]::Max($maxX,$x)
            $minY=[Math]::Min($minY,$y);$maxY=[Math]::Max($maxY,$y)
        }
    }}
    if($maxX -lt 0){throw 'Generated art must have actual alpha transparency and an icon in each half'}
    $width=$maxX-$minX+1; $height=$maxY-$minY+1
    $scale=28.0/[Math]::Max($width,$height)
    $destW=[int][Math]::Round($width*$scale); $destH=[int][Math]::Round($height*$scale)
    $icon=[Drawing.Bitmap]::new(32,32)
    $graphics=[Drawing.Graphics]::FromImage($icon)
    $graphics.InterpolationMode=[Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
    $graphics.PixelOffsetMode=[Drawing.Drawing2D.PixelOffsetMode]::Half
    $graphics.DrawImage($source,[Drawing.Rectangle]::new([int]((32-$destW)/2),[int]((32-$destH)/2),$destW,$destH),$minX,$minY,$width,$height,[Drawing.GraphicsUnit]::Pixel)
    $suffix=if($half){'_broken'}else{''}
    $itemTextureName=if($half){'amethyst_elytra_broken'}else{'amethyst_glider_inventory'}
    # Keep a hand-approved icon if one is already present in the project.
    if (-not [IO.File]::Exists("$assetRoot/textures/item/$itemTextureName.png")) {
        $icon.Save("$assetRoot/textures/item/$itemTextureName.png",[Drawing.Imaging.ImageFormat]::Png)
    }
    $graphics.Dispose();$icon.Dispose()
    Write-JsonAsset "models/item/amethyst_elytra$suffix.json" @{
        parent='minecraft:item/generated'; textures=@{layer0="strafesmpcore:item/$itemTextureName"}
    }
    $wingTextureName=if($half){'amethyst_elytra_broken'}else{'amethyst_glider_wings'}
    Write-JsonAsset "equipment/amethyst_elytra$suffix.json" @{
        layers=@{wings=@(@{texture="strafesmpcore:$wingTextureName";use_player_texture=$false})}
    }
}
$source.Dispose()
Write-JsonAsset 'items/amethyst_elytra.json' @{
    model=@{type='minecraft:condition';property='minecraft:broken';
        on_false=@{type='minecraft:model';model='strafesmpcore:item/amethyst_elytra'};
        on_true=@{type='minecraft:model';model='strafesmpcore:item/amethyst_elytra_broken'}}
}
# Use the official client texture only as a UV coverage guide. Colors and facets
# below are generated afresh on that coverage; no vanilla color pixels are copied.
$archive=[IO.Compression.ZipFile]::OpenRead($MinecraftJar)
$stream=$archive.GetEntry('assets/minecraft/textures/entity/equipment/wings/elytra.png').Open()
$coverage=[Drawing.Bitmap]::new($stream)
$palette=@('#342047','#553280','#7545AC','#9963D4','#BB8AEA','#DEC0FF','#F4E8FF') | ForEach-Object {[Drawing.ColorTranslator]::FromHtml($_)}
for($broken=0;$broken -lt 2;$broken++) {
    $texture=[Drawing.Bitmap]::new(64,32)
    for($y=0;$y -lt 32;$y++){for($x=0;$x -lt 64;$x++){
        if($coverage.GetPixel($x,$y).A -eq 0){continue}
        # Alternating angular crystalline facets with diagonal pale seams.
        $facet=([int][Math]::Floor(($x+$y)/4)+[int][Math]::Floor(($x-2*$y+64)/7))%4
        $index=2+$facet
        if(($x+2*$y)%11 -eq 0){$index=6}
        if(($x+$y)%9 -eq 0){$index=1}
        if($y -le 1){$index=4}
        $color=$palette[$index]
        if($broken) {
            $crack=($x-2*$y+96)%13
            if($crack -eq 0 -or $crack -eq 1){$color=$palette[0]}
            elseif($y -gt 14 -and ($x+$y)%8 -le 1){continue}
            else{$color=[Drawing.Color]::FromArgb(255,[int]($color.R*0.7),[int]($color.G*0.7),[int]($color.B*0.8))}
        }
        $texture.SetPixel($x,$y,$color)
    }}
    $suffix=if($broken){'_broken'}else{''}
    $wingTextureName=if($broken){'amethyst_elytra_broken'}else{'amethyst_glider_wings'}
    $texture.Save("$assetRoot/textures/entity/equipment/wings/$wingTextureName.png",[Drawing.Imaging.ImageFormat]::Png)
    $texture.Dispose()
}
$coverage.Dispose();$stream.Dispose();$archive.Dispose()

# Draw a static asset preview directly from the packaged icons and wing UVs.
# Wing surfaces are a schematic rear view, not an in-game screenshot.
$preview=[Drawing.Bitmap]::new(1120,720)
$g=[Drawing.Graphics]::FromImage($preview)
$g.Clear([Drawing.ColorTranslator]::FromHtml('#10121B'))
$g.InterpolationMode=[Drawing.Drawing2D.InterpolationMode]::NearestNeighbor
$g.PixelOffsetMode=[Drawing.Drawing2D.PixelOffsetMode]::Half
$title=[Drawing.Font]::new('Segoe UI',26,[Drawing.FontStyle]::Bold)
$label=[Drawing.Font]::new('Segoe UI',14)
$small=[Drawing.Font]::new('Segoe UI',11)
$white=[Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml('#EEE8FF'))
$muted=[Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml('#A59AB8'))
$purple=[Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml('#C58AFF'))
$g.DrawString('AMETHYST ELYTRA',$title,$white,38,25)
$g.DrawString('Inventory icons + worn-wing texture preview',$label,$muted,40,77)
for($column=0;$column -lt 2;$column++){
    $baseX=40+$column*550
    $panelBrush=[Drawing.SolidBrush]::new([Drawing.ColorTranslator]::FromHtml('#1B1D2B'))
    $g.FillRectangle($panelBrush,$baseX,120,500,540);$panelBrush.Dispose()
    $suffix=if($column){'_broken'}else{''}
    $heading=if($column){'BROKEN / LOCKED'}else{'READY TO FLY'}
    $g.DrawString($heading,$label,$purple,$baseX+24,140)
    $itemTextureName=if($column){'amethyst_elytra_broken'}else{'amethyst_glider_inventory'}
    $icon=[Drawing.Bitmap]::new("$assetRoot/textures/item/$itemTextureName.png")
    $g.DrawImage($icon,[Drawing.Rectangle]::new($baseX+20,183,192,192));$icon.Dispose()
    $g.DrawString('32 x 32 item icon',$small,$muted,$baseX+22,381)
    $wingTextureName=if($column){'amethyst_elytra_broken'}else{'amethyst_glider_wings'}
    $wing=[Drawing.Bitmap]::new("$assetRoot/textures/entity/equipment/wings/$wingTextureName.png")
    # Vanilla's exposed rear wing face occupies x36..45, y2..21.
    $face=$wing.Clone([Drawing.Rectangle]::new(36,2,10,20),[Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g.DrawImage($face,[Drawing.Rectangle]::new($baseX+244,190,90,180))
    $face.RotateFlip([Drawing.RotateFlipType]::RotateNoneFlipX)
    $g.DrawImage($face,[Drawing.Rectangle]::new($baseX+339,190,90,180))
    $g.DrawString('Worn wing surfaces',$small,$muted,$baseX+246,381)
    $g.DrawImage($wing,[Drawing.Rectangle]::new($baseX+24,430,448,224))
    $g.DrawString('64 x 32 equipment UV atlas',$small,$muted,$baseX+24,408)
    $face.Dispose();$wing.Dispose()
}
$g.DrawString('Purple crystal wings  /  3s deactivation  /  10s safe repair  /  Unbreakable',$small,$muted,40,681)
$preview.Save("$PSScriptRoot/amethyst-elytra-preview.png",[Drawing.Imaging.ImageFormat]::Png)
$g.Dispose();$preview.Dispose();$title.Dispose();$label.Dispose();$small.Dispose();$white.Dispose();$muted.Dispose();$purple.Dispose()
Write-Output 'Generated inventory textures, equipment textures/models, and asset preview.'
