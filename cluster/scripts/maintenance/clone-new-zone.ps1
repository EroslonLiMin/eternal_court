#Requires -Version 7.0
param(
    [Parameter(Mandatory)][ValidatePattern('^zone-[a-z0-9][a-z0-9-]*$')][string]$ZoneId,
    [Parameter(Mandatory)][ValidateRange(1024,65535)][int]$Port,
    [switch]$DryRun
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
. "$PSScriptRoot/zone-content.ps1"
$servers = Join-Path $ClusterRoot 'servers'
$source = Join-Path $servers 'zone-a'
$destination = Join-Path $servers $ZoneId
if (Test-Path -LiteralPath $destination) { throw 'Target zone already exists.' }
$existing = Get-ChildItem -LiteralPath $servers -Directory | Where-Object {
    Test-Path -LiteralPath (Join-Path $_.FullName 'server.properties')
}
$proxy = Join-Path $ClusterRoot 'proxy/velocity.toml'
if (($existing | ForEach-Object { Get-ZonePort $_.FullName }) -contains $Port -or
    (Select-String -LiteralPath $proxy -Pattern (':{0}"' -f $Port) -Quiet) -or $Port -in (Get-ListeningPorts)) {
    throw 'Target port is already in use or configured.'
}
$content = Get-CommonContent $source
$runtime = @(Get-ChildItem -LiteralPath $source -Filter 'purpur-*.jar' -File)
if ($runtime.Count -ne 1) { throw 'Expected a single Purpur launcher.' }
foreach ($file in @($runtime) + @(Get-ChildItem -LiteralPath (Join-Path $source 'plugins') -Filter '*.jar' -File)) {
    Assert-ZonePath $file.FullName $source
    $content[[IO.Path]::GetRelativePath($source, $file.FullName).Replace('\','/')] = $file.FullName
}
$content.Keys | Sort-Object
if ($DryRun) { return }
Assert-ZoneCold @($source)
$null = New-PrivateDirectory $OperationsRoot
$lock = [IO.File]::Open((Join-Path $OperationsRoot 'zone-content.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $stage = New-PrivateDirectory (Join-Path $OperationsRoot ('clone-' + [guid]::NewGuid().ToString('N')))
    foreach ($relative in $content.Keys) {
        Copy-ZoneFile $content[$relative] (Join-Path $stage $relative)
    }
    $properties = @(
        'server-ip=127.0.0.1', "server-port=$Port", "server-name=EternalCourt-$ZoneId",
        'online-mode=false', 'enable-rcon=false', 'level-name=world', 'white-list=true'
    ) -join [Environment]::NewLine
    Write-Utf8File (Join-Path $stage 'server.properties') $properties
    $identity = Join-Path $stage 'plugins/HuskSync/server.yml'
    $null = New-Item -ItemType Directory -Path (Split-Path -Parent $identity) -Force
    Write-Utf8File $identity "name: $ZoneId"
    Write-Utf8File (Join-Path $stage 'eula.txt') 'eula=false'
    Write-Utf8File (Join-Path $stage 'PROVISION-BEFORE-START.txt') @"
Provision plugin database/Redis configs separately from the local credential ledger.
Configure Paper Velocity modern forwarding with the matching protected secret.
Set LuckPerms server, Parties server-id and EternalCourtVault server-id to $ZoneId.
Review zone-specific settings, permissions and worlds. Accept the Minecraft EULA only when ready.
Verify the new backend off-proxy before registering 127.0.0.1:$Port in Velocity and Gate.
"@
    [IO.Directory]::Move($stage, $destination)
    Write-Output $destination
} finally { $lock.Dispose() }
