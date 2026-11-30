#Requires -Version 7.0
[CmdletBinding(DefaultParameterSetName = 'Backup')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Restore')]
    [ValidatePattern('^cold-[0-9T-]+\.tar\.gpg$')][string]$RestoreArchive,
    [securestring]$Passphrase,
    [string]$Gpg = 'C:\Program Files\Git\usr\bin\gpg.exe'
)

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
$null = New-PrivateDirectory $OperationsRoot
$archives = New-PrivateDirectory (Join-Path $OperationsRoot 'archives')
$gpgHome = 'gpg-' + ([Security.Principal.WindowsIdentity]::GetCurrent().User.Value.Split('-')[-1])
$null = New-PrivateDirectory (Join-Path $OperationsRoot $gpgHome)
if (-not $Passphrase) {
    $Passphrase = Read-Host 'Backup passphrase (keep a copy in your password manager)' -AsSecureString
}
if ($Passphrase.Length -lt 16) { throw 'Use a passphrase of at least 16 characters.' }
function Invoke-BackupGpg([string[]]$Arguments) {
    $clear = [Net.NetworkCredential]::new('', $Passphrase).Password
    Push-Location -LiteralPath $OperationsRoot
    try {
        if ($clear -match '[\r\n]') { throw 'The passphrase must be on a single line.' }
        $clear | & $Gpg --homedir $gpgHome --batch --no-tty --pinentry-mode loopback --no-symkey-cache --passphrase-fd 0 @Arguments
        if ($LASTEXITCODE -ne 0) { throw 'Backup encryption or decryption failed.' }
    } finally { Pop-Location; $clear = $null }
}

$lock = [IO.File]::Open((Join-Path $OperationsRoot 'backup.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$stamp = Get-Date -Format 'yyyyMMddTHHmmss-ffff'
$work = New-PrivateDirectory (Join-Path $OperationsRoot "work-$stamp")
$tar = Join-Path $work 'snapshot.tar'
try {
    if ($PSCmdlet.ParameterSetName -eq 'Restore') {
        $archive = Join-Path $archives $RestoreArchive
        $expected = (Get-Content -LiteralPath "$archive.sha256" -Raw).Trim()
        if ((Get-FileHash -LiteralPath $archive).Hash -ne $expected) { throw 'Backup checksum mismatch.' }
        Invoke-BackupGpg @('--output', $tar, '--decrypt', $archive)
        $destination = New-PrivateDirectory (Join-Path $OperationsRoot "restore-$stamp")
        & tar.exe -xf $tar -C $destination
        if ($LASTEXITCODE -ne 0) { throw 'Extraction failed. This restore directory is incomplete.' }
        Write-Output $destination
        return
    }

    $project = Split-Path -Parent $ClusterRoot
    $zones = @(Get-ChildItem -LiteralPath (Join-Path $ClusterRoot 'servers') -Directory |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'server.properties') })
    if ($zones.Count -lt 2) { throw 'Expected at least two zone directories.' }
    function Assert-ColdCluster {
        if (Get-Process -Name mariadbd,mysqld,redis-server,memurai,valkey-server -ErrorAction SilentlyContinue) {
            throw 'Stop the local database and Redis cleanly first.'
        }
        $bind = @(Select-String -LiteralPath (Join-Path $ClusterRoot 'proxy/velocity.toml') -Pattern '^bind\s*=\s*"[^"]+:(\d+)"')
        if ($bind.Count -ne 1) { throw 'Cannot determine Velocity port.' }
        if ([int]$bind[0].Matches[0].Groups[1].Value -in (Get-ListeningPorts)) { throw 'Stop Velocity first.' }
        Assert-ZoneCold $zones.FullName
    }
    Assert-ColdCluster
    $client = @(Get-ChildItem -LiteralPath $project -Directory | Where-Object {
        Test-Path -LiteralPath (Join-Path $_.FullName '.minecraft/versions')
    })
    if ($client.Count -ne 1) { throw 'Cannot locate the client instance unambiguously.' }
    $versions = @(Get-ChildItem -LiteralPath (Join-Path $client[0].FullName '.minecraft/versions') -Directory |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'mods') })
    if ($versions.Count -ne 1) { throw 'Cannot locate the client version unambiguously.' }
    $clientRoot = [IO.Path]::GetRelativePath($project, $versions[0].FullName).Replace('\','/')
    $sources = @('cluster/infra','cluster/proxy','cluster/servers','cluster/scripts',
        "$clientRoot/config","$clientRoot/mods","$clientRoot/resourcepacks","$clientRoot/shaderpacks",
        "$clientRoot/options.txt","$clientRoot/servers.dat","$clientRoot/fancymenu_data")
    $excluded = @('*/logs/*','*/crash-reports/*','*/session.lock','*/.console_history',
        '*/.paper-remapped/*','*/data/*.pid','*/data/*.err','*/data/ibtmp1','*/.local-secrets.txt')
    $tarOptions = $excluded | ForEach-Object { "--exclude=$_" }
    & tar.exe @tarOptions -cf $tar -C $project @sources
    if ($LASTEXITCODE -ne 0 -or (Get-Item -LiteralPath $tar).Length -eq 0) { throw 'Cold snapshot failed.' }
    Assert-ColdCluster
    $archive = Join-Path $archives "cold-$stamp.tar.gpg"
    $partial = "$archive.partial"
    Invoke-BackupGpg @('--cipher-algo', 'AES256', '--compress-algo', 'none', '--output', $partial, '--symmetric', $tar)
    $hash = (Get-FileHash -LiteralPath $partial).Hash
    Move-Item -LiteralPath $partial -Destination $archive
    Write-Utf8File "$archive.sha256" $hash
    Write-Output $archive
} finally {
    if ($partial -and (Test-Path -LiteralPath $partial)) { Remove-Item -LiteralPath $partial -Force }
    if (Test-Path -LiteralPath $tar) { Remove-Item -LiteralPath $tar -Force }
    Remove-Item -LiteralPath $work
    try {
        $gpgExecutable = (Get-Command $Gpg -CommandType Application).Source
        $gpgConfig = Join-Path (Split-Path -Parent $gpgExecutable) 'gpgconf.exe'
        if (Test-Path -LiteralPath $gpgConfig) {
            Push-Location -LiteralPath $OperationsRoot
            try { & $gpgConfig --homedir $gpgHome --kill gpg-agent 2>$null | Out-Null }
            finally { Pop-Location }
        }
    } finally { $lock.Dispose() }
}
