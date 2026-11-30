$CommonFiles = @(
    'plugins/EternalCourtVault/categories.yml'
    'plugins/HuskSync/messages-zh-cn.yml'
    'plugins/Quests/categories.yml'
    'plugins/Symphony/config.yml', 'plugins/Symphony/combat-power.yml',
    'plugins/Symphony/display.yml', 'plugins/Symphony/language.yml',
    'plugins/Overture/config.yml', 'plugins/Overture/drop-labels.yml',
    'plugins/Overture/language.yml', 'plugins/Overture/rarity.yml'
)
$CommonTrees = @(
    'plugins/MythicMobs/DropTables', 'plugins/MythicMobs/Items', 'plugins/MythicMobs/Mobs',
    'plugins/MythicMobs/RandomSpawns', 'plugins/MythicMobs/Skills',
    'plugins/Overture/items', 'plugins/Overture/displays',
    'plugins/Symphony/advanced', 'plugins/Symphony/affix-pools', 'plugins/Symphony/affixes',
    'plugins/Symphony/attributes', 'plugins/Symphony/damage', 'plugins/Symphony/gui',
    'plugins/Symphony/items', 'plugins/Symphony/scripts', 'plugins/Symphony/skills',
    'plugins/Quests/items', 'plugins/Quests/quests',
    'plugins/ArcartX/ui', 'plugins/ArcartX/scripts'
)

function Assert-ZonePath([string]$Path, [string]$Zone) {
    $current = [IO.Path]::GetFullPath($Path)
    $root = [IO.Path]::GetFullPath($Zone)
    if ($current -ne $root -and -not $current.StartsWith($root + '\', [StringComparison]::OrdinalIgnoreCase)) {
        throw "Path escapes the zone: $Path"
    }
    while ($true) {
        if ((Test-Path -LiteralPath $current) -and ((Get-Item -LiteralPath $current -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Unexpected link in zone path: $current"
        }
        if ($current -eq $root) { break }
        $current = Split-Path -Parent $current
    }
}

function Get-CommonContent([string]$Zone) {
    $content = @{}
    foreach ($relative in $CommonFiles) {
        $path = Join-Path $Zone $relative
        if (Test-Path -LiteralPath $path -PathType Leaf) { $content[$relative] = $path }
    }
    foreach ($relative in $CommonTrees) {
        $path = Join-Path $Zone $relative
        Assert-ZonePath $path $Zone
        if (Test-Path -LiteralPath $path -PathType Container) {
            Get-ChildItem -LiteralPath $path -File -Recurse | Where-Object {
                $_.Extension -in @('.yml','.yaml','.json','.conf','.js','.kts','.txt','.aria')
            } | ForEach-Object {
                $content[[IO.Path]::GetRelativePath($Zone, $_.FullName).Replace('\','/')] = $_.FullName
            }
        }
    }
    foreach ($path in $content.Values) {
        Assert-ZonePath $path $Zone
        if (Select-String -LiteralPath $path -Pattern '^\s*["'']?(password|passwd|token|secret|api[-_]?key|license[-_]?key)["'']?\s*:' -Quiet) {
            throw "Possible secret field in shared file: $path"
        }
    }
    $content
}

function Copy-ZoneFile([string]$Source, [string]$Destination) {
    $null = New-Item -ItemType Directory -Path (Split-Path -Parent $Destination) -Force
    Copy-Item -LiteralPath $Source -Destination $Destination
    if ((Get-FileHash -LiteralPath $Source).Hash -ne (Get-FileHash -LiteralPath $Destination).Hash) {
        throw "Copy verification failed: $Destination"
    }
}
