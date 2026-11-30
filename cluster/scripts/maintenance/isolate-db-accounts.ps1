#Requires -Version 7.0
param([string]$RestoredCluster, [ValidateRange(1024,65535)][int]$Port = 3306,
    [securestring]$RootPassword, [switch]$Apply)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
$root = $ClusterRoot
$private = $OperationsRoot
if ($RestoredCluster) {
    $root = (Get-Item -LiteralPath $RestoredCluster).FullName
    $parent = Split-Path -Parent $root
    if ($Port -eq 3306 -or (Split-Path -Leaf $root) -ne 'cluster' -or
        (Split-Path -Leaf $parent) -notmatch '^restore-[0-9T-]+$' -or
        (Split-Path -Parent $parent) -ne $OperationsRoot) {
        throw 'Use a restore under .local-operations and an isolated MariaDB port.'
    }
    $private = Join-Path $parent 'operations'
} elseif ($Port -ne 3306) { throw 'Use the configured live MariaDB port.' }

$backend = [ordered]@{
    ec_husksync='HuskSync/config.yml'; ec_vault='EternalCourtVault/config.yml'
    ec_luckperms='LuckPerms/config.yml'; ec_coins='CoinsEngine/config.yml'
    ec_parties='Parties/config.yml'; ec_trchat='TrChat/settings.yml'; ec_quests='Quests/config.yml'
    ec_signin='LiteSignIn/Config.yml'; ec_titles='PlayerTitle/storage.yml'; ec_arcartx='ArcartX/setting.yml'
    ec_ajlb='ajLeaderboards/cache_storage.yml'; ec_tab='TAB/config.yml'
}
$relative = [ordered]@{
    'proxy/plugins/eternalcourt-gate/config.yml'='ec_auth'
    'proxy/plugins/luckperms/config.yml'='ec_luckperms'
    'proxy/plugins/parties/config.yml'='ec_parties'
}
$zones = @(Get-ChildItem -LiteralPath (Join-Path $root 'servers') -Directory | Where-Object {
    (Test-Path -LiteralPath (Join-Path $_.FullName 'server.properties')) -and
        -not (Test-Path -LiteralPath (Join-Path $_.FullName 'PROVISION-BEFORE-START.txt'))
})
if ($zones.Count -lt 2) { throw 'Expected two or more zones.' }
foreach ($zone in $zones) {
    foreach ($db in $backend.Keys) { $relative["servers/$($zone.Name)/plugins/$($backend[$db])"] = $db }
    $healthConfig = 'Symphony/database.yml'
    if (-not (Test-Path -LiteralPath (Join-Path $zone.FullName "plugins/$healthConfig") -PathType Leaf)) {
        $healthConfig = 'AttributePlus/config.yml'
    }
    $relative["servers/$($zone.Name)/plugins/$healthConfig"] = 'ec_attrplus'
}
$configuration = @{}
foreach ($file in $relative.Keys) {
    $db = $relative[$file]
    $raw = [IO.File]::ReadAllText((Join-Path $root $file))
    $pattern = '(?im)^(?<key>[ \t]*(?:user|username):[ \t]*)["'']?(?:ec_admin|' + $db + '_app)["'']?[ \t]*(?=\r?$)'
    $user = @([regex]::Matches($raw, $pattern))
    if ($user.Count -ne 1 -or $raw -notmatch "\b$db\b") { throw "Cannot identify database settings in $file." }
    $indent = [regex]::Match($user[0].Value,'^[ \t]*').Value
    $offset = $user[0].Index + $user[0].Length
    $password = [regex]::Match($raw.Substring($offset), ('(?i)^(?:\r?\n[ \t]*#[^\r\n]*)*\r?\n' +
        $indent + 'password:[ \t]*(?<value>[^\r\n]+)'))
    if (-not $password.Success) { throw "Cannot identify database password field in $file." }
    $configuration[$file] = @{ Raw=$raw; User=$user[0]; Password=$password.Groups['value']; Offset=$offset }
    [pscustomobject]@{ Database=$db; Account="$($db)_app"; Config=$file }
}
if (-not $Apply) { return }
Assert-ZoneCold $zones.FullName
$proxyBind = @(Select-String -LiteralPath (Join-Path $root 'proxy/velocity.toml') -Pattern '^bind\s*=\s*"[^"]+:(\d+)"')
if ($proxyBind.Count -ne 1 -or [int]$proxyBind[0].Matches[0].Groups[1].Value -in (Get-ListeningPorts)) {
    throw 'Stop Velocity before changing its configuration.'
}
if (-not $RestoredCluster) {
    if (-not (Get-ChildItem -LiteralPath (Join-Path $OperationsRoot 'archives') -Filter '*.tar.gpg.sha256' -File |
        Where-Object LastWriteTime -gt (Get-Date).AddHours(-4))) {
        throw 'Create and verify a fresh cold backup before changing live database accounts.'
    }
}
if (-not $RootPassword) { $RootPassword = Read-Host 'Local MariaDB root password' -AsSecureString }
$null = New-PrivateDirectory $OperationsRoot
$null = New-PrivateDirectory $private
$lock = [IO.File]::Open((Join-Path $private 'db-rotation.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $client = Join-Path $root 'infra/mariadb/bin/mariadb.exe'
    function Invoke-Maria([string]$Account, [string]$Password, [string]$Sql) {
        $command = [Diagnostics.ProcessStartInfo]::new($client)
        $command.UseShellExecute = $false
        $command.RedirectStandardInput = $true
        $command.RedirectStandardOutput = $true
        $command.RedirectStandardError = $true
        $command.CreateNoWindow = $true
        foreach ($argument in @('--no-defaults','--protocol=tcp','--host=127.0.0.1',"--port=$Port",
            "--user=$Account",'--batch','--skip-column-names','--connect-timeout=4')) {
            $command.ArgumentList.Add($argument)
        }
        $command.Environment['MYSQL_PWD'] = $Password
        $process = [Diagnostics.Process]::Start($command)
        try {
            $out = $process.StandardOutput.ReadToEndAsync()
            $err = $process.StandardError.ReadToEndAsync()
            $process.StandardInput.WriteLine($Sql)
            $process.StandardInput.Close()
            if (-not $process.WaitForExit(30000)) { $process.Kill(); throw "MariaDB timed out for $Account." }
            $errorCode = [regex]::Match($err.GetAwaiter().GetResult(), '\bERROR (\d+)\b').Groups[1].Value
            @{ Code=$process.ExitCode; Output=$out.GetAwaiter().GetResult().Trim(); ErrorCode=$errorCode }
        } finally { $process.Dispose() }
    }
    $admin = [Net.NetworkCredential]::new('', $RootPassword).Password
    $check = Invoke-Maria root $admin 'SELECT @@global.general_log, @@global.log_bin, @@port;'
    if ($check.Code -ne 0 -or $check.Output -ne (@('0','0',$Port) -join [char]9)) {
        throw 'Confirm the local MariaDB instance and disable general and binary logging for this procedure.'
    }
    $databases = @($relative.Values | Sort-Object -Unique)
    $ledger = Join-Path $private 'local-secrets.txt'
    $secrets = if (Test-Path -LiteralPath $ledger) { [IO.File]::ReadAllText($ledger) } else { '' }
    if ($secrets -notmatch '(?m)^\[mariadb-apps\]\r?$') {
        $entries = foreach ($db in $databases) {
            "$db/$($db)_app=$([Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)))"
        }
        $nl = [Environment]::NewLine
        $secrets = $secrets.TrimEnd() + $nl + $nl + (@('[mariadb-apps]','host=127.0.0.1',"port=$Port") + $entries -join $nl) + $nl
        $temp = "$ledger.$([guid]::NewGuid().ToString('N')).tmp"
        Write-Utf8File $temp $secrets
        [IO.File]::Move($temp, $ledger, $true)
    }
    $passwords = @{}
    $quote = [char]96
    foreach ($db in $databases) {
        $account = "$($db)_app"
        $rows = @([regex]::Matches($secrets, "(?m)^$db/$account=([A-F0-9]{64})\r?$"))
        if ($rows.Count -ne 1) { throw "Missing or invalid ledger entry for $account." }
        $passwords[$db] = $rows[0].Groups[1].Value
        $literalDb = $quote + $db.Replace('_','\_') + $quote
        $create = "CREATE USER IF NOT EXISTS '$account'@'127.0.0.1' IDENTIFIED BY '$($passwords[$db])';"
        $grant = "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, INDEX, ALTER, CREATE TEMPORARY TABLES ON $literalDb.* TO '$account'@'127.0.0.1';"
        $result = Invoke-Maria root $admin "$create $grant"
        if ($result.Code -ne 0) { throw "Account provisioning failed for $account (MariaDB $($result.ErrorCode))." }
        $table = 'ec_rotation_' + [guid]::NewGuid().ToString('N')
        $verify = Invoke-Maria $account $passwords[$db] "USE $db; SHOW TABLES; CREATE TEMPORARY TABLE $table (id INT); INSERT INTO $table VALUES (1); SELECT id FROM $table;"
        if ($verify.Code -ne 0 -or ($verify.Output -split '\r?\n')[-1] -ne '1') { throw "Own schema verification failed for $account." }
        $other = $databases | Where-Object { $_ -ne $db } | Select-Object -First 1
        $deny = Invoke-Maria $account $passwords[$db] "USE $other;"
        if ($deny.Code -eq 0 -or $deny.ErrorCode -ne '1044') { throw "Cross-schema denial could not be verified for $account." }
    }
    $touched = [Collections.Generic.List[string]]::new()
    try {
        foreach ($file in $relative.Keys) {
            $db = $relative[$file]
            $settings = $configuration[$file]
            $user = $settings.User
            $password = $settings.Password
            $settingsPath = Join-Path $root $file
            if ([IO.File]::ReadAllText($settingsPath) -cne $settings.Raw) { throw "Config changed during provisioning: $file" }
            $offset = $settings.Offset + $password.Index
            $raw = $settings.Raw.Remove($offset, $password.Length).Insert($offset, "'" + $passwords[$db] + "'")
            $updated = $raw.Remove($user.Index, $user.Length).Insert($user.Index, $user.Groups['key'].Value + "'$($db)_app'")
            $touched.Add($file)
            Write-Utf8File $settingsPath $updated
        }
    } catch {
        foreach ($file in $touched) { Write-Utf8File (Join-Path $root $file) $configuration[$file].Raw }
        throw
    }
    Write-Information "Verified $($databases.Count) local accounts and updated $($relative.Count) configurations. Existing accounts retained pending service verification." -InformationAction Continue
} finally { $admin = $null; $lock.Dispose() }
