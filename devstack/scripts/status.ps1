<#
.SYNOPSIS
    T1-L0: what is running and whether it works: containers, the customer databases, health through the proxy,
    the hosts file and Caddy's certificate.

.PARAMETER Snapshot
    Saves each database's starting state (collation, Flyway version, row count per table) to devstack/.state, to
    compare with after a reset (-Compare). Take it right after the first up.ps1.

.PARAMETER Compare
    Compares each database with the saved snapshot; exits 1 if any differs.
#>
[CmdletBinding()]
param(
    [switch] $Snapshot,
    [switch] $Compare
)
. (Join-Path $PSScriptRoot '_common.ps1')

$config = Get-StackConfig
Assert-Docker
Set-ComposeEnvironment $config $null
$problems = 0

Write-Step "Containers ($($config.StackName))"
& docker ps -a --filter "label=com.docker.compose.project=$($config.StackName)" --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
Write-Host "   Serving: $((Get-ManagedCustomers) -join ', ')   SQL: $($config.SqlMode)   Frontend: $($config.FrontendMode)"

Write-Step 'Customer databases'
$sqlUp = $true
try { $null = Invoke-StackSql $config 'SELECT 1' } catch { $sqlUp = $false; Write-Problem 'SQL Server is not answering.'; $problems++ }
$states = @()
if ($sqlUp) {
    foreach ($name in Get-ManagedCustomers) {
        if (-not (Test-StackDatabase $config $name)) { Write-Problem "$name : missing (up.ps1 creates it)"; $problems++; continue }
        $state = Get-DatabaseState $config $name
        $states += $state
        $rows = ($state.RowCounts.Values | Measure-Object -Sum).Sum
        $line = "{0,-16} collation {1}, Flyway {2}, {3} tables, {4} rows" -f $name, $state.Collation, $state.Version, $state.RowCounts.Count, $rows
        if ($state.Collation -ne $script:Collation) { Write-Problem "$line  (expected $($script:Collation))"; $problems++ } else { Write-Ok $line }
    }
}

Write-Step "Platform database ($($config.PlatformDatabase))"
if ($sqlUp) {
    if (-not (Test-PlatformDatabase $config)) {
        Write-Problem "$($config.PlatformDatabase) : missing (up.ps1 creates it)"; $problems++
    } else {
        $platformState = Get-DatabaseState $config $config.PlatformDatabase
        $states += $platformState
        Write-Ok ("{0,-16} collation {1}, Flyway {2}" -f $config.PlatformDatabase, $platformState.Collation, $platformState.Version)
        $registered = Get-PlatformCustomers $config
        foreach ($customer in $registered) {
            $line = "{0,-16} {1,-10} hosts {2}; database {3}{4}" -f $customer.Slug, $customer.Status, $customer.Hosts, $customer.Database,
                $(if ($customer.FromBaseline) { ' (from the baseline)' } else { ' (full history)' })
            if ($customer.Status -eq 'ACTIVE') { Write-Ok $line } else { Write-Problem $line }
            # T1-4: the version the migration command left it at, and its last update.
            $update = "{0,-16} schema {1}, last update {2}" -f '', $customer.SchemaVersion, $customer.LastUpdate
            if ($customer.Status -eq 'MIGRATION_FAILED' -or $customer.LastUpdate -match '^(FAILED|REFUSED)') { Write-Problem $update; $problems++ }
            else { Write-Host "       $update" }
        }
        foreach ($name in Get-ManagedCustomers) {
            if (-not ($registered | Where-Object Slug -eq $name)) { Write-Problem "$name : not registered (up.ps1 registers it)"; $problems++ }
        }
        # T3-2: the provisioning worker's queue: open requests, and each customer's last request if it failed.
        foreach ($request in Get-ProvisioningRequests $config) {
            $line = "{0,-16} {1} {2}{3}{4}" -f $request.Slug, $request.Kind, $request.State,
                $(if ($request.Stage -ne '-') { " at $($request.Stage)" }), $(if ($request.Message -ne '-') { ": $($request.Message)" })
            if ($request.State -eq 'FAILED') { Write-Problem $line } else { Write-Host "       $line" }
        }
    }
}

if ($Snapshot -and $states.Count -gt 0) {
    if (-not (Test-Path -LiteralPath $script:StateDir)) { $null = New-Item -ItemType Directory -Path $script:StateDir }
    foreach ($state in $states) {
        $state | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $script:StateDir "snapshot-$($state.Name).json") -Encoding utf8
    }
    Write-Ok "Snapshot saved in devstack/.state for $(($states | ForEach-Object Name) -join ', ')"
}

if ($Compare) {
    Write-Step 'Compared with the snapshot'
    foreach ($state in $states) {
        $file = Join-Path $script:StateDir "snapshot-$($state.Name).json"
        if (-not (Test-Path -LiteralPath $file)) { Write-Problem "$($state.Name): no snapshot (status.ps1 -Snapshot)"; $problems++; continue }
        $saved = Get-Content -LiteralPath $file -Raw | ConvertFrom-Json
        $differences = @()
        if ($saved.Collation -ne $state.Collation) { $differences += "collation $($saved.Collation) -> $($state.Collation)" }
        if ($saved.Version -ne $state.Version) { $differences += "Flyway $($saved.Version) -> $($state.Version)" }
        $savedCounts = @{}
        foreach ($property in $saved.RowCounts.PSObject.Properties) { $savedCounts[$property.Name] = [long]$property.Value }
        foreach ($table in (@($savedCounts.Keys) + @($state.RowCounts.Keys) | Sort-Object -Unique)) {
            $before = $null; $after = $null
            if ($savedCounts.ContainsKey($table)) { $before = $savedCounts[$table] }
            if ($state.RowCounts.Contains($table)) { $after = $state.RowCounts[$table] }
            if ($before -ne $after) { $differences += "$table $before -> $after" }
        }
        if ($differences.Count -eq 0) { Write-Ok "$($state.Name): same as the snapshot" }
        else { Write-Problem "$($state.Name): $($differences -join '; ')"; $problems++ }
    }
}

Write-Step 'Health'
$caddyRunning = Get-RunningContainerId $config 'caddy'
if (-not $caddyRunning) {
    Write-Problem 'The gateway is not running (up.ps1).'; $problems++
} elseif (Test-BackendHealthy $config) {
    Write-Ok 'backend /health UP (inside the stack)'
    # T1-3: which customers the backend has served: its customer pools, from its own log lines (/health names none).
    $open = [ordered]@{}
    foreach ($line in Invoke-Docker @('logs', "$($config.StackName)-backend-1")) {
        $m = [regex]::Match($line, 'tenancy: customer ([a-z0-9-]+) pool (opened|closed)')
        if ($m.Success) { $open[$m.Groups[1].Value] = ($m.Groups[2].Value -eq 'opened') }
    }
    $served = @($open.Keys | Where-Object { $open[$_] })
    Write-Host "   Customers served since the backend started (pools open): $(if ($served.Count) { $served -join ', ' } else { 'none yet' })"
} else {
    Write-Problem "backend not healthy: docker compose -p $($config.StackName) logs backend"; $problems++
}
# T3-2: with the portal, the provisioning worker runs beside the backend.
if ($config.PortalEnabled) {
    if (Get-RunningContainerId $config 'provisioner') { Write-Ok 'provisioning worker running (provisioner)' }
    else { Write-Problem "the provisioning worker is not running: docker compose -p $($config.StackName) logs provisioner"; $problems++ }
}

Write-Step 'This machine'
# T3-1: and the portal's address, while the portal is on (PORTAL_ENABLED=true in stack.env).
$portalOn = (Read-StackEnv)['PORTAL_ENABLED'] -eq 'true'
$hostNames = @(Get-ManagedCustomers | ForEach-Object { "$_.pos.localhost" })
if ($portalOn) { $hostNames += 'admin.pos.localhost' }
foreach ($hostName in $hostNames) {
    try {
        $addresses = [System.Net.Dns]::GetHostAddresses($hostName) | ForEach-Object { $_.ToString() }
        if ($addresses -contains '127.0.0.1') { Write-Ok "$hostName -> 127.0.0.1" }
        else { Write-Problem "$hostName -> $($addresses -join ', ') (expected 127.0.0.1)"; $problems++ }
    } catch {
        Write-Problem "$hostName doesn't resolve: add it to the hosts file (the doc, first-time set-up)."; $problems++
    }
}
$roots = @(Get-ChildItem Cert:\CurrentUser\Root, Cert:\LocalMachine\Root -ErrorAction SilentlyContinue |
    Where-Object { $_.Subject -like '*Caddy Local Authority*' })
if ($roots.Count -eq 0) {
    Write-Problem 'Caddy''s root certificate is not trusted on Windows (the doc, first-time set-up).'; $problems++
} else {
    Write-Ok "Caddy root trusted ($($roots.Count) in the Windows store; remove old ones after down.ps1 -Volumes)"
}
if ($caddyRunning) {
    foreach ($name in Get-ManagedCustomers) {
        $url = Get-CustomerUrl $config $name
        try {
            $response = Invoke-WebRequest -Uri "$url/api/health" -UseBasicParsing -TimeoutSec 15
            Write-Ok "$url/api/health -> $($response.StatusCode)"
        } catch {
            Write-Problem "$url/api/health from this machine: $($_.Exception.Message)"; $problems++
        }
    }
    if ($portalOn) {
        # Signed out, the portal answers 401: the gateway routes its address and the backend serves the portal there.
        $url = "https://admin.pos.localhost$($config.PortSuffix)/api/portal/me"
        try {
            $null = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 15
            Write-Problem "$url answered without a sign-in"; $problems++
        } catch {
            $code = if ($_.Exception.Response) { [int]$_.Exception.Response.StatusCode } else { 0 }
            if ($code -eq 401) { Write-Ok "$url -> 401 (the portal, signed out)" }
            else { Write-Problem "$url from this machine: $($_.Exception.Message)"; $problems++ }
        }
    }
}

Write-Host ''
if ($problems -eq 0) { Write-Host 'All good.' -ForegroundColor Green; exit 0 }
Write-Host "$problems problem(s) above." -ForegroundColor Yellow
exit 1
