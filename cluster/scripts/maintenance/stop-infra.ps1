#Requires -Version 5.1
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
$redisRoot = Join-Path $ClusterRoot 'infra/redis'
$mariaRoot = Join-Path $ClusterRoot 'infra/mariadb'
Assert-ZoneCold @(Get-ChildItem -LiteralPath (Join-Path $ClusterRoot 'servers') -Directory |
    Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'server.properties') } |
    Select-Object -ExpandProperty FullName)
$velocity = Select-String -LiteralPath (Join-Path $ClusterRoot 'proxy/velocity.toml') -Pattern '^bind\s*=\s*"[^"]+:(\d+)"'
if (-not $velocity -or [int]$velocity.Matches[0].Groups[1].Value -in (Get-ListeningPorts)) {
    throw 'Stop Velocity before stopping infrastructure.'
}

$ports = Get-ListeningPorts
if (6379 -in $ports) {
    $auth = @(Select-String -LiteralPath (Join-Path $redisRoot 'redis.eternalcourt.conf') -Pattern '^\s*requirepass\s+([A-Za-z0-9_-]+)\s*$')
    if ($auth.Count -ne 1) { throw 'Cannot read the Redis authentication configuration safely.' }
    $previous = $env:REDISCLI_AUTH
    try {
        $env:REDISCLI_AUTH = $auth[0].Matches[0].Groups[1].Value
        & "$redisRoot/redis-cli.exe" -h 127.0.0.1 -p 6379 SHUTDOWN SAVE
        if ($LASTEXITCODE -ne 0) { throw 'Redis shutdown failed.' }
    } finally { $env:REDISCLI_AUTH = $previous }
}
if (3306 -in $ports) {
    & "$mariaRoot/bin/mariadb-admin.exe" --no-defaults --protocol=tcp -h 127.0.0.1 -P 3306 -u root -p shutdown
    if ($LASTEXITCODE -ne 0) { throw 'MariaDB shutdown failed.' }
}
if ((Get-ListeningPorts) | Where-Object { $_ -in @(3306,6379) }) {
    throw 'Infrastructure still has an open listener. Check the service consoles.'
}
Write-Output 'Infrastructure listeners are closed.'
