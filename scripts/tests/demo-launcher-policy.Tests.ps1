# Run with PowerShell 7.4+: pwsh -NoProfile -File scripts/tests/demo-launcher-policy.Tests.ps1
# No Docker, network, database, service, or real installation identifiers are used.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$launcher = Join-Path $root 'scripts/KaiPay-Demo.ps1'
$source = [IO.File]::ReadAllText($launcher)
$tokens = $null; $errors = $null
$ast = [Management.Automation.Language.Parser]::ParseInput($source, [ref]$tokens, [ref]$errors)
if ($errors.Count) { throw "Launcher parse failed: $errors" }
function Import-Function([string]$Name) {
    $matches = @($ast.FindAll({ param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -ceq $Name }, $true))
    if ($matches.Count -ne 1) { throw "Expected exactly one function: $Name" }
    # Define in script scope, without executing the launcher's top-level entrypoint.
    $definition = $matches[0].Extent.Text -replace '^function\s+', 'function script:'
    Invoke-Expression $definition
}
function Assert-True([bool]$Condition, [string]$Message) { if (!$Condition) { throw $Message } }
function Assert-Throws([scriptblock]$Block, [string]$Label, [string]$Expected = '') {
    $threw = $false
    try { & $Block | Out-Null } catch {
        $threw = $true
        if ($Expected -and $_.Exception.Message -notmatch $Expected) { throw "Unexpected error for ${Label}: $($_.Exception.Message)" }
    }
    if (!$threw) { throw "Expected refusal: $Label" }
}
foreach ($name in @('Read-ProtectedIdentities', 'Assert-UnprotectedIdentity', 'Assert-DatabaseIdentity', 'Assert-Targets',
    'Assert-Generation', 'Assert-EstablishedGeneration', 'Get-GenerationTopics',
    'Get-GenerationTopicIds', 'Test-RecordedTarget', 'Stop-Runtime', 'Show-Status', 'Start-Runtime',
    'Get-MigrationScripts', 'Get-MigrationVersions', 'Get-PendingMigrations', 'Assert-UpgradeAllowed', 'Test-BackendArtifact',
    'Initialize-PortalKey', 'Find-Jdk25', 'Get-Jdk')) {
    Import-Function $name
}
$migrationPath = Join-Path $root 'backend/src/main/resources/db/migration'
$pendingMigrations = @()
$UpgradeDatabase = $false
$IntegrationPort = 0
$instance = [ordered]@{ name = 'kaipay'; postgresPort = 25432; kafkaPort = 29092; backendPort = 28080; frontendPort = 28081 }
$isolatedInstance = $false
$tmp = Join-Path ([IO.Path]::GetTempPath()) ('kaipay-policy-test-' + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $tmp
$protectedPath = Join-Path $tmp 'protected-identities.txt'
try {
    Assert-Throws { Read-ProtectedIdentities } 'missing policy' 'policy is missing or unreadable'
    $protectedPath = $tmp
    Assert-Throws { Read-ProtectedIdentities } 'unreadable policy path' 'policy is missing or unreadable'
    $protectedPath = Join-Path $tmp 'protected-identities.txt'
    foreach ($invalid in @('', "`n", 'broken', '123456789012|', '123456789012|01',
        "123456789012|42`n123456789012|42", "123456789012|42`n`n123456789012|43", '123456789012|42|extra',
        '18446744073709551616|42', '123456789012|4294967296')) {
        [IO.File]::WriteAllText($protectedPath, $invalid)
        Assert-Throws { Read-ProtectedIdentities } "invalid policy: $invalid" 'identity policy'
    }
    [IO.File]::WriteAllBytes($protectedPath, [byte[]](0xff, 0xff))
    Assert-Throws { Read-ProtectedIdentities } 'invalid UTF-8' 'policy is missing or unreadable'
    [IO.File]::WriteAllText($protectedPath, '123456789012|42')
    $policy = Read-ProtectedIdentities
    Assert-Throws { Assert-UnprotectedIdentity '123456789012' '42' $policy } 'protected identity' 'protected PostgreSQL identity'
    Assert-UnprotectedIdentity '123456789012' '43' $policy
    Assert-Throws { Assert-UnprotectedIdentity '123456789012' '00042' $policy } 'alternate numeric spelling' 'protected PostgreSQL identity'
    Write-Host 'PASS policy refusal and same-cluster permitted database'

    # Empty files stand in for the executables; the fake reports the version named by each folder, or java_javac if they differ.
    function New-FixtureJdk([string]$Name, [string[]]$Tools = @('java', 'javac'), [string]$Parent = 'jdks') {
        $bin = New-Item -ItemType Directory -Path (Join-Path $tmp "$Parent/$Name/bin")
        foreach ($tool in $Tools) { $null = New-Item -ItemType File -Path (Join-Path $bin.FullName "$tool.exe") }
        return $bin.Parent.FullName
    }
    function Invoke-Native([string]$Executable, [string[]]$Arguments) {
        $java, $javac = (Split-Path -Leaf (Split-Path -Parent (Split-Path -Parent $Executable))) -split '_'
        $vendor = $Executable -match 'Adoptium' ? 'openjdk' : 'java'
        if ((Split-Path -Leaf $Executable) -ceq 'java.exe') { return "$vendor $java 2026-10-25 LTS" }
        return "javac $($javac ? $javac : $java)"
    }
    $jdk25 = New-FixtureJdk '25.0.5.0.3'
    $otherJdks = @(@('21.0.12', '26', '21.0.12_25.0.1', '25.0.1_21.0.12', '250.0.1_25.0.1', '25.0.1_250.0.1') | ForEach-Object { New-FixtureJdk $_ }) +
        @((New-FixtureJdk '25.0.2' @('java')), (New-FixtureJdk '25.0.3' @('javac')), (Join-Path $tmp 'jdks/absent'))
    foreach ($other in $otherJdks) {
        Assert-True (!(Find-Jdk25 @($other))) "A folder without a complete JDK 25 was accepted: $other"
        $JdkHome = $other
        Assert-Throws { Get-Jdk } "-JdkHome $other" 'must point to a working JDK 25 installation'
    }
    Assert-True ((Find-Jdk25 ($otherJdks + $jdk25)) -ceq $jdk25) 'JDK 25 was not found after other versions.'
    $JdkHome = $jdk25
    Assert-True ((Get-Jdk) -ceq $jdk25) '-JdkHome with JDK 25 was refused.'
    # Without -JdkHome: JAVA_HOME first, then PATH, then the vendor folders under Program Files.
    $JdkHome = ''
    $jdk21 = $otherJdks[0]
    $installed = New-FixtureJdk '25' -Parent 'installed/Eclipse Adoptium'
    $null = New-FixtureJdk '21.0.12' -Parent 'installed/Java'
    $previous = @{ JAVA_HOME = $env:JAVA_HOME; PATH = $env:PATH; ProgramFiles = $env:ProgramFiles }
    try {
        $env:PATH = "$jdk21/bin"; $env:ProgramFiles = Join-Path $tmp 'installed'
        $env:JAVA_HOME = $jdk25
        Assert-True ((Get-Jdk) -ceq $jdk25) 'JDK 25 in JAVA_HOME was not selected.'
        $env:JAVA_HOME = $jdk21; $env:PATH = "$jdk25/bin"
        Assert-True ((Get-Jdk) -ceq $jdk25) 'JDK 25 on PATH was not selected before the installed one.'
        $env:PATH = "$jdk21/bin"
        Assert-True ((Get-Jdk) -ceq $installed) 'An installed JDK 25 was not found behind JDK 21 in JAVA_HOME and PATH.'
        $env:ProgramFiles = Join-Path $tmp 'absent'
        Assert-Throws { Get-Jdk } 'only JDK 21 available' 'JDK 25 was not found'
    } finally {
        foreach ($name in $previous.Keys) {
            if ($null -eq $previous[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
            else { Set-Item -LiteralPath "Env:$name" -Value $previous[$name] }
        }
    }
    Write-Host 'PASS only a complete JDK 25 is accepted'

    # Exercise actual Start entrypoint with fakes that fail if execution reaches any
    # tool, build, reservation or process launch before policy denial.
    $script:sideEffects = 0
    function Read-Target { return @{ postgresSystemId = '123456789012'; postgresDatabaseOid = '42' } }
    function Get-Jdk { $script:sideEffects++; throw 'unexpected JDK access' }
    function Connect-Docker { $script:sideEffects++; throw 'unexpected Docker access' }
    function Invoke-Build { $script:sideEffects++; throw 'unexpected build' }
    function Start-App { $script:sideEffects++; throw 'unexpected start' }
    try { Start-Runtime; throw 'Start unexpectedly succeeded' }
    catch { Assert-True ($_.Exception.Message -match 'protected PostgreSQL identity') 'Start failed for a reason other than the protected identity.' }
    Assert-True ($script:sideEffects -eq 0) 'Protected Start reached a side effect.'
    Remove-Item -LiteralPath $protectedPath
    try { Start-Runtime; throw 'Start unexpectedly succeeded' }
    catch { Assert-True ($_.Exception.Message -match 'policy is missing or unreadable') 'Start failed for a reason other than missing policy.' }
    Assert-True ($script:sideEffects -eq 0) 'Missing-policy Start reached a side effect.'
    Write-Host 'PASS early Start refusal'

    # The observed ID is obtained independently from the expected manifest. Fake
    # only container metadata and the psql output, and assert refusal happens
    # before a second query can inspect application tables.
    [IO.File]::WriteAllText($protectedPath, '123456789012|42')
    $engine = 'fixture-engine'
    $dependencies = [ordered]@{ postgres = @{}; kafka = @{} }
    $observedTarget = @{ engine = $engine; postgresSystemId = '123456789012'; postgresDatabaseOid = '43';
        kafkaVolume = 'fixture-volume'; kafkaClusterId = 'fixture-cluster' }
    function Get-Container([string]$Name) { return @{ state = 'running'; id = $Name } }
    function Assert-ComposeContainer { }
    function Assert-MountedTarget { }
    function Test-DependencyReady { return $true }
    $script:queries = 0
    $script:firstQuery = $null
    $script:databaseResult = 'kaipay|123456789012|42'
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        $script:queries++
        if ($script:queries -gt 1) { throw 'Unexpected query after observed mismatch' }
        $script:firstQuery = $Arguments
        return $script:databaseResult
    }
    # The first container-side query must use the maintenance database, never kaipay.
    function Assert-MaintenanceFirst([string]$Label) {
        $arguments = @($script:firstQuery)
        $databaseIndex = [Array]::IndexOf($arguments, '-d')
        Assert-True ($databaseIndex -ge 0 -and $arguments[$databaseIndex + 1] -ceq 'postgres' -and
            @($arguments | Where-Object { $_ -ceq '-d' }).Count -eq 1 -and $arguments[-1] -like "*current_database()='postgres'*") "$Label did not query the maintenance database first."
    }
    try { Assert-Targets $observedTarget; throw 'Expected protected observed identity refusal' }
    catch { Assert-True ($_.Exception.Message -match 'protected PostgreSQL identity') 'Unexpected error for protected observed identity.' }
    Assert-True ($script:queries -eq 1) 'Protected observed identity did not stop before schema query.'
    Assert-MaintenanceFirst 'Protected observed identity'
    $script:queries = 0; $script:databaseResult = 'kaipay|123456789012|44'
    try { Assert-Targets $observedTarget; throw 'Expected mismatched observed identity refusal' }
    catch { Assert-True ($_.Exception.Message -match 'identity mismatch') 'Unexpected error for observed mismatch.' }
    Assert-True ($script:queries -eq 1) 'Observed mismatch did not stop before schema query.'
    Assert-MaintenanceFirst 'Observed mismatch'
    Write-Host 'PASS independently observed protected identity and mismatch refusal, maintenance database first'

    # Exercise real mount validation against a synthetic container; no filesystem
    # or container operations are needed for Kafka volume/image comparison.
    Import-Function 'Assert-MountedTarget'
    $mountTarget = @{ kafkaVolume = 'wanted'; kafkaImage = 'sha256:fake' }
    $syntheticContainer = @{ image = 'sha256:fake'; mounts = @(@{ Destination = '/var/lib/kafka/data'; Type = 'volume'; Name = 'other'; RW = $true }) }
    Assert-Throws { Assert-MountedTarget 'kafka' $syntheticContainer $mountTarget } 'wrong Kafka volume' 'persistent data mount'
    $syntheticContainer.mounts[0].Name = 'wanted'
    Assert-MountedTarget 'kafka' $syntheticContainer $mountTarget
    $syntheticContainer.image = 'sha256:other'
    Assert-Throws { Assert-MountedTarget 'kafka' $syntheticContainer $mountTarget } 'wrong Kafka image' 'persistent data mount'
    # Stub mount checking again to reach the independent broker cluster check.
    function Assert-MountedTarget { }
    $script:queries = 0
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        $script:queries++
        if ($Arguments[-1] -like '*pg_control_system*') { return 'kaipay|123456789012|43' }
        if ($Arguments[-1] -like '*pg_class*') { return '0' }
        if ($Arguments[2] -like '*kafka-metadata-quorum.sh') { return 'ClusterId: unexpectedcluster' }
        throw 'Unexpected query after Kafka cluster mismatch'
    }
    try { Assert-Targets $observedTarget; throw 'Expected Kafka cluster mismatch refusal' }
    catch { Assert-True ($_.Exception.Message -match 'Kafka cluster identity mismatch') 'Unexpected error for Kafka cluster mismatch.' }
    Assert-True ($script:queries -eq 4) 'Kafka mismatch did not stop at metadata.'
    Write-Host 'PASS synthetic Kafka volume, image and cluster checks'

    # Migration history: expected versions come from this checkout's scripts, in numeric order.
    $scripts = @(Get-ChildItem -LiteralPath $migrationPath -File | ForEach-Object Name)
    $versions = @(Get-MigrationVersions (Get-MigrationScripts))
    $expected = @($scripts | ForEach-Object { [int]($_.Substring(1) -split '__')[0] } | Sort-Object)
    Assert-True ($scripts.Count -ge 12 -and ($versions -join ',') -ceq ($expected -join ',')) 'Checkout migrations were not read in numeric order.'
    foreach ($invalid in @(@(), @('R__views.sql'), @('V1__a.sql', 'V1.1__b.sql'), @('V1__a.sql', 'V1__b.sql'), @('V01__a.sql'), @('v1__a.sql'), @('V1_a.sql'), @('V1__a.sql.bak'))) {
        Assert-Throws { Get-MigrationVersions $invalid } "migration scripts: $($invalid -join ' ')" 'Unsupported migration script|missing or share'
    }
    Assert-True (@(Get-PendingMigrations '1,2,3|true' @(1, 2, 3)).Count -eq 0) 'A fully migrated history reported pending migrations.'
    Assert-True ((@(Get-PendingMigrations '1,2|true' @(1, 2, 3, 10)) -join ',') -ceq '3,10') 'Pending migrations were not the remaining scripts.'
    foreach ($bad in @('|false', '|true', '', '1,2,3', '1,2,3|false', '1,2|false', '1,3|true', '2,3|true', '3|true', '2,1,3|true', '1,2,2|true',
        '1,2,3,4|true', '1,2,4|true', '1,2,3,|true', '1,2,3|true|true', '1,2,3|TRUE', '1, 2|true', '1.0|true')) {
        Assert-Throws { Get-PendingMigrations $bad @(1, 2, 3) } "migration history: $bad" 'migration history .* is failed, baselined, incomplete or unknown'
    }

    # Through Assert-Targets: a bad history stops before the financial-row query; a good one continues.
    $script:history = ''
    $script:objectCount = '40'
    $script:currencyReached = $false
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        if ($Arguments[-1] -like '*pg_control_system*') { return 'kaipay|123456789012|43' }
        if ($Arguments[-1] -like '*pg_class*') { return $script:objectCount }
        if ($Arguments[-1] -like '*flyway_schema_history*') {
            Assert-True ($Arguments[-1] -like "*bool_and(success AND type='SQL')*") 'The history query no longer requires successful SQL migrations.'
            return $script:history
        }
        if ($Arguments[-1] -like '*IS DISTINCT FROM*') { $script:currencyReached = $true; return '0' }
        throw 'stop after schema checks'
    }
    $latest = $versions[-1]
    foreach ($bad in @("$($versions -join ',')|false", "$($versions -join ','),$($latest + 1)|true", "$(($versions | Where-Object { $_ -ne 5 }) -join ',')|true")) {
        $script:history = $bad
        Assert-Throws { Assert-Targets $observedTarget } "observed history: $bad" 'is failed, baselined, incomplete or unknown'
        Assert-True (!$script:currencyReached) 'A refused history still reached the financial-row query.'
    }
    $script:history = "$($versions -join ',')|true"
    Assert-Throws { Assert-Targets $observedTarget } 'current history continues' 'stop after schema checks'
    Assert-True ($script:currencyReached -and !$pendingMigrations.Count) 'A current history was not accepted without pending migrations.'
    Assert-UpgradeAllowed
    $script:history = "$(($versions | Select-Object -SkipLast 1) -join ',')|true"
    Assert-Throws { Assert-Targets $observedTarget } 'older history continues' 'stop after schema checks'
    Assert-True (($pendingMigrations -join ',') -ceq "$latest") 'An older history did not report its pending migration.'
    Assert-Throws { Assert-UpgradeAllowed } 'upgrade without opt-in' "would upgrade the existing database with V$latest.*-UpgradeDatabase"
    $UpgradeDatabase = $true
    Assert-UpgradeAllowed
    $UpgradeDatabase = $false
    # An empty database retains nothing, so it clears pending state and needs no opt-in.
    $script:objectCount = '0'
    Assert-Throws { Assert-Targets $observedTarget } 'empty database continues' 'stop after schema checks'
    Assert-True (!$pendingMigrations.Count) 'An empty database reported a pending upgrade.'
    $checkoutMigrations = $migrationPath
    $migrationPath = Join-Path $tmp 'migration'
    $null = New-Item -ItemType Directory -Path $migrationPath
    [IO.File]::WriteAllText((Join-Path $migrationPath 'R__views.sql'), '')
    Assert-Throws { Assert-Targets $observedTarget } 'empty database with an unverifiable script' 'Unsupported migration script'
    Remove-Item -LiteralPath (Join-Path $migrationPath 'R__views.sql')
    Write-Host 'PASS migration history prefix, refusals and upgrade opt-in'

    # The JAR must package exactly this checkout's scripts, or Start rebuilds it.
    $backend = Join-Path $tmp 'backend'; $jar = 'app.jar'
    $null = New-Item -ItemType Directory -Path (Join-Path $backend 'src/main'), (Join-Path $backend '.mvn')
    foreach ($file in @('pom.xml', 'mvnw.cmd')) { [IO.File]::WriteAllText((Join-Path $backend $file), '') }
    foreach ($file in @('V1__a.sql', 'V2__b.sql')) { [IO.File]::WriteAllText((Join-Path $migrationPath $file), '') }
    function New-FixtureJar([string[]]$Migrations) {
        $path = Join-Path $backend $jar
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path }
        $archive = [IO.Compression.ZipFile]::Open($path, 'Create')
        try {
            foreach ($entry in @('org/springframework/boot/loader/launch/JarLauncher.class', 'BOOT-INF/classes/application-local.yaml', 'BOOT-INF/classes/db/migration/') +
                @($Migrations | ForEach-Object { "BOOT-INF/classes/db/migration/$_" })) { $null = $archive.CreateEntry($entry) }
        } finally { $archive.Dispose() }
        (Get-Item -LiteralPath $path).LastWriteTimeUtc = [DateTime]::UtcNow.AddMinutes(1)
    }
    New-FixtureJar @('V1__a.sql', 'V2__b.sql')
    Assert-True (Test-BackendArtifact) 'A JAR with the same migrations was not current.'
    New-FixtureJar @('V1__a.sql', 'V2__b.sql', 'V3__removed.sql')
    Assert-True (!(Test-BackendArtifact)) 'A JAR with a migration this checkout lacks was treated as current.'
    New-FixtureJar @('V1__a.sql')
    Assert-True (!(Test-BackendArtifact)) 'A JAR without one of the migrations was treated as current.'
    $migrationPath = $checkoutMigrations
    Write-Host 'PASS backend artifact is current only with the same migrations'

    Remove-Item -LiteralPath $protectedPath
    $apps = [ordered]@{}; $dependencies = [ordered]@{}
    $state = @{ apps = @{}; containers = @{}; engine = $null }
    $engine = $null
    # Status reports unverified even when policy is missing. In the real entrypoint
    # Docker discovery happens first; fake it here, never touching Docker.
    function Connect-Docker { $script:engine = 'fixture-engine' }
    function Read-Target { return $observedTarget }
    $webUrl = 'fixture'; $apiUrl = 'fixture'
    $statusOutput = (Show-Status 3>&1 | Out-String)
    Assert-True ($statusOutput -match 'Target identities unverified') 'Status did not report an unverified target.'
    Write-Host 'PASS Status reports unverified without policy'

    # Generation tests use fake broker responses and in-memory state only.
    $target = @{ generation = 'fixture'; engine = 'fixture' }
    $container = @{ id = 'fake-broker' }
    $state = @{}
    $script:saveCount = 0
    $script:fakeTopics = ''
    $script:fakeGroups = ''
    $script:fakeTopicId = 'synthetic-topic-id'
    function Save-State { $script:saveCount++ }
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        if ($Arguments -contains 'kafka-topics.sh') { throw 'Unexpected executable spelling' }
        if ($Arguments[2] -like '*kafka-consumer-groups.sh') { return $script:fakeGroups }
        if ($Arguments[2] -like '*kafka-topics.sh') {
            if ($Arguments -contains '--list') { return $script:fakeTopics }
            if ($Arguments -contains '--describe') { return "Topic: $($Arguments[-1]) TopicId: $script:fakeTopicId PartitionCount: 1" }
        }
        throw 'Unexpected Docker call in isolated test'
    }
    $fakeTopics = 'kaipay.myr.fixture'
    Assert-Throws { Assert-Generation $target $container } 'existing topic without reservation' 'already exists'
    Assert-True (!$state.ContainsKey('generation')) 'Collision created reservation.'
    $fakeTopics = ''; $fakeGroups = 'kaipay-myr-fixture'
    Assert-Throws { Assert-Generation $target $container } 'existing group without reservation' 'already exists'
    $fakeGroups = ''
    Assert-Generation $target $container
    Assert-True ($state.generation.phase -ceq 'pending' -and $saveCount -eq 1) 'Reservation was not durably marked pending.'
    Assert-Throws { Assert-Generation $target $container } 'pending reservation retry' 'pending or differs'
    Assert-True ($state.generation.phase -ceq 'pending') 'Pending state changed after refusal.'
    $state.generation.phase = 'established'
    $state.generation.topics = @{ 'kaipay.myr.fixture' = 'original-id' }
    $fakeTopics = 'kaipay.myr.fixture'
    Assert-Throws { Assert-Generation $target $container } 'changed topic identity' 'topic identity differs'
    Assert-True ($state.generation.phase -ceq 'established') 'Failure changed established state.'
    Write-Host 'PASS Kafka collision, pending and changed-topic refusal'

    # Stop does not load policy and only stops tracked, matching owned resources.
    $state = @{ apps = @{ frontend = @{ pid = 1 }; backend = @{ pid = 2 } }; containers = @{}; engine = $null }
    $script:killed = $false; $script:disposed = $false
    $owned = [pscustomobject]@{ Id = 1; HasExited = $false }
    $owned | Add-Member ScriptMethod Kill { $script:killed = $true }
    $owned | Add-Member ScriptMethod WaitForExit { param($timeout) return $true }
    $owned | Add-Member ScriptMethod Dispose { $script:disposed = $true }
    function Get-OwnedProcess([string]$Name) { if ($Name -ceq 'frontend') { return $owned }; return $null }
    Stop-Runtime @('frontend', 'backend') @('kafka', 'postgres')
    Assert-True ($killed -and $disposed -and $state.apps.Count -eq 0) 'Stop failed owned process or stale-record handling.'
    $engine = 'fixture-engine'; $state.engine = $engine
    $state.containers = @{ kafka = @{ id = ('a' * 64); started = 'same' }; postgres = @{ id = ('b' * 64); started = 'old' } }
    $script:dockerStops = [Collections.Generic.List[string]]::new()
    function Get-Container([string]$Name, [string]$Id) {
        return @{ id = $Id; name = "/kaipay-$Name"; state = 'running'; started = $(if ($Name -ceq 'kafka') { 'same' } else { 'different' }) }
    }
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        if ($Arguments[0] -cne 'stop') { throw 'Unexpected Docker action during Stop' }
        $script:dockerStops.Add($Arguments[-1])
    }
    Stop-Runtime @() @('kafka', 'postgres')
    Assert-True ($dockerStops.Count -eq 1 -and $dockerStops[0] -ceq ('a' * 64)) 'Stop did not restrict container shutdown to matching ownership.'
    Write-Host 'PASS Stop ownership without policy; changed/unowned resources untouched'

    # Instance seam: no instance file must reproduce the historical literal defaults
    # exactly; an isolated instance must be complete, distinct and non-default.
    foreach ($name in @('Read-Instance', 'Write-InstanceOverlay', 'Invoke-Compose', 'Assert-ComposeContainer')) { Import-Function $name }
    $instancePath = Join-Path $tmp 'instance.json'
    $instanceOverlay = Join-Path $tmp 'instance.compose.yml'
    $instance = Read-Instance
    Assert-True ((ConvertTo-Json $instance -Compress) -ceq '{"name":"kaipay","postgresPort":25432,"kafkaPort":29092,"backendPort":28080,"frontendPort":28081}') 'Default instance changed.'
    $topLevel = @($ast.FindAll({ param($n) $n -is [Management.Automation.Language.AssignmentStatementAst] -and
        $n.Parent -is [Management.Automation.Language.NamedBlockAst] -and $n.Parent.Parent -eq $ast -and
        $n.Left.Extent.Text -in @('$apiUrl', '$webUrl', '$dependencies', '$apps', '$isolatedInstance') }, $false))
    Assert-True ($topLevel.Count -eq 5) 'Expected the five derived top-level instance assignments.'
    foreach ($assignment in $topLevel) { Invoke-Expression $assignment.Extent.Text }
    Assert-True (!$isolatedInstance -and $apiUrl -ceq 'http://127.0.0.1:28080' -and $webUrl -ceq 'http://127.0.0.1:28081' -and
        $dependencies.postgres.Port -eq 25432 -and $dependencies.kafka.Port -eq 29092 -and $dependencies.postgres.ContainerPort -ceq '5432/tcp' -and
        $dependencies.kafka.ContainerPort -ceq '9094/tcp' -and $apps.backend -eq 28080 -and $apps.frontend -eq 28081 -and
        (@($dependencies.Keys) -join ',') -ceq 'postgres,kafka' -and (@($apps.Keys) -join ',') -ceq 'backend,frontend') 'Default derived values differ from the historical literals.'
    $valid = '{"name":"kpe2etest","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}'
    foreach ($invalid in @('not json', '[]', '{"name":"kaipay","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"KPE2E","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kp-e2e","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":25432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":45432,"kafkaPort":45432,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":45432,"kafkaPort":28048,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":"45432","kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":80,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":45432,"kafkaPort":49092,"backendPort":48080}',
        '{"name":"kpe2etest","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081,"extra":1}',
        '{"name":"kaipay\n","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"abc\n","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '[{"name":"kpe2etest","postgresPort":45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}]',
        '{"name":"kpe2etest","postgresPort":45432.0,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}',
        '{"name":"kpe2etest","postgresPort":-45432,"kafkaPort":49092,"backendPort":48080,"frontendPort":48081}')) {
        [IO.File]::WriteAllText($instancePath, $invalid)
        Assert-Throws { Read-Instance } "invalid instance: $invalid" 'Instance file'
    }
    [IO.File]::WriteAllText($instancePath, $valid)
    $isolated = Read-Instance
    Assert-True ((ConvertTo-Json $isolated -Compress) -ceq $valid) 'Valid isolated instance was not read exactly.'

    # Compose: the default path adds no overlay and keeps project kaipay; an isolated
    # instance adds exactly its generated overlay and uses its own project name.
    $composePath = Join-Path $tmp 'docker-compose.yml'; $composeOverride = Join-Path $tmp 'dependencies.compose.yml'
    $kafkaOverlay = Join-Path $root 'scripts/kaipay-demo-kafka.compose.yml'
    $postgresOverlay = Join-Path $root 'scripts/kaipay-demo-postgres-guard.compose.yml'
    $postgresGuard = Join-Path $root 'scripts/kaipay-demo-postgres-guard.sh'
    $composeTargetVolume = 'fixture-volume'; $composeKafkaClusterId = 'fixture-cluster'; $composePostgresSystemId = '123456789012'
    $script:composeCalls = [Collections.Generic.List[object]]::new()
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) { $script:composeCalls.Add($Arguments); return "postgres fixturehash" }
    Remove-Item -LiteralPath $instancePath
    $instance = Read-Instance; $isolatedInstance = $false
    $null = Invoke-Compose @('config', '--hash', 'postgres')
    $defaultCall = @($composeCalls[-1])
    Assert-True (($defaultCall -join ' ') -ceq "compose --project-name kaipay --project-directory $root --file $composePath --file $kafkaOverlay --file $postgresOverlay config --hash postgres") 'Default Compose invocation changed.'
    Assert-True (!(Test-Path -LiteralPath $instanceOverlay)) 'Default mode generated an instance overlay.'
    $defaultContainer = @{ id = 'fixture'; name = '/kaipay-postgres'; ports = @{ '5432/tcp' = @(@{ HostIp = '127.0.0.1'; HostPort = '25432' }) }
        labels = @{ 'com.docker.compose.project' = 'kaipay'; 'com.docker.compose.service' = 'postgres'; 'com.docker.compose.project.working_dir' = $root
            'com.docker.compose.project.config_files' = "$composePath,$kafkaOverlay,$postgresOverlay,$composeOverride"; 'com.docker.compose.config-hash' = 'fixturehash' } }
    Assert-ComposeContainer 'postgres' $defaultContainer
    [IO.File]::WriteAllText($instancePath, $valid)
    $instance = Read-Instance; $isolatedInstance = $true
    $dependencies = [ordered]@{ postgres = @{ Port = $instance.postgresPort; ContainerPort = '5432/tcp' }; kafka = @{ Port = $instance.kafkaPort; ContainerPort = '9094/tcp' } }
    Assert-Throws { Assert-ComposeContainer 'postgres' $defaultContainer } 'default container under isolated instance' 'conflicts with kpe2etest-postgres'
    $null = Invoke-Compose @('config', '--hash', 'postgres')
    Assert-True ((@($composeCalls[-1]) -join ' ') -ceq "compose --project-name kpe2etest --project-directory $root --file $composePath --file $kafkaOverlay --file $postgresOverlay --file $instanceOverlay config --hash postgres") 'Isolated Compose invocation is not exactly scoped.'
    $overlayText = [IO.File]::ReadAllText($instanceOverlay)
    foreach ($expected in @('container_name: kpe2etest-postgres', '"127.0.0.1:45432:5432"', 'container_name: kpe2etest-kafka', '"127.0.0.1:49092:9094"',
        'EXTERNAL://localhost:49092', 'container_name: kpe2etest-kafka-ui', 'ports: !reset []')) {
        Assert-True ($overlayText.Contains($expected)) "Instance overlay lacks $expected."
    }
    Assert-True ($overlayText -notmatch '25432|29092|28080|28081|28048') 'Instance overlay references a default port.'
    $isolatedContainer = @{ id = 'fixture'; name = '/kpe2etest-postgres'; ports = @{ '5432/tcp' = @(@{ HostIp = '127.0.0.1'; HostPort = '45432' }) }
        labels = @{ 'com.docker.compose.project' = 'kpe2etest'; 'com.docker.compose.service' = 'postgres'; 'com.docker.compose.project.working_dir' = $root
            'com.docker.compose.project.config_files' = "$composePath,$kafkaOverlay,$postgresOverlay,$instanceOverlay"; 'com.docker.compose.config-hash' = 'fixturehash' } }
    Assert-ComposeContainer 'postgres' $isolatedContainer
    $isolatedContainer.labels['com.docker.compose.project.config_files'] = "$composePath,$kafkaOverlay,$postgresOverlay"
    Assert-Throws { Assert-ComposeContainer 'postgres' $isolatedContainer } 'isolated container without its overlay' 'conflicts with kpe2etest-postgres'
    $viteConfig = [IO.File]::ReadAllText((Join-Path $root 'frontend/vite.config.ts'))
    Assert-True ($viteConfig -match "KAIPAY_DEV_API_PORT \?\? '28080'" -and $viteConfig -match 'target: `http://localhost:\$\{apiPort\}`') 'Frontend proxy default or override changed.'
    $launcherText = $source
    Assert-True ($launcherText -match "if \(\`$Name -eq 'frontend' -and \`$isolatedInstance\) \{ \`$environment\['KAIPAY_DEV_API_PORT'\]") 'Frontend proxy override is not limited to isolated instances.'
    Assert-True ($launcherText -match "if \(\`$Name -eq 'frontend'\) \{ \`$environment\['NO_COLOR'\] = '1'; \`$environment\['FORCE_COLOR'\] = \`$null \}") 'Frontend is not started without colour; readiness would miss the coloured URL.'
    # No runtime path may keep a default name or port literal; all derive from $instance.
    $readInstance = @($ast.FindAll({ param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -ceq 'Read-Instance' }, $true))[0].Extent
    $outside = $source.Remove($readInstance.StartOffset, $readInstance.EndOffset - $readInstance.StartOffset)
    $literals = @([regex]::Matches($outside, '25432|29092|28080|28081|28048|kaipay-(?!demo\b|myr-)|kaipay_') | ForEach-Object Value)
    Assert-True ($literals.Count -eq 0) "Default name or port literal outside Read-Instance: $($literals -join ',')"
    # Isolated mode: a data volume shared with any other container is refused.
    $isolatedInstance = $true
    [IO.File]::WriteAllText($protectedPath, '123456789012|42')
    $observedTarget.postgresVolume = 'isolated-pg'
    function Get-Container([string]$Name) { return @{ state = 'running'; id = "id-$Name" } }
    function Assert-ComposeContainer { }
    function Assert-MountedTarget { }
    $script:volumeUsers = @('id-postgres', 'id-live')
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        if ($Arguments[0] -ceq 'ps' -and $Arguments -contains 'volume=isolated-pg') { return $script:volumeUsers }
        if ($Arguments[0] -ceq 'ps' -and $Arguments -contains 'volume=fixture-volume') { return 'id-kafka' }
        throw 'Unexpected query before volume exclusivity check'
    }
    Assert-Throws { Assert-Targets $observedTarget } 'shared isolated data volume' 'also used by another container'
    $script:volumeUsers = @('id-live')
    Assert-Throws { Assert-Targets $observedTarget } 'volume used only by another container' 'also used by another container'
    # Invoke-Native returns one trimmed string; several IDs arrive newline-joined.
    $script:volumeUsers = "id-postgres`nid-live"
    Assert-Throws { Assert-Targets $observedTarget } 'newline-joined shared volume users' 'also used by another container'
    # Exclusive use passes the volume check and proceeds to the catalog query.
    $script:volumeUsers = 'id-postgres'
    $script:catalogReached = $false
    function Invoke-Docker([string[]]$Arguments, [int]$Timeout = 10) {
        if ($Arguments[0] -ceq 'ps' -and $Arguments -contains 'volume=isolated-pg') { return $script:volumeUsers }
        if ($Arguments[0] -ceq 'ps' -and $Arguments -contains 'volume=fixture-volume') { return 'id-kafka' }
        if ($Arguments[-1] -like "*current_database()='postgres'*") { $script:catalogReached = $true; throw 'stop after catalog' }
        throw 'Unexpected query'
    }
    Assert-Throws { Assert-Targets $observedTarget } 'exclusive volumes reach catalog' 'stop after catalog'
    Assert-True $script:catalogReached 'Exclusive isolated volumes did not reach the catalog query.'
    $isolatedInstance = $false
    Write-Host 'PASS instance seam defaults, validation, Compose scope, overlay, no default literals, volume exclusivity'

    # Static checks identify ordering and guard regressions; they do not simulate
    # a real broker or PostgreSQL and should be supplemented with integration evidence.
    $start = @($ast.FindAll({ param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -ceq 'Start-Runtime' }, $true))[0].Extent.Text
    $hostCheck = $start.IndexOf('Assert-HostPostgresTarget')
    $reservation = $start.IndexOf('Assert-Generation')
    $appStart = $start.IndexOf('Start-App')
    $build = $start.IndexOf('Invoke-Build')
    $consent = $start.IndexOf('Assert-UpgradeAllowed')
    Assert-True ($consent -ge 0 -and $consent -lt $build -and $start.LastIndexOf('Assert-UpgradeAllowed') -gt $build -and
        $start.LastIndexOf('Assert-UpgradeAllowed') -lt $appStart) 'Upgrade opt-in must be checked before the build and again before backend startup.'
    Assert-True ($hostCheck -ge 0 -and $build -gt $hostCheck -and $reservation -gt $hostCheck -and $appStart -gt $reservation) 'Host JDBC verification must precede build, reservation and backend startup.'
    $pgGuard = [IO.File]::ReadAllText((Join-Path $root 'scripts/kaipay-demo-postgres-guard.sh'))
    Assert-True ($pgGuard -match 'pg_controldata' -and $pgGuard -match 'PG_VERSION' -and $pgGuard -match 'exec su-exec postgres postgres -D' -and $pgGuard -notmatch '(?m)^\s*initdb\b') 'PostgreSQL guard lost existing-cluster-only safeguards.'
    $kafkaOverlay = [IO.File]::ReadAllText((Join-Path $root 'scripts/kaipay-demo-kafka.compose.yml'))
    Assert-True ($kafkaOverlay -match 'external:\s*true' -and $kafkaOverlay -match 'KAIPAY_DEMO_KAFKA_VOLUME:\?' -and $kafkaOverlay -match 'KAIPAY_DEMO_KAFKA_CLUSTER_ID:\?') 'Kafka overlay lost required volume or cluster identity.'
    Write-Host 'PASS host verification order and static PostgreSQL/Kafka safeguards'

    # Real Start-Runtime with fakes: when the upgrade opt-in is required, and what runs before a refusal.
    [IO.File]::WriteAllText($protectedPath, '999999999999|42')
    $instance = [ordered]@{ name = 'kaipay'; postgresPort = 25432; kafkaPort = 29092; backendPort = 28080; frontendPort = 28081 }
    $apps = [ordered]@{ backend = 28080; frontend = 28081 }
    $runtime = $tmp; $frontend = $tmp; $vite = 'fixture-vite'; $engine = 'fixture-engine'; $Rebuild = $false; $DatabasePassword = $null
    function Read-Target { return @{ postgresSystemId = '123456789012'; postgresDatabaseOid = '43'; generation = 'fixture' } }
    function Get-Jdk { return 'fixture-jdk' }
    function Get-Command([string]$Name) { return [pscustomobject]@{ Source = 'Invoke-FakeTool' } }
    function Invoke-FakeTool { $global:LASTEXITCODE = 0 }
    function Invoke-Native { return 'v22.0.0' }
    function Connect-Docker { }
    function Read-Host { $script:events.Add('prompt'); return (ConvertTo-SecureString -String 'fixture' -AsPlainText -Force) }
    function Get-OwnedProcess([string]$Name) {
        if ($Name -cin $script:runningApps) { return ([pscustomobject]@{ Id = 1 } | Add-Member ScriptMethod Dispose { } -PassThru) }
    }
    function Test-RecordedTarget { return $true }
    function Test-BackendConnection { return $true }
    function Assert-PortAvailable { }
    function Assert-HostPostgresTarget { }
    function Test-BackendArtifact { return $script:built }
    function Test-FrontendDependencies { return $true }
    function Invoke-Build { $script:events.Add('build'); $script:built = $true }
    function Assert-Generation { }
    function Complete-Generation { }
    function Wait-Ready { }
    function Show-Status { }
    function Start-App([string]$Name, [string]$Executable, [string]$Directory, [string[]]$Arguments) {
        $script:events.Add("launch $Name"); $script:launchArguments[$Name] = $Arguments; $state.apps[$Name] = @{ stdout = ''; stderr = '' }
    }
    function Assert-Targets {
        $script:pendingMigrations = @($script:observations.Dequeue())
        return @{ postgres = @{}; kafka = @{} }
    }
    function Invoke-StartCase([object[]]$Observations, [string[]]$Running, [bool]$Upgrade, [int]$RunningPort = 0) {
        $script:observations = [Collections.Generic.Queue[object]]::new()
        foreach ($item in $Observations) { $script:observations.Enqueue($item) }
        $script:events = [Collections.Generic.List[string]]::new()
        $script:runningApps = $Running; $script:built = $false; $script:pendingMigrations = @()
        $script:UpgradeDatabase = $Upgrade; $script:launchArguments = @{}
        $script:state = @{ apps = @{}; containers = @{}; engine = $null }
        foreach ($app in $Running) { $script:state.apps[$app] = @{ stdout = ''; stderr = ''; integrationPort = $RunningPort } }
        $failure = ''
        try { Start-Runtime 6>$null } catch { $failure = $_.Exception.Message }
        return "$($script:events -join ',')|$failure"
    }
    $none = @(); $behind = @(12)
    foreach ($case in @(
        @('retained database behind, no opt-in', @($behind), @(), $false, '\A\|This build would upgrade .*V12.*-UpgradeDatabase'),
        @('database falls behind during the build, no opt-in', @($none, $behind), @(), $false, '\Aprompt,build\|This build would upgrade .*V12'),
        @('current or empty database, no opt-in', @($none, $none, $none), @(), $false, '\Aprompt,build,launch backend,launch frontend\|\z'),
        @('retained database behind, opted in', @($behind, $behind, $none), @(), $true, '\Aprompt,build,launch backend,launch frontend\|\z'),
        @('migration still pending after launch', @($behind, $behind, $behind), @(), $true, '\Aprompt,build,launch backend\|Backend started without applying V12'),
        @('older backend already running, no opt-in', @($behind, $behind, $behind), @('backend'), $false, '\Aprompt,launch frontend\|\z'),
        @('older backend already running, opted in', @($behind), @('backend'), $true, '\A\|Stop the managed demo before upgrading'),
        @('current backend already running, opted in', @($none, $none, $none), @('backend'), $true, '\Aprompt,launch frontend\|\z'),
        @('only the frontend running, opted in', @($behind, $behind, $none), @('frontend'), $true, '\Aprompt,build,launch backend\|\z'))) {
        $result = Invoke-StartCase $case[1] $case[2] $case[3]
        Assert-True ($result -cmatch $case[4]) "Start case '$($case[0])' gave: $result"
    }
    Write-Host 'PASS Start requires the upgrade opt-in before prompt, build and launch, only when it launches the backend'

    # Merchant API keys and callbacks: off unless asked for, and then for one port of this computer only.
    $keyFile = Join-Path $tmp 'webhook-secrets/portal-master.key'
    $switches = { @($launchArguments.backend | Where-Object { $_ -match 'integrations|webhooks|checkout' }) -join ' ' }
    $result = Invoke-StartCase @($none, $none, $none) @() $false
    Assert-True ((& $switches) -ceq '--kaipay.integrations.enabled=false --kaipay.integrations.merchant-managed=false --kaipay.webhooks.mode=disabled --kaipay.checkout.page-origin= --kaipay.checkout.return-origins=') "Default Start switches: $(& $switches)"
    Assert-True (!(Test-Path -LiteralPath (Split-Path $keyFile))) 'Default Start created a signing key.'
    $script:IntegrationPort = 45999
    $result = Invoke-StartCase @($none, $none, $none) @() $false
    Assert-True ($result -cmatch '\Aprompt,build,launch backend,launch frontend\|\z') "Start with -IntegrationPort gave: $result"
    Assert-True ((& $switches) -ceq ('--kaipay.integrations.enabled=false --kaipay.integrations.merchant-managed=true --kaipay.webhooks.mode=local-demo ' +
        '--kaipay.webhooks.local-demo.origins=http://127.0.0.1:45999 --kaipay.webhooks.secret-directory=../logs/kaipay-demo/webhook-secrets ' +
        '--kaipay.checkout.page-origin=http://localhost:28081 --kaipay.checkout.return-origins=http://127.0.0.1:45999')) "Integration switches: $(& $switches)"
    # KaiPay accepts the key only if it has 32 bytes and nobody but the owner has access.
    $me = [Security.Principal.WindowsIdentity]::GetCurrent().Name
    foreach ($path in @((Split-Path $keyFile), $keyFile)) {
        $acl = Get-Acl -LiteralPath $path
        Assert-True ($acl.Owner -ceq $me -and $acl.AreAccessRulesProtected -and @($acl.Access).Count -eq 1 -and $acl.Access[0].IdentityReference.Value -ceq $me) "Signing key permissions are too broad: $path"
    }
    $key = [Convert]::ToHexString([IO.File]::ReadAllBytes($keyFile))
    Assert-True ($key.Length -eq 64 -and $key -cne ('0' * 64)) 'The signing key is not 32 random bytes.'
    $null = Invoke-StartCase @($none, $none, $none) @() $false
    Assert-True ([Convert]::ToHexString([IO.File]::ReadAllBytes($keyFile)) -ceq $key) 'A second Start replaced the signing key.'
    # A damaged key is reported, not replaced and not left for the backend to refuse.
    [IO.File]::WriteAllBytes($keyFile, [byte[]]::new(31))
    $result = Invoke-StartCase @($none, $none, $none) @() $false
    Assert-True ($result -cmatch '\Aprompt,build\|.*portal-master\.key is damaged' -and [IO.File]::ReadAllBytes($keyFile).Length -eq 31) "Start with a damaged key gave: $result"
    Assert-Throws { & $launcher -Action Status -IntegrationPort 80 } 'system port' 'minimum allowed range'
    # Fresh keys differ.
    [IO.File]::Delete($keyFile); Initialize-PortalKey
    Assert-True ([Convert]::ToHexString([IO.File]::ReadAllBytes($keyFile)) -cne $key) 'Two new signing keys are equal.'
    foreach ($port in @(25432, 29092, 28080, 28081)) {
        $script:IntegrationPort = $port
        $result = Invoke-StartCase @() @() $false
        Assert-True ($result -cmatch '\A\|-IntegrationPort \d+ is a port of this demo') "Start with the demo's own port $port gave: $result"
    }
    $script:IntegrationPort = 45999
    $result = Invoke-StartCase @(, $none) @('backend') $false
    Assert-True ($result -cmatch '\A\|Stop the managed demo before changing -IntegrationPort') "Start beside a backend without the option gave: $result"
    # A running backend with the same port, or a Start without the option, leaves it as it is.
    foreach ($port in @(45999, 0)) {
        $script:IntegrationPort = $port
        $result = Invoke-StartCase @($none, $none, $none) @('backend') $false 45999
        Assert-True ($result -cmatch '\Aprompt,launch frontend\|\z') "Start beside a backend with the option gave: $result"
    }
    $script:IntegrationPort = 0
    Write-Host 'PASS merchant API keys and callbacks are opt-in, limited to one local port, with a private signing key'

    # Status says which of the two the running backend has.
    Import-Function 'Show-Status'
    $saved = $apps; $apps = [ordered]@{ backend = 28080 }; $dependencies = [ordered]@{}; $script:runningApps = @('backend')
    $target = Read-Target; $target.kafkaClusterId = 'fixture-cluster'
    function Read-Target { return $target }
    function Assert-EstablishedGeneration { }
    function Test-AppReady { return $true }
    foreach ($case in @(@(@{ stdout = ''; stderr = '' }, 'off\.'), @(@{ stdout = ''; stderr = ''; integrationPort = 0 }, 'off\.'),
        @(@{ stdout = ''; stderr = ''; integrationPort = 45999 }, 'on\. Callbacks and payers go to http://127\.0\.0\.1:45999 only\.'))) {
        $script:observations = [Collections.Generic.Queue[object]]::new(); $script:observations.Enqueue($none)
        $state = @{ apps = @{ backend = $case[0] }; containers = @{}; engine = $null }
        $statusOutput = (Show-Status *>&1 | Out-String)
        Assert-True ($statusOutput -match "Merchant API keys, callbacks and payer links: $($case[1])") "Status gave: $statusOutput"
    }
    $apps = $saved
    Write-Host 'PASS Status reports merchant API keys and callbacks'

    # Pending migrations stay visible when a later Status check fails.
    Import-Function 'Show-Status'
    function Assert-EstablishedGeneration { throw 'fixture generation mismatch' }
    $apps = [ordered]@{}; $dependencies = [ordered]@{}
    $script:observations = [Collections.Generic.Queue[object]]::new(); $script:observations.Enqueue($behind)
    $target = @{ postgresSystemId = '123456789012'; postgresDatabaseOid = '43'; kafkaClusterId = 'fixture-cluster'; generation = 'fixture' }
    function Read-Target { return $target }
    $statusOutput = (Show-Status *>&1 | Out-String)
    Assert-True ($statusOutput -match 'Pending migrations: V12\.' -and $statusOutput -match 'unverified: fixture generation mismatch') 'Status hid pending migrations behind a later failure.'
    Write-Host 'PASS Status reports pending migrations before the Kafka generation check'
} finally {
    Remove-Item -LiteralPath $tmp -Recurse -Force
}
