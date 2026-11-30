#Requires -Version 5.1
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"

$mariaRoot = Join-Path $ClusterRoot 'infra/mariadb'
$redisRoot = Join-Path $ClusterRoot 'infra/redis'
$logRoot = Join-Path $ClusterRoot 'infra/logs'
$null = New-Item -ItemType Directory -Path $logRoot -Force
$auth = @(Select-String -LiteralPath (Join-Path $redisRoot 'redis.eternalcourt.conf') -Pattern '^\s*requirepass\s+([A-Za-z0-9_-]+)\s*$')
if ($auth.Count -ne 1) { throw 'Cannot read the Redis authentication configuration safely.' }

$ports = Get-ListeningPorts
$maria = if (3306 -notin $ports) {
    Write-Output '[Infra] Starting MariaDB...' | Out-Host
    Start-Process -FilePath "$mariaRoot/bin/mariadbd.exe" -ArgumentList '--defaults-file=my.ini','--console' -WorkingDirectory $mariaRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput "$logRoot/mariadb-start.log" -RedirectStandardError "$logRoot/mariadb-start-error.log"
}
$redis = if (6379 -notin $ports) {
    Write-Output '[Infra] Starting Redis...' | Out-Host
    Start-Process -FilePath "$redisRoot/redis-server.exe" -ArgumentList 'redis.eternalcourt.conf' -WorkingDirectory $redisRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput "$logRoot/redis-start.log" -RedirectStandardError "$logRoot/redis-start-error.log"
}

$deadline = [DateTime]::UtcNow.AddSeconds(25)
$previous = $env:REDISCLI_AUTH
try {
    $env:REDISCLI_AUTH = $auth[0].Matches[0].Groups[1].Value
    do {
        if ($maria -and $maria.HasExited) { throw "MariaDB exited with code $($maria.ExitCode). See $logRoot." }
        if ($redis -and $redis.HasExited) { throw "Redis exited with code $($redis.ExitCode). See $logRoot." }
        $ports = Get-ListeningPorts
        if ((3306 -in $ports) -and (6379 -in $ports)) {
            $reply = & "$redisRoot/redis-cli.exe" -h 127.0.0.1 -p 6379 PING
            if ($LASTEXITCODE -ne 0 -or $reply -ne 'PONG') { throw 'Redis rejected the configured connection.' }
            Write-Output '[Infra] MariaDB is listening and Redis responded to authenticated PING.'
            exit 0
        }
        Start-Sleep -Milliseconds 350
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "MariaDB or Redis did not open its port within 25 seconds. See $logRoot."
} finally { $env:REDISCLI_AUTH = $previous }
