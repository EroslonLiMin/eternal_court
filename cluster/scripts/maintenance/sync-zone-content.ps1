#Requires -Version 7.0
param(
    [ValidatePattern('^zone-[a-z0-9][a-z0-9-]*$')][string]$From = 'zone-a',
    [ValidatePattern('^zone-[a-z0-9][a-z0-9-]*$')][string]$To = 'zone-b',
    [switch]$Apply
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/local-operations.ps1"
. "$PSScriptRoot/zone-content.ps1"
if ($From -eq $To) { throw 'Source and target must be different.' }
$source = (Get-Item -LiteralPath (Join-Path $ClusterRoot "servers/$From")).FullName
$target = (Get-Item -LiteralPath (Join-Path $ClusterRoot "servers/$To")).FullName
$left = Get-CommonContent $source
$right = Get-CommonContent $target
$plan = @(foreach ($relative in ($left.Keys + $right.Keys | Sort-Object -Unique)) {
    if (-not $left.ContainsKey($relative)) {
        [pscustomobject]@{ Action = 'TargetOnly'; File = $relative }
    } elseif (-not $right.ContainsKey($relative)) {
        [pscustomobject]@{ Action = 'Add'; File = $relative }
    } elseif ((Get-FileHash -LiteralPath $left[$relative]).Hash -ne (Get-FileHash -LiteralPath $right[$relative]).Hash) {
        [pscustomobject]@{ Action = 'Replace'; File = $relative }
    }
})
$plan
if (-not $Apply -or -not $plan) { return }
if ($plan.Action -contains 'TargetOnly') { throw 'Review target-only files before applying. Nothing was copied.' }
Assert-ZoneCold @($source, $target)
$null = New-PrivateDirectory $OperationsRoot
$history = New-PrivateDirectory (Join-Path $OperationsRoot ('sync-' + (Get-Date -Format 'yyyyMMddTHHmmss-ffff')))
$lock = [IO.File]::Open((Join-Path $OperationsRoot 'zone-content.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
$applied = [Collections.Generic.List[object]]::new()
try {
    foreach ($entry in $plan | Where-Object Action -eq 'Replace') {
        Copy-ZoneFile $right[$entry.File] (Join-Path $history $entry.File)
    }
    foreach ($entry in $plan) {
        $applied.Add($entry)
        $destination = Join-Path $target $entry.File
        Assert-ZonePath $destination $target
        Copy-ZoneFile $left[$entry.File] $destination
    }
    Write-Information "Previous versions: $history" -InformationAction Continue
} catch {
    foreach ($entry in $applied) {
        $destination = Join-Path $target $entry.File
        if ($entry.Action -eq 'Replace') {
            Copy-ZoneFile (Join-Path $history $entry.File) $destination
        } elseif (Test-Path -LiteralPath $destination -PathType Leaf) {
            Remove-Item -LiteralPath $destination
        }
    }
    throw
} finally { $lock.Dispose() }
