# Generates the per-tier worldgen JSON under src/main/resources/data from the
# vanilla 1.21.11 files, so they never drift from vanilla by hand-editing.
#
#   powershell -ExecutionPolicy Bypass -File tools/gen_data.ps1
#
# Needs the Minecraft server jar that Loom downloaded (run any gradle task once).
# What it changes relative to vanilla is exactly what INTEGRATION.md section 4 lists.

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $env:USERPROFILE '.gradle\caches\fabric-loom\1.21.11\minecraft-extracted_server.jar'
$tmp = Join-Path $root 'build\vanilla-data'
New-Item -ItemType Directory -Force $tmp | Out-Null
Push-Location $tmp
jar xf $jar data/minecraft/worldgen/noise_settings/overworld.json data/minecraft/dimension_type/overworld.json data/minecraft/worldgen/world_preset/normal.json
Pop-Location

$utf8 = New-Object System.Text.UTF8Encoding($false)
function Write-Json($path, $obj) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $path) | Out-Null
    [System.IO.File]::WriteAllText($path, ($obj | ConvertTo-Json -Depth 100), $utf8)
}
function Read-Json($path) { [System.IO.File]::ReadAllText($path) | ConvertFrom-Json }

$out = Join-Path $root 'src\main\resources\data'
# Height tiers. World height belongs to the dimension type, which must be a
# datapack file (it is sent to clients), so it cannot follow a slider exactly.
# The Customize screen lets the player pick any height scale and then uses the
# smallest tier that fits it. Only y1 is listed as a world type ("Resonic");
# the others are picked by the screen, or by level-type=resonic\:y2_5 on a
# dedicated server. Names y1..y4 must never change: saved worlds refer to them.
# Keep this list in sync with ResonicCustom.TIERS.
$tiers = @(1, 1.5, 2, 2.5, 3, 3.5, 4)

foreach ($s in $tiers) {
    # PLAN.md section 5. Only the TOP grows with the height scale; the bottom
    # always stays at vanilla's -64 (user's choice, 2026-11-17: deeper worlds
    # are not wanted). Deep oceans are kept above it by WorldSettings.depthCap.
    $maxY = [int]([math]::Ceiling((63 + 257 * $s) / 16.0) * 16)
    $minY = -64
    $height = $maxY - $minY
    $name = 'y' + ([string]::Format([cultureinfo]::InvariantCulture, '{0}', $s)).Replace('.', '_')   # y1, y1_5, y2 ...

    # ---- dimension type: vanilla overworld with new vertical limits ----------
    $dim = Read-Json (Join-Path $tmp 'data\minecraft\dimension_type\overworld.json')
    $dim.min_y = $minY
    $dim.height = $height
    $dim.logical_height = $height
    Write-Json (Join-Path $out "resonic\dimension_type\overworld_$name.json") $dim

    # ---- noise settings -------------------------------------------------------
    $ns = Read-Json (Join-Path $tmp 'data\minecraft\worldgen\noise_settings\overworld.json')
    $ns.noise.min_y = $minY
    $ns.noise.height = $height
    $r = $ns.noise_router

    # B = vanilla final density with "how deep below the surface" taken from us
    # (bias 8: the cave system believes the surface is 8 blocks higher, so its
    # interpolation blur can never cut below the exact surface), and the top and
    # bottom slides moved to this tier's limits.
    $b = $r.final_density | ConvertTo-Json -Depth 100 -Compress
    $sc = '{"type":"resonic:surface","scale":0.15,"bias":8.0}'
    $b = $b.Replace('"minecraft:overworld/sloped_cheese"', $sc)
    $b = $b.Replace('"from_y":-64', '"from_y":' + $minY).Replace('"to_y":-40', '"to_y":' + ($minY + 24))
    $b = $b.Replace('"from_y":240', '"from_y":' + ($maxY - 80)).Replace('"to_y":256', '"to_y":' + ($maxY - 64))
    # T = exact terrain. final = max(min(B, T), shield).
    $t = '{"type":"minecraft:squeeze","argument":{"type":"minecraft:mul","argument1":0.64,"argument2":{"type":"resonic:surface","scale":0.15,"bias":0.0}}}'
    $final = '{"type":"minecraft:max","argument1":{"type":"minecraft:min","argument1":' + $b + ',"argument2":' + $t + '},"argument2":{"type":"resonic:shield"}}'
    $r.final_density = $final | ConvertFrom-Json

    $r.preliminary_surface_level = [pscustomobject]@{ type = 'resonic:surface_level' }
    $r.depth = [pscustomobject]@{ type = 'resonic:surface'; scale = 0.0078125; bias = 0.0 }
    foreach ($slot in @('temperature', 'vegetation', 'continents', 'erosion', 'ridges')) {
        $r.$slot = [pscustomobject]@{ type = 'minecraft:flat_cache'; argument = [pscustomobject]@{ type = 'resonic:climate'; parameter = $slot } }
    }
    Write-Json (Join-Path $out "resonic\worldgen\noise_settings\overworld_$name.json") $ns

    # ---- world preset: vanilla nether and end, our overworld ------------------
    $preset = Read-Json (Join-Path $tmp 'data\minecraft\worldgen\world_preset\normal.json')
    $preset.dimensions.'minecraft:overworld' = [pscustomobject]@{
        type = "resonic:overworld_$name"
        generator = [pscustomobject]@{
            type = 'resonic:noise'
            # Vanilla's biome table, looked up with Resonic's climate (ResonicBiomeSource).
            biome_source = [pscustomobject]@{
                type = 'resonic:biomes'
                source = [pscustomobject]@{ type = 'minecraft:multi_noise'; preset = 'minecraft:overworld' }
            }
            settings = "resonic:overworld_$name"
        }
    }
    Write-Json (Join-Path $out "resonic\worldgen\world_preset\$name.json") $preset
    Write-Host "tier $name : y $minY .. $maxY (height $height)"
}

# Show ONE world type in the Create World screen.
Write-Json (Join-Path $out 'minecraft\tags\worldgen\world_preset\normal.json') ([pscustomobject]@{ values = @('resonic:y1') })
