$ClusterRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$OperationsRoot = Join-Path $ClusterRoot '.local-operations'

function New-PrivateDirectory([string]$Path) {
    $directory = New-Item -ItemType Directory -Path $Path -Force
    if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw 'Private directory must not be a junction or symbolic link.'
    }
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent().User
    $projectAcl = Get-Acl -LiteralPath (Split-Path -Parent $ClusterRoot)
    $projectOwner = $projectAcl.GetOwner([Security.Principal.SecurityIdentifier]).Value
    $directoryOwner = (Get-Acl -LiteralPath $directory.FullName).GetOwner([Security.Principal.SecurityIdentifier]).Value
    $allowedSids = @($identity.Value, $projectOwner, $directoryOwner, 'S-1-5-18') | Select-Object -Unique
    $rules = $allowedSids | ForEach-Object { "*${_}:(OI)(CI)F" }
    & icacls.exe $directory.FullName '/inheritance:r' '/grant:r' @rules | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Cannot restrict access to the private directory.' }
    $acl = Get-Acl -LiteralPath $directory.FullName
    $allowed = $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])
    if (-not $acl.AreAccessRulesProtected -or ($allowed | Where-Object {
        $_.IdentityReference.Value -notin $allowedSids
    })) {
        throw 'Private directory has unexpected access rules.'
    }
    $directory.FullName
}

function Get-ListeningPorts {
    $connections = & netstat.exe -ano
    if ($LASTEXITCODE -ne 0) { throw 'Cannot check TCP listeners.' }
    foreach ($line in $connections) {
        if ($line -match '^\s*TCP\s+\S+:(\d+)\s+\S+:0\s+\S+\s+\d+\s*$') {
            [int]$Matches[1]
        }
    }
}

function Get-ZonePort([string]$Zone) {
    $properties = Join-Path $Zone 'server.properties'
    $port = @(Select-String -LiteralPath $properties -Pattern '^server-port=(\d+)$')
    if ($port.Count -ne 1) { throw "Cannot determine zone port in $properties." }
    [int]$port[0].Matches[0].Groups[1].Value
}

function Assert-ZoneCold([string[]]$ZonePaths) {
    $ports = Get-ListeningPorts
    foreach ($zone in $ZonePaths) {
        if ((Get-ZonePort $zone) -in $ports) { throw "Zone is listening: $zone" }
        Get-ChildItem -LiteralPath $zone -File -Filter session.lock -Recurse | ForEach-Object {
            $handle = [IO.File]::Open($_.FullName, 'Open', 'Read', 'None')
            $handle.Dispose()
        }
    }
}

function Write-Utf8File([string]$Path, [string]$Content) {
    [IO.File]::WriteAllText($Path, $Content, [Text.UTF8Encoding]::new($false))
}
