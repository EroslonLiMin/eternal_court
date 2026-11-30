#Requires -Version 7.0
param([switch]$InfrastructureMetrics)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
Get-Date -Format o
$ports = @(3306,6379,25565)
$ports += Get-ChildItem -LiteralPath (Join-Path $ClusterRoot 'servers') -Directory | Where-Object {
    Test-Path -LiteralPath (Join-Path $_.FullName 'server.properties')
} | ForEach-Object { Get-ZonePort $_.FullName }
& netstat.exe -ano | ForEach-Object {
    if ($_ -match '^\s*TCP\s+(\S+):(\d+)\s+\S+:0\s+\S+\s+(\d+)\s*$' -and [int]$Matches[2] -in $ports) {
        $address, $port, $processId = $Matches[1..3]
        $process = Get-Process -Id ([int]$processId) -ErrorAction SilentlyContinue
        [pscustomobject]@{Address=$address; Port=[int]$port; PID=[int]$processId; Process=$process.Name
            CpuSeconds=$process.CPU; RSSMiB=[math]::Round($process.WorkingSet64 / 1MB, 1)}
    }
} | Format-Table -AutoSize
if (-not $InfrastructureMetrics) { return }
$redisRoot = Join-Path $ClusterRoot 'infra/redis'
$auth = @(Select-String -LiteralPath (Join-Path $redisRoot 'redis.eternalcourt.conf') -Pattern '^\s*requirepass\s+([A-Za-z0-9_-]+)\s*$')
if ($auth.Count -ne 1) { throw 'Cannot read the Redis authentication configuration safely.' }
$prior = $env:REDISCLI_AUTH
try {
    $env:REDISCLI_AUTH = $auth[0].Matches[0].Groups[1].Value
    $metrics = & "$redisRoot/redis-cli.exe" -h 127.0.0.1 -p 6379 INFO
    if ($LASTEXITCODE -ne 0 -or -not ($metrics -match '^redis_version:')) { throw 'Could not collect Redis metrics.' }
    $metrics | Where-Object { $_ -match '^(redis_version|used_memory|maxmemory|maxmemory_policy|evicted_keys|connected_clients|rejected_connections|total_error_replies):' }
} finally { $env:REDISCLI_AUTH = $prior }
$maria = Join-Path $ClusterRoot 'infra/mariadb/bin/mariadb.exe'
& $maria --no-defaults --protocol=tcp -h 127.0.0.1 -P 3306 -u root -p --batch --execute "SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_connected','Threads_running','Max_used_connections','Slow_queries','Aborted_connects');"
if ($LASTEXITCODE -ne 0) { throw 'Could not collect MariaDB metrics.' }
