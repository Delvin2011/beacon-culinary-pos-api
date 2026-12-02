<#
.SYNOPSIS
    T1-L0: tests for the devstack scripts that need no Docker (run by DevstackScriptsTest, or on its own:
    powershell -NoProfile -ExecutionPolicy Bypass -File devstack\scripts\tests\devstack.tests.ps1).

.DESCRIPTION
    Copies devstack/ to a temporary folder with its own stack.env (made-up values), replaces docker and Read-Host
    with functions that record their calls, and checks the settings rules, the customer-name rule, and that reset.ps1
    refuses a database that isn't the stack's and does nothing without the typed confirmation.
    Exits 0 when every case passes, 1 otherwise.
#>
$ErrorActionPreference = 'Stop'
$source = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$work = Join-Path ([IO.Path]::GetTempPath()) ("devstack-tests-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$failures = 0

function Assert-Case([string] $Name, [bool] $Passed, [string] $Detail) {
    if ($Passed) { Write-Output "PASS  $Name" }
    else { Write-Output "FAIL  ${Name}: $Detail"; $script:failures++ }
}

function Write-StackEnv([string[]] $Lines) {
    Set-Content -LiteralPath (Join-Path $work 'stack.env') -Value $Lines -Encoding ascii
}

# Made-up values: these never reach a database.
$validEnv = @(
    '# comment', 'SQL_MODE=', "SQL_PASSWORD='Test-only-1'",
    ('JWT_SECRET=' + ('t' * 40)), 'HTTPS_PORT=', 'FRONTEND_REPO=', 'SMOKE_EMAIL=', '  # indented comment')

# Stand-ins: docker records its arguments and succeeds; Read-Host answers what the case sets.
$global:DevstackDockerCalls = [System.Collections.Generic.List[string]]::new()
$global:DevstackAnswer = ''
function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0 }
function global:Read-Host { param([string] $Prompt, [switch] $AsSecureString) $global:DevstackAnswer }

try {
    $null = New-Item -ItemType Directory -Path $work
    Copy-Item -Path (Join-Path $source 'compose.yaml'), (Join-Path $source 'Caddyfile') -Destination $work
    Copy-Item -Path (Join-Path $source 'scripts') -Destination (Join-Path $work 'scripts') -Recurse
    Write-StackEnv $validEnv

    # --- settings and names, through _common.ps1 dot-sourced from the copy ---
    . (Join-Path $work 'scripts\_common.ps1')
    $ErrorActionPreference = 'Stop'

    foreach ($good in 'demo', 'testcustomer', 'abc', 'a1b2c3', ('a' * 30)) {
        $ok = $true; try { Assert-CustomerName $good } catch { $ok = $false }
        Assert-Case "name accepted: $good" $ok 'refused'
    }
    foreach ($bad in 'ab', 'AB', 'Abc', '1abc', 'a-b', 'a_b', 'a b', 'abc;drop', 'abc]', ('a' * 31), 'master', 'tempdb', 'api', 'www', 'admin', 'portal', 'platform', 'app', 'status', 'internal', '') {
        $refused = $false; try { Assert-CustomerName $bad } catch { $refused = $true }
        Assert-Case "name refused: '$bad'" $refused 'accepted'
    }

    # --- every name the backend reserves (CustomerNames.RESERVED, the one source) is in the scripts' list too ---
    $namesJava = Join-Path (Split-Path -Parent $source) 'src\main\java\com\optimumscs\pos\tenancy\CustomerNames.java'
    $declared = [regex]::Match((Get-Content -Raw -LiteralPath $namesJava), 'RESERVED\s*=\s*Set\.of\(([^)]*)\)').Groups[1].Value
    $backendNames = @([regex]::Matches($declared, '"([a-z0-9-]+)"') | ForEach-Object { $_.Groups[1].Value })
    $absent = @($backendNames | Where-Object { $ReservedNames -notcontains $_ })
    Assert-Case 'the scripts reserve every name CustomerNames.RESERVED does' ($backendNames.Count -ge 19 -and $absent.Count -eq 0) `
        "read $($backendNames.Count) name(s); missing: $($absent -join ', ')"

    $config = Get-StackConfig
    Assert-Case 'defaults' ($config.SqlMode -eq 'container' -and
        $config.SqlUser -eq 'sa' -and $config.SqlHostPort -eq 14333 -and $config.HttpsPort -eq 443 -and
        $config.PortSuffix -eq '' -and $config.FrontendMode -eq 'container' -and $config.StackName -eq 'pos-devstack') 'unexpected defaults'
    Assert-Case 'quotes removed, value kept' ($config.SqlPassword -eq 'Test-only-1') 'quoted value not read'
    Assert-Case 'frontend repository defaults to the sibling folder' ($config.FrontendRepo -eq
        (Join-Path (Split-Path -Parent (Split-Path -Parent $work)) 'beacon-culinary-pos-front-end')) $config.FrontendRepo

    Write-StackEnv ($validEnv + 'HTTPS_PORT=8443')
    $config = Get-StackConfig
    Assert-Case 'another HTTPS port goes into every address' ((Get-CustomerUrl $config 'testcustomer') -eq 'https://testcustomer.pos.localhost:8443') (Get-CustomerUrl $config 'testcustomer')

    $refusals = @{
        'no SQL password'          = @('SQL_PASSWORD=', ('JWT_SECRET=' + ('t' * 40)))
        'SQL password too short'   = @('SQL_PASSWORD=Ab1!xyz', ('JWT_SECRET=' + ('t' * 40)))
        'SQL password digits only' = @('SQL_PASSWORD=12345678', ('JWT_SECRET=' + ('t' * 40)))
        'short JWT secret'         = @("SQL_PASSWORD=Test-only-1", 'JWT_SECRET=short')
        'unknown SQL mode'         = @("SQL_PASSWORD=Test-only-1", ('JWT_SECRET=' + ('t' * 40)), 'SQL_MODE=cloud')
        'container mode needs sa'  = @("SQL_PASSWORD=Test-only-1", ('JWT_SECRET=' + ('t' * 40)), 'SQL_USER=app')
        'unknown frontend mode'    = @("SQL_PASSWORD=Test-only-1", ('JWT_SECRET=' + ('t' * 40)), 'FRONTEND_MODE=static')
    }
    foreach ($case in $refusals.Keys) {
        Write-StackEnv $refusals[$case]
        $refused = $false; try { $null = Get-StackConfig } catch { $refused = $true }
        Assert-Case "settings refused: $case" $refused 'accepted'
    }
    Remove-Item -LiteralPath (Join-Path $work 'stack.env')
    $refused = $false; try { $null = Get-StackConfig } catch { $refused = $_.Exception.Message -like '*stack.env is missing*' }
    Assert-Case 'missing stack.env is explained' $refused 'no clear message'
    Write-StackEnv $validEnv

    $refused = $false; try { Remove-StackDatabase $config 'master' } catch { $refused = $true }
    Assert-Case 'dropping master is refused' ($refused -and -not ($global:DevstackDockerCalls | Where-Object { $_ -like '*DROP*' })) 'not refused'

    Add-ManagedCustomer 'secondcafe'
    $managed = Get-ManagedCustomers
    Assert-Case 'new customers are remembered' (($managed -join ',') -eq 'demo,testcustomer,secondcafe') ($managed -join ',')

    # --- a real native docker that writes to standard error (what Windows PowerShell 5.1 turns into errors) ---
    $fakeBin = Join-Path $work 'fakebin'
    $null = New-Item -ItemType Directory -Path $fakeBin
    Set-Content -LiteralPath (Join-Path $fakeBin 'docker.cmd') -Encoding ascii -Value @(
        '@echo Unable to find image ''example:1'' locally 1>&2', '@echo pulled-and-ran', '@exit /b 0')
    Remove-Item Function:\docker
    $savedPath = $env:Path
    $env:Path = "$fakeBin;$env:Path"
    try {
        $ErrorActionPreference = 'Stop'
        $lines = $null; $threw = $null
        try { $lines = Invoke-Docker @('run', 'example:1') } catch { $threw = $_.Exception.Message }
        Assert-Case 'docker writing to standard error does not stop the scripts' ($null -eq $threw -and $LASTEXITCODE -eq 0 -and
            ($lines -join ' ') -like '*pulled-and-ran*') "threw: $threw"
    } finally {
        $env:Path = $savedPath
        function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0 }
    }

    # --- T1-1: the customers' login secrets and the platform settings ---
    $made = 'Made-Up-Pw1!'
    Write-StackEnv ($validEnv + @('SECRET_DEMO_DB_LOGIN=pos_demo', "SECRET_DEMO_DB_PASSWORD=$made",
        'SECRET_DEMO_DB_MIGRATION_LOGIN=pos_demo_migrate', 'SECRET_DEMO_DB_MIGRATION_PASSWORD=Made-Up-Pw6!',
        'SECRET_TESTCUSTOMER_DB_LOGIN=sa', 'SECRET_TESTCUSTOMER_DB_PASSWORD=weak',
        'SECRET_THIRDCAFE_DB_LOGIN=pos_thirdcafe', 'SECRET_THIRDCAFE_DB_PASSWORD=Made-Up-Pw7!',
        'SECRET_FOURTHCAFE_DB_LOGIN=pos_fourthcafe', 'SECRET_FOURTHCAFE_DB_PASSWORD=Made-Up-Pw8!',
        'SECRET_FOURTHCAFE_DB_MIGRATION_LOGIN=pos_fourthcafe', 'SECRET_FOURTHCAFE_DB_MIGRATION_PASSWORD=Made-Up-Pw9!'))
    $config = Get-StackConfig
    $secrets = Get-CustomerSecretValues $config 'demo'
    Assert-Case 'a customer''s login and password come from SECRET_<NAME>_DB_*' ($secrets.Login -eq 'pos_demo' -and
        $secrets.Password -eq $made -and $secrets.LoginSecret -eq 'demo-db-login' -and
        $secrets.PasswordSecret -eq 'demo-db-password') 'wrong values'
    Assert-Case 'T1-4: its migration login comes from SECRET_<NAME>_DB_MIGRATION_*' ($secrets.MigrationLogin -eq 'pos_demo_migrate' -and
        $secrets.MigrationPassword -eq 'Made-Up-Pw6!' -and $secrets.MigrationLoginSecret -eq 'demo-db-migration-login' -and
        $secrets.MigrationPasswordSecret -eq 'demo-db-migration-password') 'wrong values'
    $message = ''; try { $null = Get-CustomerSecretValues $config 'thirdcafe' } catch { $message = $_.Exception.Message }
    Assert-Case 'T1-4: a missing migration login names the setting' ($message -like '*SECRET_THIRDCAFE_DB_MIGRATION_LOGIN is not set*') $message
    $message = ''; try { $null = Get-CustomerSecretValues $config 'fourthcafe' } catch { $message = $_.Exception.Message }
    Assert-Case 'T1-4: the migration login is not the app login' ($message -like '*SECRET_FOURTHCAFE_DB_MIGRATION_LOGIN must be a login of its own*') $message
    $message = ''; try { $null = Get-CustomerSecretValues $config 'testcustomer' } catch { $message = $_.Exception.Message }
    Assert-Case 'sa is refused as a customer login' ($message -like '*SECRET_TESTCUSTOMER_DB_LOGIN must be a login of its own*') $message
    $message = ''; try { $null = Get-CustomerSecretValues $config 'secondcafe' } catch { $message = $_.Exception.Message }
    Assert-Case 'a missing customer secret names the setting' ($message -like '*SECRET_SECONDCAFE_DB_LOGIN is not set*') $message
    foreach ($bad in 'weak', 'alllowercase', "Quote'Pw1!") {
        $message = ''; try { Assert-LoginPassword 'SECRET_X_DB_PASSWORD' $bad } catch { $message = $_.Exception.Message }
        Assert-Case "a weak or quoted login password is refused, naming the setting only" ($message -like 'SECRET_X_DB_PASSWORD must*' -and
            -not $message.Contains($bad)) $message
    }
    $message = ''; try { Assert-PlatformSettings $config } catch { $message = $_.Exception.Message }
    Assert-Case 'a missing platform password is reported' ($message -like 'PLATFORM_DB_PASSWORD is not set*') $message
    Write-StackEnv ($validEnv + 'PLATFORM_DATABASE=Pos-Platform')
    $refused = $false; try { $null = Get-StackConfig } catch { $refused = $_.Exception.Message -like 'PLATFORM_DATABASE must*' }
    Assert-Case 'a bad platform database name is refused' $refused 'accepted'
    Write-StackEnv $validEnv
    $config = Get-StackConfig
    Assert-Case 'the platform database defaults to pos_platform' ($config.PlatformDatabase -eq 'pos_platform') $config.PlatformDatabase

    # The login's password goes to sqlcmd as an environment variable named on the docker command line, never as a value.
    $global:DevstackDockerCalls.Clear()
    Set-DatabaseLogin $config 'pos_demo' $made 'demo'
    $calls = $global:DevstackDockerCalls -join "`n"
    Assert-Case 'a login''s password never appears on a docker command line' (-not $calls.Contains($made) -and
        $calls.Contains('-e DEVSTACK_LOGIN_PASSWORD') -and $calls.Contains('$(DEVSTACK_LOGIN_PASSWORD)')) 'the password or the variable is wrong'
    Assert-Case 'the login''s password is not left in the environment' ($null -eq [Environment]::GetEnvironmentVariable('DEVSTACK_LOGIN_PASSWORD')) 'still set'
    Assert-Case 'T1-4: an owner login is made db_owner' ($calls.Contains('ALTER ROLE db_owner ADD MEMBER [pos_demo]')) 'not db_owner'
    $global:DevstackDockerCalls.Clear()
    Set-DatabaseLogin $config 'pos_demo' $made 'demo' 'app'
    $calls = $global:DevstackDockerCalls -join "`n"
    Assert-Case 'T1-4: the app login reads, writes and executes, and is taken out of db_owner' (
        $calls.Contains('ALTER ROLE db_owner DROP MEMBER [pos_demo]') -and $calls.Contains('ALTER ROLE db_datareader ADD MEMBER') -and
        $calls.Contains('ALTER ROLE db_datawriter ADD MEMBER') -and $calls.Contains('GRANT EXECUTE TO [pos_demo]') -and
        -not $calls.Contains('db_owner ADD MEMBER') -and -not $calls.Contains($made)) 'wrong rights'

    # T1-4: the migration command runs in a Java container on the stack network; passwords only as -e NAME.
    Write-StackEnv ($validEnv + @('PLATFORM_DB_PASSWORD=Made-Up-Pw2!', 'SECRET_DEMO_DB_LOGIN=pos_demo',
        'SECRET_DEMO_DB_PASSWORD=Made-Up-Pw3!', 'SECRET_DEMO_DB_MIGRATION_LOGIN=pos_demo_migrate',
        'SECRET_DEMO_DB_MIGRATION_PASSWORD=Made-Up-Pw6!', 'SECRET_TESTCUSTOMER_DB_LOGIN=pos_testcustomer',
        'SECRET_TESTCUSTOMER_DB_PASSWORD=Made-Up-Pw4!', 'SECRET_TESTCUSTOMER_DB_MIGRATION_LOGIN=pos_testcustomer_migrate',
        'SECRET_TESTCUSTOMER_DB_MIGRATION_PASSWORD=Made-Up-Pw10!', 'SECRET_SECONDCAFE_DB_LOGIN=pos_secondcafe',
        'SECRET_SECONDCAFE_DB_PASSWORD=Made-Up-Pw5!', 'SECRET_SECONDCAFE_DB_MIGRATION_LOGIN=pos_secondcafe_migrate',
        'SECRET_SECONDCAFE_DB_MIGRATION_PASSWORD=Made-Up-Pw11!'))
    $config = Get-StackConfig

    # A full reset's retired databases: none when it isn't there; otherwise its own logins, never a current customer's.
    function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0
        if (($args -join ' ') -like '*sys.databases*') { '0' } }
    Assert-Case 'reset: no retired database, nothing to drop' (@(Get-RetiredStackDatabases $config).Count -eq 0) 'found one'
    function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0
        $line = $args -join ' '
        if ($line -like '*sys.databases*') { '1' } elseif ($line -like '*sys.database_principals*') { 'pos_old'; 'pos_demo'; 'pos_old_migrate' } }
    $found = @(Get-RetiredStackDatabases $config)
    Assert-Case 'reset: the retired beaconculinary, with only its own logins (not demo''s)' ($found.Count -eq 1 -and
        $found[0].Name -eq 'beaconculinary' -and ($found[0].Logins -join ',') -eq 'pos_old,pos_old_migrate') "$($found.Logins -join ',')"
    function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0 }

    $savedJar = $script:Jar
    $script:Jar = Join-Path $work "stand-in.jar"
    Set-Content -LiteralPath $script:Jar -Value "stand-in"
    try {
        $global:DevstackDockerCalls.Clear()
        $code = Invoke-MigrateCustomers $config @('--customer', 'testcustomer')
        $call = $global:DevstackDockerCalls -join "`n"
        Assert-Case 'T1-4: the migration command runs in the Java container on the stack network, secrets by name only' ($code -eq 0 -and
            $call -like "run --rm *-e APP_TENANCY_PLATFORM_PASSWORD*-e SECRET_TESTCUSTOMER_DB_MIGRATION_PASSWORD*--network*eclipse-temurin:17-jre-jammy java*MigrateCustomersCommand*--customer testcustomer" -and
            -not $call.Contains("Made-Up-Pw")) $call
        Assert-Case 'T1-4: no secret is left in the environment after the command' (
            $null -eq [Environment]::GetEnvironmentVariable('APP_TENANCY_PLATFORM_PASSWORD') -and
            $null -eq [Environment]::GetEnvironmentVariable('SECRET_TESTCUSTOMER_DB_MIGRATION_PASSWORD')) 'still set'
        Assert-Case 'T3-2: the migration command reads the secret store''s two folders, read-only' (
            $call -like '*-e APP_SECRETS_DIRECTORIES*' -and $call -like '*\.secrets\app:/secrets/app:ro*' -and
            $call -like '*\.secrets\worker:/secrets/worker:ro*') $call
    } finally {
        $script:Jar = $savedJar
    }

    # --- T3-2: the provisioning worker on the stack ---
    $compose = Get-Content -LiteralPath (Join-Path $work 'compose.yaml') -Raw
    $backend = [regex]::Match($compose, '(?ms)^  backend:\r?\n(.*?)(?=^  \S)').Groups[1].Value
    $provisioner = [regex]::Match($compose, '(?ms)^  provisioner:\r?\n(.*?)(?=^  \S)').Groups[1].Value
    Assert-Case 'T3-2: the backend reads the app folder only, read-only, and never gets the provisioner login' (
        $backend -like '*./.secrets/app:/secrets/app:ro*' -and $backend -notlike '*/secrets/worker*' -and
        $backend -notlike '*PROVISIONER*' -and $backend -notlike '*PROVISIONING_SQL*' -and $backend -cnotmatch 'SECRET_\w+_MIGRATION') 'backend block'
    Assert-Case 'T3-2: the worker has the provisioner login and both folders, with the portal only' (
        $provisioner -like '*profiles: `[portal`]*' -and $provisioner -like '*PROVISIONING_SQL_PASSWORD: ${PROVISIONER_DB_PASSWORD:-}*' -and
        $provisioner -like '*./.secrets/app:/secrets/app*' -and $provisioner -like '*./.secrets/worker:/secrets/worker*' -and
        $provisioner -like '*ProvisioningWorkerCommand*') 'provisioner block'
    $ignored = Get-Content -LiteralPath (Join-Path (Split-Path -Parent $source) '.gitignore')
    Assert-Case 'T3-2: the secret store''s folders are git-ignored' ($ignored -contains 'devstack/.secrets/') 'not ignored'

    $savedEnv = Get-Content -LiteralPath (Join-Path $work 'stack.env')
    Write-StackEnv ($validEnv + @('PLATFORM_DB_PASSWORD=Made-Up-Pw2!', 'PORTAL_ENABLED=true'))
    $config = Get-StackConfig
    Set-ComposeEnvironment $config $null
    Assert-Case 'T3-2: the portal turns the worker''s profile on' ($env:COMPOSE_PROFILES -split ',' -contains 'portal') $env:COMPOSE_PROFILES
    $message = ''; try { Initialize-Provisioner $config } catch { $message = $_.Exception.Message }
    Assert-Case 'T3-2: a missing provisioner password names the setting' ($message -like '*PROVISIONER_DB_PASSWORD is not set*') $message
    Write-StackEnv ($validEnv + @('PLATFORM_DB_PASSWORD=Made-Up-Pw2!', 'PORTAL_ENABLED=true', 'PROVISIONER_DB_PASSWORD=Made-Up-Pw2!'))
    $message = ''; try { Initialize-Provisioner (Get-StackConfig) } catch { $message = $_.Exception.Message }
    Assert-Case 'T3-2: the provisioner''s password is its own' ($message -like '*must be a password of its own*') $message
    Write-StackEnv ($validEnv + @('PLATFORM_DB_PASSWORD=Made-Up-Pw2!', 'PORTAL_ENABLED=true', 'PROVISIONER_DB_PASSWORD=Made-Up-Pw12!'))
    $global:DevstackDockerCalls.Clear()
    Initialize-Provisioner (Get-StackConfig)
    $calls = $global:DevstackDockerCalls -join "`n"
    Assert-Case 'T3-2: the provisioner login creates databases and logins, its password by name only' (
        $calls -like '*-e DEVSTACK_LOGIN_PASSWORD*' -and $calls -like '*ALTER SERVER ROLE `[dbcreator`] ADD MEMBER `[pos_provisioner`]*' -and
        $calls -like '*ALTER SERVER ROLE `[securityadmin`] ADD MEMBER `[pos_provisioner`]*' -and -not $calls.Contains('Made-Up-Pw12!') -and
        $null -eq [Environment]::GetEnvironmentVariable('DEVSTACK_LOGIN_PASSWORD')) $calls
    Assert-Case 'T3-2: the secret store''s folders are made' ((Test-Path (Join-Path $work '.secrets\app')) -and
        (Test-Path (Join-Path $work '.secrets\worker'))) 'missing'
    Write-StackEnv $savedEnv
    $config = Get-StackConfig

    # --- check-all.ps1 with every step skipped: passes, reports each step, keeps a log folder ---
    $checkAll = Join-Path $work 'scripts\check-all.ps1'
    $shell = (Get-Process -Id $PID).Path
    $lines = @(& $shell -NoProfile -ExecutionPolicy Bypass -File $checkAll -SkipBackend -SkipFrontend -SkipStack *>&1 | ForEach-Object { "$_" })
    $code = $LASTEXITCODE
    $skips = @($lines | Where-Object { $_ -match '^\S.*\sSKIP\s' }).Count
    $logs = @(Get-ChildItem -LiteralPath (Join-Path $work '.logs') -Directory -Filter 'check-*' -ErrorAction SilentlyContinue)
    Assert-Case 'check-all with everything skipped passes and lists all thirteen steps' ($code -eq 0 -and $skips -eq 13 -and
        ($lines -join "`n") -match 'Overall: PASS' -and $logs.Count -eq 1) "exit $code, $skips skipped rows, $($logs.Count) log folder(s)"

    # --- reset.ps1, run as a script from the copy ---
    # T1-1: reset checks the platform and login secrets before it asks; made-up values let it get that far (the
    # T1-4 migration logins' are still in stack.env from the case above).
    $reset = Join-Path $work 'scripts\reset.ps1'
    $global:DevstackDockerCalls.Clear()
    $threw = $false
    try { & $reset -Customer 'othercustomer' *> $null } catch { $threw = $_.Exception.Message -like "*isn't one of the stack's customers*" }
    Assert-Case 'reset refuses a database that is not the stack''s' ($threw -and -not ($global:DevstackDockerCalls | Where-Object { $_ -like 'run *' -or $_ -like '*compose*stop*' })) 'not refused'

    $global:DevstackDockerCalls.Clear()
    $global:DevstackAnswer = 'reset'
    $global:LASTEXITCODE = 0
    try { & $reset *> $null; $code = $LASTEXITCODE } catch { $code = "threw: $($_.Exception.Message)" }
    # T3 follow-up: a full reset reads (SELECT) before asking, to list the customers made in the portal; nothing more.
    $changes = '*compose*stop*', '*DROP *', '*CREATE *', '*ALTER *', '*DELETE *'
    $touched = $global:DevstackDockerCalls | Where-Object { $call = $_; @($changes | Where-Object { $call -like $_ }).Count -gt 0 }
    Assert-Case 'reset does nothing without RESET typed exactly' ($code -eq 1 -and -not $touched) "exit $code; docker: $($touched -join ' | ')"

    # --- T3 follow-up: a full reset lists the customers made in the portal before asking, and removes them only after ---
    # The stand-in answers the listing's queries: what SQL Server and the platform database would hold.
    $global:DevstackSqlRows = [ordered]@{
        "FROM sys.databases WHERE name LIKE 'pos[_]%'" = @('pos_platform', 'pos_shop_one')
        "FROM sys.databases WHERE name = N'pos_platform'" = @('pos_platform')
        'FROM sys.server_principals' = @('pos_shop_one_app', 'pos_demo_migrate', 'pos_lost_login_migrate')
        'SELECT slug FROM tenants' = @('demo', 'testcustomer', 'shop-one', 'only-platform')
    }
    function global:docker {
        $line = $args -join ' '
        $global:DevstackDockerCalls.Add($line); $global:LASTEXITCODE = 0
        foreach ($key in $global:DevstackSqlRows.Keys) { if ($line.Contains($key)) { $global:DevstackSqlRows[$key] } }
    }
    $secretsDir = Join-Path $work '.secrets'
    foreach ($file in 'app\shop-one-db-login', 'worker\shop-one-db-migration-password', 'app\demo-db-login', 'app\notes.txt') {
        $path = Join-Path $secretsDir $file
        $null = New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force
        Set-Content -LiteralPath $path -Value 'made-up' -Encoding ascii
    }
    $global:DevstackDockerCalls.Clear()
    $global:DevstackAnswer = 'no'
    $global:LASTEXITCODE = 0
    $lines = @(); $code = $null
    try { $lines = @(& $reset *>&1 | ForEach-Object { "$_" }); $code = $LASTEXITCODE } catch { $code = "threw: $($_.Exception.Message)" }
    $listed = @($lines | Where-Object { $_ -match '^  \S+: ' })
    $expected = @('  lost-login: logins pos_lost_login_migrate', '  only-platform: its platform rows',
        '  shop-one: database pos_shop_one; logins pos_shop_one_app; secret files app\shop-one-db-login, worker\shop-one-db-migration-password; its platform rows')
    $touched = $global:DevstackDockerCalls | Where-Object { $call = $_; @($changes | Where-Object { $call -like $_ }).Count -gt 0 }
    Assert-Case 'a full reset lists exactly the customers made in the portal, and what each has, before asking' (
        ($listed -join "`n") -ceq ($expected -join "`n")) "listed:`n$($listed -join "`n")"
    Assert-Case '... and removes nothing without RESET' ($code -eq 1 -and -not $touched -and
        (Test-Path -LiteralPath (Join-Path $secretsDir 'app\shop-one-db-login'))) "exit $code; docker: $($touched -join ' | ')"

    $global:DevstackDockerCalls.Clear()
    $config = Get-StackConfig
    Remove-PortalCustomer $config 'shop-one'
    $calls = $global:DevstackDockerCalls -join "`n"
    Assert-Case 'removing a portal customer drops its database and two logins, deletes its platform rows and secret files' (
        $calls.Contains('DROP DATABASE [pos_shop_one]') -and $calls.Contains('DROP LOGIN [pos_shop_one_app]') -and
        $calls.Contains('DROP LOGIN [pos_shop_one_migrate]') -and $calls.Contains("DELETE FROM tenants WHERE id = @t") -and
        -not (Test-Path -LiteralPath (Join-Path $secretsDir 'app\shop-one-db-login')) -and
        -not (Test-Path -LiteralPath (Join-Path $secretsDir 'worker\shop-one-db-migration-password')) -and
        (Test-Path -LiteralPath (Join-Path $secretsDir 'app\demo-db-login')) -and (Test-Path -LiteralPath (Join-Path $secretsDir 'app\notes.txt'))) $calls
    foreach ($own in 'demo', 'testcustomer', 'admin', 'portal', 'Shop-One', 'a--b', 'pos_x', '') {
        $global:DevstackDockerCalls.Clear()
        $refused = $false; try { Remove-PortalCustomer $config $own } catch { $refused = $true }
        Assert-Case "removing '$own' as a portal customer is refused" ($refused -and $global:DevstackDockerCalls.Count -eq 0) 'not refused'
    }

    # Only the stack's own SQL Server container: with your own server it stops, changing nothing, even after RESET.
    $savedEnv = @(Get-Content -LiteralPath (Join-Path $work 'stack.env'))
    Write-StackEnv (@($savedEnv | Where-Object { $_ -notlike 'SQL_MODE=*' }) + 'SQL_MODE=host')
    $global:DevstackDockerCalls.Clear()
    $global:DevstackAnswer = 'RESET'
    $message = ''; try { & $reset *> $null } catch { $message = $_.Exception.Message }
    $touched = $global:DevstackDockerCalls | Where-Object { $call = $_; @($changes | Where-Object { $call -like $_ }).Count -gt 0 }
    Assert-Case 'with your own SQL Server, a full reset that finds portal customers stops, changing nothing' (
        $message -like "*stack's own SQL Server container*Nothing changed.*" -and -not $touched) "message '$message'; docker: $($touched -join ' | ')"
    Write-StackEnv $savedEnv

    # Nothing made in the portal: nothing listed.
    $global:DevstackSqlRows = @{}
    Remove-Item -LiteralPath (Join-Path $secretsDir 'app\demo-db-login'), (Join-Path $secretsDir 'app\notes.txt')
    $global:DevstackAnswer = 'no'
    $lines = @(); try { $lines = @(& $reset *>&1 | ForEach-Object { "$_" }) } catch { $lines = @("threw: $($_.Exception.Message)") }
    Assert-Case 'with no portal customers, a full reset lists none' (-not ($lines -match 'made in the portal') -and
        ($lines -match 'Nothing changed')) ($lines -join ' | ')
    function global:docker { $global:DevstackDockerCalls.Add(($args -join ' ')); $global:LASTEXITCODE = 0 }

    # --- down.ps1 stops every profile compose.yaml uses (T3-2 left the provisioner running) ---
    $global:DevstackDockerCalls.Clear()
    $env:COMPOSE_PROFILES = ''
    try { & (Join-Path $work 'scripts\down.ps1') *> $null } catch { }
    $used = [regex]::Matches((Get-Content -Raw (Join-Path $work 'compose.yaml')), 'profiles:\s*\[([^\]]+)\]') |
        ForEach-Object { $_.Groups[1].Value -split ',' } | ForEach-Object { $_.Trim(" '`"") } | Sort-Object -Unique
    $listed = $env:COMPOSE_PROFILES -split ','
    $missing = @($used | Where-Object { $listed -notcontains $_ })
    $downCalled = @($global:DevstackDockerCalls | Where-Object { $_ -like '*compose*down*' }).Count -gt 0
    Assert-Case 'down stops every compose profile' ($used.Count -ge 3 -and $missing.Count -eq 0 -and $downCalled) "profiles '$env:COMPOSE_PROFILES'; missing: $($missing -join ',')"
} finally {
    Remove-Item Function:\docker, Function:\Read-Host -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($failures -gt 0) { Write-Output "$failures case(s) failed"; exit 1 }
Write-Output 'All cases passed'
exit 0
