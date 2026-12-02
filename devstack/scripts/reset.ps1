<#
.SYNOPSIS
    T1-L0: drops the stack's customer databases and creates them again in their starting state.

.DESCRIPTION
    demo: every migration with the demo data. testcustomer and the customers made with new-customer.ps1:
    the T0-7 way (baseline, starter template, a new first admin with a new invite link, printed here only).
    T1-1: a full reset also drops and recreates the platform database and registers every customer again; resetting
    one customer registers it again (its database logins' users come back with it). T1-4: then the customer migration
    command updates the reset databases (demo gets every migration there), before the backend starts.
    A full reset also drops a retired customer's database still on the server (beaconculinary, the demo customer's
    name until 2026-11-27) and the logins only it uses, within the same confirmation; nothing when there is none.
    T3 follow-up: a full reset also removes every customer made in the portal (every customer that isn't one of the
    stack's own): its database pos_<slug>, its two logins, its secret files in devstack/.secrets (app and worker) and
    its platform rows, listed before you are asked; nothing when there is none. Only with the stack's own SQL Server
    container: with SQL_MODE=host it stops, changing nothing, if it finds any.
    Only these databases are touched; any other database on the server is left alone. The backend (and the
    provisioning worker, with the portal) is stopped while it runs and started again at the end. Asks you to type RESET
    first.

.PARAMETER Customer
    Reset only this customer's database (one of the stack's customers).

.PARAMETER Force
    Don't ask (for scripted checks). Never use it against a server that holds anything you want to keep.
#>
[CmdletBinding()]
param(
    [string] $Customer,
    [switch] $Force
)
. (Join-Path $PSScriptRoot '_common.ps1')

$config = Get-StackConfig
Assert-Docker
Assert-StackNetwork $config
Set-ComposeEnvironment $config $null

$targets = Get-ManagedCustomers
if ($Customer) {
    Assert-CustomerName $Customer
    if ($targets -notcontains $Customer) { throw "$Customer isn't one of the stack's customers ($($targets -join ', '))." }
    $targets = @($Customer)
}

$server = 'the SQL Server container'
if ($config.SqlMode -eq 'host') { $server = "your own SQL Server (localhost:$($config.SqlInstancePort))" }
Assert-PlatformSettings $config
foreach ($name in $targets) { $null = Get-CustomerSecretValues $config $name }
$dropped = @($targets)
if (-not $Customer) { $dropped += $config.PlatformDatabase }
Write-Host "This drops and recreates these databases on ${server}: $($dropped -join ', ')" -ForegroundColor Yellow
if (-not $Customer) {
    Write-Host "It also drops, if present, the retired database(s) $($script:RetiredCustomers -join ', ') and the logins only they use." -ForegroundColor Yellow
}
# T3 follow-up: the customers made in the portal, found (reading only) before asking.
$portalCustomers = @()
if (-not $Customer) {
    if ($config.SqlMode -eq 'container') { Invoke-Compose up -d --wait sql }
    Wait-SqlServer $config
    $portalCustomers = @(Get-PortalCustomers $config)
    if ($portalCustomers.Count -gt 0 -and $config.SqlMode -ne 'container') {
        throw ("Found $($portalCustomers.Count) customer(s) made in the portal ($(($portalCustomers | ForEach-Object Slug) -join ', ')) on " +
            "your own SQL Server: a reset removes those only from the stack's own SQL Server container (SQL_MODE=container). Nothing changed.")
    }
    if ($portalCustomers.Count -gt 0) {
        Write-Host "It also removes these customers made in the portal:" -ForegroundColor Yellow
        foreach ($found in $portalCustomers) {
            $parts = @()
            if ($found.Database) { $parts += "database $($found.Database)" }
            if ($found.Logins.Count) { $parts += "logins $($found.Logins -join ', ')" }
            if ($found.SecretFiles.Count) { $parts += "secret files $($found.SecretFiles -join ', ')" }
            if ($found.PlatformRow) { $parts += 'its platform rows' }
            Write-Host "  $($found.Slug): $($parts -join '; ')" -ForegroundColor Yellow
        }
    }
}
if (-not $Force) {
    $answer = Read-Host 'Type RESET to go on'
    if ($answer -cne 'RESET') { Write-Host 'Nothing changed.'; exit 1 }
}

$started = Get-Date
$app = @('backend')
if ($config.PortalEnabled) { $app += 'provisioner' }
Write-Step "Stopping $($app -join ' and ')"
Invoke-Compose stop @app
if ($config.SqlMode -eq 'container') { Invoke-Compose up -d --wait sql }
Wait-SqlServer $config
$retired = @()
if (-not $Customer) { $retired = @(Get-RetiredStackDatabases $config) }

foreach ($name in $targets) {
    Write-Step "Dropping $name"
    Remove-StackDatabase $config $name
    Initialize-CustomerDatabase $config $name
}
foreach ($old in $retired) {
    Write-Step "Dropping the retired $($old.Name) and its $($old.Logins.Count) login(s)"
    Remove-RetiredStackDatabase $config $old
}
foreach ($found in $portalCustomers) {
    Write-Step "Removing $($found.Slug), made in the portal"
    Remove-PortalCustomer $config $found.Slug
}

Write-Step 'Platform database'
if (-not $Customer) {
    Write-Step "Dropping $($config.PlatformDatabase)"
    Remove-PlatformDatabase $config
}
Initialize-PlatformDatabase $config
foreach ($name in $targets) { Register-StackCustomer $config $name }

Write-Step 'Customer databases (MigrateCustomersCommand)'
$migrateArgs = @()
if ($Customer) { $migrateArgs = @('--customer', $Customer) }
$code = Invoke-MigrateCustomers $config $migrateArgs
if ($code -ne 0) { throw "The customer migration command failed (exit code $code, above)." }

Write-Step "Starting $($app -join ' and ')"
# up, not start: a setting changed in stack.env since the container was made (a customer's login, for one) reaches the
# backend only in a new container; compose makes one when the settings differ. --no-build: a reset builds nothing.
Invoke-Compose up -d --no-build @app
Wait-BackendHealthy $config

# T1-3: the reset customers' smoke accounts (their databases are new).
$served = @(Get-ManagedCustomers)
foreach ($name in $targets) {
    if ($served -contains $name) { Initialize-SmokeAccount $config $name }
}
Write-Host ("Reset done in {0:N0} s: {1}." -f ((Get-Date) - $started).TotalSeconds, ($targets -join ', ')) -ForegroundColor Green
