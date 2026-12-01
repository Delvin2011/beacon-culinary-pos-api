<#
.SYNOPSIS
    T3-2: proves a full onboarding through the portal API on the local stack (docs/2026-12-01-customer-management.md).

.DESCRIPTION
    With the stack up and the portal on (PORTAL_ENABLED=true), and you signed in at https://admin.pos.localhost:
      1. creates a throwaway customer chk<random> through the portal API (POST /api/portal/customers);
      2. waits until the provisioning worker has made it ACTIVE;
      3. gets its first admin's invite link from the portal (once, never shown), accepts it and signs in at the
         customer's own address, https://chk<random>.pos.localhost;
      4. suspends it (its address answers 503), reactivates it (200) and archives it (404); archiving needs a sign-in
         in the last 10 minutes, and the script asks for a fresh session if yours is older;
      5. cleans up: the customer's database, its two logins, their secrets and its platform rows. The operators' audit
         rows stay (they are the audit log).
    It asks for your portal session: the POS_PORTAL cookie of https://admin.pos.localhost (browser developer tools,
    Application > Cookies), typed hidden, kept in this process's memory only, never printed or written anywhere. The
    invite link, the admin's password and PIN are made and used here only, and never shown.

    The customer's address isn't in the hosts file, so its requests go through Windows' curl.exe with --resolve (to
    127.0.0.1, through Caddy as a browser would); their bodies reach curl on its standard input, never its command line.
    Exit code 0 when every step passed. Not part of check-all: it needs your Entra sign-in.

.EXAMPLE
    .\devstack\scripts\onboarding-check.ps1
#>
[CmdletBinding()]
param()
. (Join-Path $PSScriptRoot '_common.ps1')
$ErrorActionPreference = 'Stop'

$config = Get-StackConfig
if (-not $config.PortalEnabled) { throw 'The portal is off: set PORTAL_ENABLED=true in devstack/stack.env and run up.ps1.' }
$curl = Join-Path $env:SystemRoot 'System32\curl.exe'
if (-not (Test-Path -LiteralPath $curl)) { throw "Windows' curl.exe is missing ($curl)." }
Add-Type -AssemblyName System.Net.Http

$portal = "https://admin.pos.localhost$($config.PortSuffix)"
$chars = 'abcdefghijkmnpqrstuvwxyz23456789'
$slug = 'chk' + (-join (1..6 | ForEach-Object { $chars[(Get-Random -Maximum $chars.Length)] }))
$address = "$slug.pos.localhost"
$customer = "https://$address$($config.PortSuffix)"
$email = "admin@$slug.test"
$results = [System.Collections.Generic.List[object]]::new()
$created = $false

function Add-Result([string] $Step, [bool] $Passed, [string] $Detail) {
    $results.Add([pscustomobject]@{ Step = $Step; Result = $(if ($Passed) { 'PASS' } else { 'FAIL' }); Detail = $Detail })
    if ($Passed) { Write-Ok "$Step $(if ($Detail) { "($Detail)" })" } else { Write-Problem "$Step : $Detail" }
    if (-not $Passed) { throw "stopped at: $Step" }
}

<# A field of a parsed response, or $null when it has none (the scripts run under Set-StrictMode). #>
function Get-Field($Object, [string] $Name) {
    if ($null -ne $Object -and $Object.PSObject.Properties.Name -contains $Name) { return $Object.$Name }
    return $null
}

<# The portal session: the POS_PORTAL cookie, typed hidden; the XSRF-TOKEN cookie comes from /portal/me. #>
function New-PortalClient([string] $Prompt) {
    $secure = Read-Host $Prompt -AsSecureString
    $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { $value = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer).Trim() } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer) }
    if (-not $value) { throw 'No cookie given.' }
    $cookies = [System.Net.CookieContainer]::new()
    $cookies.Add([System.Net.Cookie]::new('POS_PORTAL', $value, '/api/portal', 'admin.pos.localhost'))
    $value = $null
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.CookieContainer = $cookies
    $handler.AllowAutoRedirect = $false
    $client = [System.Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(30)
    return [pscustomobject]@{ Client = $client; Cookies = $cookies }
}

<# A portal request: status and parsed body; writes carry the XSRF-TOKEN cookie's value in X-XSRF-TOKEN. #>
function Invoke-Portal($Session, [string] $Method, [string] $Path, $Body) {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), "$portal/api$Path")
    if ($Method -ne 'GET') {
        $xsrf = $Session.Cookies.GetCookies([Uri]"$portal/")['XSRF-TOKEN']
        if ($xsrf) { $null = $request.Headers.TryAddWithoutValidation('X-XSRF-TOKEN', $xsrf.Value) }
        $json = if ($null -eq $Body) { '{}' } else { $Body | ConvertTo-Json -Compress }
        $request.Content = [System.Net.Http.StringContent]::new($json, [Text.Encoding]::UTF8, 'application/json')
    }
    $response = $Session.Client.SendAsync($request).GetAwaiter().GetResult()
    $text = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $parsed = $null
    if ($text -and ($text.TrimStart().StartsWith('{') -or $text.TrimStart().StartsWith('['))) { $parsed = $text | ConvertFrom-Json }
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Json = $parsed }
}

<#
    A request to the customer's own address, through Caddy, with curl.exe --resolve. The body (it may hold a token or a
    password) goes to curl on its standard input; the response body is returned, never printed.
#>
function Invoke-Customer([string] $Method, [string] $Path, $Body) {
    $port = $config.HttpsPort
    $arguments = @('-s', '--ssl-no-revoke', '--max-time', '30', '--resolve', "${address}:${port}:127.0.0.1", '-X', $Method,
        '-w', "`n%{http_code}", "$customer/api$Path")
    $ErrorActionPreference = 'Continue'
    if ($null -ne $Body) {
        $arguments = @('-H', 'Content-Type: application/json', '--data-binary', '@-') + $arguments
        $output = ($Body | ConvertTo-Json -Compress) | & $curl @arguments
    } else {
        $output = & $curl @arguments
    }
    $lines = @($output)
    $status = [int]($lines[-1])
    $text = ($lines[0..([Math]::Max(0, $lines.Count - 2))] -join "`n")
    if ($lines.Count -eq 1) { $text = '' }
    $parsed = $null
    if ($text -and $text.TrimStart().StartsWith('{')) { try { $parsed = $text | ConvertFrom-Json } catch { $parsed = $null } }
    return [pscustomobject]@{ Status = $status; Json = $parsed }
}

<# The address's /api/health until it answers this status (the backend's directory refreshes within 30 s). #>
function Wait-CustomerHealth([int] $Status, [int] $Seconds = 40) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    do {
        $got = (Invoke-Customer 'GET' '/health' $null).Status
        if ($got -eq $Status) { return $got }
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $deadline)
    return $got
}

function Remove-CheckCustomer {
    $db = "pos_$slug"
    $null = Invoke-StackSql $config ("IF DB_ID(N'$db') IS NOT NULL BEGIN ALTER DATABASE [$db] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; " +
        "DROP DATABASE [$db]; END; IF SUSER_ID(N'${db}_app') IS NOT NULL DROP LOGIN [${db}_app]; " +
        "IF SUSER_ID(N'${db}_migrate') IS NOT NULL DROP LOGIN [${db}_migrate];")
    $null = Invoke-StackSql $config ("DECLARE @t BIGINT = (SELECT id FROM tenants WHERE slug = N'$slug'); " +
        "DELETE FROM provisioning_runs WHERE tenant_id = @t OR tenant_slug = N'$slug'; DELETE FROM provisioning_requests WHERE tenant_id = @t; " +
        "DELETE FROM tenant_databases WHERE tenant_id = @t; DELETE FROM tenant_hosts WHERE tenant_id = @t; DELETE FROM tenants WHERE id = @t;") $config.PlatformDatabase
    foreach ($file in "app\$slug-db-login", "app\$slug-db-password", "worker\$slug-db-migration-login", "worker\$slug-db-migration-password") {
        Remove-Item -LiteralPath (Join-Path $script:SecretsDir $file) -Force -ErrorAction SilentlyContinue
    }
}

Write-Step "Onboarding check: $slug, through $portal"
$session = $null
$exit = 0
try {
    $session = New-PortalClient "Your POS_PORTAL cookie for admin.pos.localhost (hidden)"
    $me = Invoke-Portal $session 'GET' '/portal/me' $null
    Add-Result 'signed in at the portal' ($me.Status -eq 200) $(if ($me.Status -eq 200) { $me.Json.name } else { "HTTP $($me.Status): sign in again and copy the new cookie" })

    $create = Invoke-Portal $session 'POST' '/portal/customers' @{ slug = $slug; name = 'Onboarding check'; firstAdminEmail = $email; firstAdminName = 'Check Admin' }
    $created = $create.Status -eq 202
    $code = Get-Field $create.Json 'code'
    Add-Result 'customer created (202, queued)' $created "HTTP $($create.Status)$(if ($code) { " $code" })"

    $deadline = (Get-Date).AddMinutes(3)
    do {
        Start-Sleep -Seconds 3
        $detail = Invoke-Portal $session 'GET' "/portal/customers/$slug" $null
        $summary = Get-Field $detail.Json 'customer'
        $state = Get-Field $summary 'status'
        $open = Get-Field $summary 'openRequest'
    } while ($state -eq 'PROVISIONING' -and $open -and (Get-Date) -lt $deadline)
    $requests = @(Get-Field $detail.Json 'requests')
    $failure = if ($state -ne 'ACTIVE' -and $requests.Count -gt 0 -and $requests[0]) { Get-Field $requests[0] 'message' } else { $state }
    Add-Result 'provisioned by the worker (ACTIVE)' ($state -eq 'ACTIVE') $failure
    $checklist = Get-Field $detail.Json 'checklist'
    $done = @(@(Get-Field $checklist 'items') | Where-Object { (Get-Field $_ 'done') -eq $true } | ForEach-Object { Get-Field $_ 'key' }) -join ', '
    Write-Host "       checklist: $(Get-Field $checklist 'done')/$(Get-Field $checklist 'total') ($done)"

    Add-Result 'its address answers' ((Wait-CustomerHealth 200) -eq 200) $customer
    $invite = Invoke-Portal $session 'POST' "/portal/customers/$slug/first-admin-invite" $null
    $token = $null
    if ($invite.Status -eq 200) { $token = ([regex]::Match([string]$invite.Json.link, '#t=([A-Za-z0-9_-]+)$')).Groups[1].Value }
    $invite = $null
    Add-Result "first admin's invite link (once, not shown)" ([bool]$token) ''

    $password = 'Chk-' + [Guid]::NewGuid().ToString('N').Substring(0, 12) + '!'
    $accepted = $null
    for ($try = 0; $try -lt 3; $try++) {
        $bytes = [byte[]]::new(4)
        [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
        $pin = '{0:D6}' -f ([BitConverter]::ToUInt32($bytes, 0) % 1000000)
        $accepted = Invoke-Customer 'POST' '/auth/invites/accept' @{ token = $token; password = $password; pin = $pin }
        $pin = $null
        if ($accepted.Status -eq 200) { break }
    }
    $token = $null
    Add-Result 'invite accepted at the customer''s address' ($accepted.Status -eq 200) "HTTP $($accepted.Status)"
    $signIn = Invoke-Customer 'POST' '/auth/login' @{ email = $email; password = $password }
    $password = $null
    Add-Result 'the first admin signs in at the customer''s address' ($signIn.Status -eq 200) "HTTP $($signIn.Status)"

    $suspend = Invoke-Portal $session 'POST' "/portal/customers/$slug/suspend" @{ reason = 'onboarding check' }
    Add-Result 'suspended' ($suspend.Status -eq 200) "HTTP $($suspend.Status)"
    Add-Result 'its address answers 503' ((Wait-CustomerHealth 503) -eq 503) ''
    $reactivate = Invoke-Portal $session 'POST' "/portal/customers/$slug/reactivate" $null
    Add-Result 'reactivated' ($reactivate.Status -eq 200) "HTTP $($reactivate.Status)"
    Add-Result 'its address answers 200' ((Wait-CustomerHealth 200) -eq 200) ''

    $archive = Invoke-Portal $session 'POST' "/portal/customers/$slug/archive" @{ reason = 'onboarding check' }
    if ($archive.Status -eq 401 -and (Get-Field $archive.Json 'code') -eq 'RECENT_SIGN_IN_REQUIRED') {
        Write-Problem "Archiving needs a sign-in in the last 10 minutes: open $portal$(Get-Field (Get-Field $archive.Json 'details') 'signInUrl'), sign in, then paste the new cookie."
        $session.Client.Dispose()
        $session = New-PortalClient "Your new POS_PORTAL cookie (hidden)"
        $null = Invoke-Portal $session 'GET' '/portal/me' $null
        $archive = Invoke-Portal $session 'POST' "/portal/customers/$slug/archive" @{ reason = 'onboarding check' }
    }
    Add-Result 'archived (a recent sign-in)' ($archive.Status -eq 200) "HTTP $($archive.Status)"
    Add-Result 'its address answers 404' ((Wait-CustomerHealth 404) -eq 404) ''
} catch {
    $exit = 1
    if ($_.Exception.Message -notlike 'stopped at:*') { Write-Problem $_.Exception.Message }
} finally {
    if ($session) { $session.Client.Dispose() }
    if ($created) {
        try {
            Remove-CheckCustomer
            Write-Ok "cleaned up: $slug's database, logins, secrets and platform rows (the audit rows stay)"
        } catch {
            $exit = 1
            Write-Problem "Cleaning up $slug failed: $($_.Exception.Message)"
        }
    }
}

Write-Host ''
$results | Format-Table -AutoSize | Out-String | Write-Host
$passed = $exit -eq 0 -and $results.Count -eq 13 -and -not ($results | Where-Object Result -eq 'FAIL')
Write-Host ("Onboarding check: {0} ({1} of 13 steps passed)" -f $(if ($passed) { 'PASS' } else { 'FAIL' }), @($results | Where-Object Result -eq 'PASS').Count) `
    -ForegroundColor $(if ($passed) { 'Green' } else { 'Red' })
exit $(if ($passed) { 0 } else { 1 })
