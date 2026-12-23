#Requires -Version 7.4
<#
.SYNOPSIS
Runs KaiPay's load test on its own disposable stack, then checks that every accepted payment is correct.

.DESCRIPTION
Each run starts a fresh stack (Compose project "kaipay-load"), creates eight synthetic merchants, signs in once for each,
sends a fixed number of new payments a second for each step, waits until all work is finished, verifies the database and
removes the stack. Results go to load-test/results.

The runner never changes a container it did not create. It watches the others: if one changes, disappears or is added, or
Docker runs low on memory, it stops the load, removes its own stack, marks the run as aborted and starts no further run.

.EXAMPLE
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Rates 1 -WarmupSeconds 10
A short trial at the lowest rate.

.EXAMPLE
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Runs 5

.EXAMPLE
./load-test/run.ps1 -Jar backend/target/KaiPay-0.0.1-SNAPSHOT.jar -Label killed -Instances 2 -Rates 4 -StepSeconds 180 -Fail kill
Two instances share sessions and limits through Redis. The one with two of the three Kafka partitions is killed after a
third of the last step and starts again after two thirds. With "-Fail stop" it is asked to stop, as for a planned restart, and with "-Fail redis", Redis does not
answer during that time.
#>
[CmdletBinding(DefaultParameterSetName = 'Run')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Run')] [string] $Jar,
    # Only removes what an interrupted run left behind.
    [Parameter(Mandatory, ParameterSetName = 'Clean')] [switch] $Clean,
    [string] $Label = 'baseline',
    # Through "pwsh -File", 5,10 arrives as 510, so an implausible rate is refused.
    [ValidateRange(1, 100)] [int[]] $Rates = @(5, 10, 15, 25),
    [ValidateRange(5, 600)] [int] $StepSeconds = 45,
    [ValidateRange(5, 600)] [int] $WarmupSeconds = 60,
    [ValidateRange(1, 20)] [int] $Runs = 1,
    [ValidateSet(1, 2)] [int] $Instances = 1,
    # Events that one instance sends before each pause of half a second. 20 is KaiPay's default.
    [ValidateRange(1, 500)] [int] $BatchSize = 20,
    [ValidateSet('none', 'kill', 'stop', 'redis')] [string] $Fail = 'none',
    [int] $MinimumFreeMB = 250,
    [int] $MinimumFreeMBToStart = 0,
    [int] $MaximumBusyPercent = 35
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)

$project = 'kaipay-load'
$site = 'http://127.0.0.1:28180'
$composeFile = Join-Path $PSScriptRoot 'compose.yaml'
$resultsRoot = Join-Path $PSScriptRoot 'results'
$merchants = 1..8
$backends = @('backend-a', 'backend-b')[0..($Instances - 1)]
$profiles = @(if ($Instances -eq 2) { '--profile', 'two' })
if ($Fail -ne 'none' -and $Instances -ne 2) { throw 'A failure is tried only with two instances' }
# The most payments under way at once. The payments that wait for a failed instance would fill 80 places, and then no new
# ones would be sent, as if everything had stopped.
$limit = ($Fail -eq 'none') ? 80 : 160
# What the stack may use beyond this is watched during the run.
if (-not $MinimumFreeMBToStart) { $MinimumFreeMBToStart = if ($Instances -eq 2) { 2200 } else { 1700 } }
class Aborted : Exception { Aborted([string] $reason) : base($reason) {} }

function Invoke-Compose { docker compose -p $project -f $composeFile @profiles @args }

function Invoke-Sql([string] $Sql, [string[]] $Variables = @()) {
    $options = $Variables | ForEach-Object { '-v'; $_ }
    $Sql | docker compose -p $project -f $composeFile exec -T postgres psql -qAtX -v ON_ERROR_STOP=1 -U kaipay -d kaipay @options
}

function New-Secret { [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)).ToLowerInvariant() }

function Get-OtherContainers {
    $own = @(docker ps -aq --filter "label=com.docker.compose.project=$project")
    foreach ($id in @(docker ps -q)) {
        if ($own -notcontains $id) {
            docker inspect --format '{{.Name}} {{.State.Status}} {{with index .State "Health"}}{{.Status}}{{end}} since {{.State.StartedAt}}' $id
        }
    }
}

function Get-FreeMemoryMB([scriptblock] $ReadMemory) {
    $line = & $ReadMemory | Where-Object { $_ -match '^MemAvailable:\s+(\d+) kB' } | Select-Object -First 1
    if (-not $line) { throw [Aborted]::new('Docker did not report its free memory') }
    [int] ([regex]::Match($line, '\d+').Value / 1024)
}

# Called again and again in every phase. An added container also ends the run, because the results would describe its work.
function Assert-Unharmed([string[]] $Before) {
    try { $now = @(Get-OtherContainers) } catch { throw [Aborted]::new('another container disappeared') }
    $changes = @($Before | Where-Object { $now -notcontains $_ } | ForEach-Object { "was $_" }) +
        @($now | Where-Object { $Before -notcontains $_ } | ForEach-Object { "is $_" })
    if ($changes) { throw [Aborted]::new("another container changed: $($changes -join '; ')") }
    $free = Get-FreeMemoryMB { Invoke-Compose exec -T postgres cat /proc/meminfo }
    $script:lowestFreeMB = [Math]::Min($script:lowestFreeMB, $free)
    if ($free -lt $MinimumFreeMB) { throw [Aborted]::new("Docker had only $free MB of free memory") }
}

function Get-BusyPercent { (Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor -Filter "Name='_Total'").PercentProcessorTime }

# The browser's own sequence. The limit of ten sign-ins a minute stays in force, so a refusal is waited for, not avoided.
function Get-Session([int] $Number, [string] $Password) {
    $browser = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $getToken = { (Invoke-RestMethod "$site/v1/auth/csrf" -WebSession $browser).data.token }
    do {
        $clock = [Diagnostics.Stopwatch]::StartNew()
        $reply = Invoke-WebRequest "$site/v1/auth/login" -Method Post -WebSession $browser -SkipHttpErrorCheck `
            -Headers @{ 'X-CSRF-TOKEN' = (& $getToken); Origin = $site } -Body @{ username = "load-$Number"; password = $Password }
        $milliseconds = $clock.ElapsedMilliseconds
        if ($reply.StatusCode -eq 429) { Start-Sleep -Seconds ([int] $reply.Headers['Retry-After'][0]) }
    } while ($reply.StatusCode -eq 429)
    if ($reply.StatusCode -ne 204) { throw "Sign-in answered $($reply.StatusCode)" }
    $cookie = $browser.Cookies.GetCookies($site)['JSESSIONID']
    @{
        milliseconds = $milliseconds
        session = @{
            merchantId = "10ad0000-0000-4000-8000-00000000000$Number"; customerId = "10ad0000-0000-4000-9000-00000000000$Number"
            cookie = "JSESSIONID=$($cookie.Value)"; csrf = (& $getToken)
        }
    }
}

function Get-Unfinished {
    [int] (Invoke-Sql "SELECT (SELECT count(*) FROM payments WHERE status IN ('CREATED', 'PROCESSING')) + (SELECT count(*) FROM payment_events_outbox WHERE status = 'PENDING')")
}

# Keeps each container's highest memory and processor use, and returns the processor use of all of them together.
function Get-OwnUse([hashtable] $Peaks) {
    # By label, because "compose ps" leaves out the load generator, which is a one-off container.
    $own = @(docker ps -q --filter "label=com.docker.compose.project=$project")
    $total = 0
    foreach ($line in @(docker stats --no-stream --format '{{.Name}}|{{.MemPerc}}|{{.CPUPerc}}' @own)) {
        $name, $memory, $processor = $line.Split('|')
        $service = $name -replace "^$project-" -replace '(-run)?-[0-9a-f]+$'
        if (-not $Peaks.ContainsKey($service)) { $Peaks[$service] = @{ memoryPercent = 0.0; corePercent = 0.0 } }
        $Peaks[$service].memoryPercent = [Math]::Max($Peaks[$service].memoryPercent, [double] $memory.TrimEnd('%'))
        $Peaks[$service].corePercent = [Math]::Max($Peaks[$service].corePercent, [double] $processor.TrimEnd('%'))
        $total += [double] $processor.TrimEnd('%')
    }
    $total / [Environment]::ProcessorCount
}

# Which instance consumes which partitions of the payment topic, as Kafka sees it. Both instances have the same address and
# client name there, so the ID of a member is looked up in their logs. The instance that leads the group also logs the other's ID,
# but only its own as "memberId".
function Get-Assignment {
    $deadline = [DateTime]::UtcNow.AddSeconds(60)
    while ($true) {
        $members = Invoke-Compose run --rm --no-deps -e KAFKA_HEAP_OPTS=-Xmx64m --entrypoint /opt/kafka/bin/kafka-consumer-groups.sh kafka `
            --bootstrap-server kafka:9092 --describe --group kaipay-payment-processor-group --members --verbose 2>$null
        $assignment = [ordered]@{}
        foreach ($backend in $backends) {
            $log = (docker logs "$project-$backend-1" 2>&1) -join "`n"
            $assignment[$backend] = @(foreach ($member in $members) {
                if ($member -match '^kaipay-payment-processor-group\s+(\S+).*\(([\d,]+)\)\s*$' -and $log.Contains("memberId='$($Matches[1])'")) {
                    $Matches[2].Split(',') | ForEach-Object { [int] $_ }
                }
            })
        }
        $all = @($assignment.Values | ForEach-Object { $_ } | Sort-Object) -join ','
        if ($all -eq '0,1,2' -and -not ($backends | Where-Object { -not $assignment[$_].Count })) { return $assignment }
        # A second instance that has just started may still be joining.
        if ([DateTime]::UtcNow -gt $deadline) { throw "The partitions are not shared by all instances: $($members -join '; ')" }
        Start-Sleep -Seconds 2
    }
}

# Breaks one part of the stack after a third of a step and repairs it after two thirds. Runs beside the checks of the step,
# because these take several seconds each and would delay it.
function Start-Failure([int] $Seconds, [Collections.IDictionary] $Assignment) {
    # Three partitions for two instances: the one with two of them is the worse loss, so it is the one that fails.
    $busier = $backends | Sort-Object { $Assignment[$_].Count } -Descending | Select-Object -First 1
    $service, $break, $repair = switch ($Fail) {
        'kill' { $busier, @('kill'), 'start' }
        'stop' { $busier, @('stop', '--timeout', '60'), 'start' } # KaiPay may take 30 seconds to finish its requests.
        'redis' { 'redis', @('pause'), 'unpause' }
    }
    Start-ThreadJob -ArgumentList $project, $service, $break, $repair, ($Seconds / 3) {
        param($project, $service, $break, $repair, $wait)
        $ErrorActionPreference = 'Stop'
        $PSNativeCommandUseErrorActionPreference = $true
        $container = "$project-$service-1"
        Start-Sleep -Seconds $wait
        $failed = [DateTimeOffset]::UtcNow
        docker @break $container | Out-Null
        $took = [DateTimeOffset]::UtcNow - $failed
        $exitCode = docker inspect --format '{{.State.ExitCode}}' $container # 137: killed, 143: it ended when it was asked to
        Start-Sleep -Seconds ([Math]::Max(0, $wait - $took.TotalSeconds))
        $repaired = [DateTimeOffset]::UtcNow
        docker $repair $container | Out-Null
        @{ service = $service; failedMs = $failed.ToUnixTimeMilliseconds(); tookMs = [int] $took.TotalMilliseconds
            exitCode = [int] $exitCode; repairedMs = $repaired.ToUnixTimeMilliseconds() }
    }
}

function Invoke-Step([string] $Step, [int] $Rate, [int] $Seconds, [string] $Output, [string[]] $Others, [hashtable] $Peaks, [bool] $Break = $false) {
    $assignment = Get-Assignment
    Write-Host "  $Step$(if ($Break) { " with -Fail $Fail" })"
    $container = Invoke-Compose run -d --no-deps -e "STEP=$Step" -e "RATE=$Rate" -e "SECONDS=$Seconds" -e "LIMIT=$limit" k6 `
        run --quiet --no-color --log-format raw --console-output "/out/$Step.log" /load/scenario.js | Select-Object -Last 1
    $failure = if ($Break) { Start-Failure $Seconds $assignment }
    try {
        $deadline = [DateTime]::UtcNow.AddSeconds($Seconds + 240)
        $otherWork = @(while ((docker inspect --format '{{.State.Running}}' $container) -eq 'true') {
            Assert-Unharmed $Others
            if ([DateTime]::UtcNow -gt $deadline) { throw "Step $Step did not end" }
            [Math]::Max(0, (Get-BusyPercent) - (Get-OwnUse $Peaks))
        })
        $code = docker inspect --format '{{.State.ExitCode}}' $container
        if ($code -ne '0') { throw "The load generator failed in step ${Step}: $((docker logs --tail 5 $container 2>&1) -join ' ')" }
        docker rm $container | Out-Null
        $broken = if ($failure) { Receive-Job $failure -Wait }
    } finally { if ($failure) { Remove-Job $failure -Force } }

    $deadline = [DateTime]::UtcNow.AddSeconds(180)
    while ((Get-Unfinished) -gt 0) {
        Assert-Unharmed $Others
        if ([DateTime]::UtcNow -gt $deadline) { throw "The work of step $Step was not finished after three minutes" }
        Start-Sleep -Milliseconds 500
    }

    $lines = Get-Content (Join-Path $Output "$Step.log")
    $summary = Get-Content (Join-Path $Output "$Step.json") -Raw | ConvertFrom-Json -AsHashtable
    $summary.otherWorkPercent = [int] ($otherWork | Measure-Object -Average).Average
    $summary.problems = @($lines | Where-Object { $_ -match '^problem,' })
    if ($summary.unexpected -and -not $summary.problems) { $summary.problems = @("$Step counted a problem that is not in its log") }
    $summary.assignment = $assignment
    if ($Break) {
        $summary.failure = $broken + @{ kind = $Fail }
        $wanted = @{ kill = 137; stop = 143; redis = 0 }[$Fail]
        if ($broken.exitCode -ne $wanted) { $summary.problems += "$Step ended $($broken.service) with $($broken.exitCode) instead of $wanted" }
        if ($Fail -eq 'redis' -and -not $summary.retries) { $summary.problems += "$Step lost no request, so the failure was not felt" }
    } elseif ($summary.retries) { $summary.problems += "$Step had $($summary.retries.count) requests without an answer" }
    $summary.startedMs = [long] ($lines | Where-Object { $_ -match '^started,(\d+)' } | Select-Object -First 1).Split(',')[1]
    $summary.database = Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'measure.sql') -Raw) `
        @("step=$Step", "started_ms=$($summary.startedMs)", "seconds=$Seconds") | ConvertFrom-Json -AsHashtable
    $summary
}

function Test-Correctness([string] $Output, [string] $Commit, [string[]] $Others) {
    $accepted = Get-ChildItem $Output -Filter '*.log' | Get-Content | Where-Object { $_ -match '^accepted,' } | ForEach-Object { $_.Substring(9) }
    [IO.File]::WriteAllLines((Join-Path $Output 'accepted.csv'), [string[]] @($accepted))
    Invoke-Compose cp (Join-Path $Output 'accepted.csv') postgres:/tmp/accepted.csv 2>&1 | Out-Null
    Invoke-Compose cp (Join-Path $PSScriptRoot 'verify.sql') postgres:/tmp/verify.sql 2>&1 | Out-Null
    Invoke-Sql '\i /tmp/verify.sql' | Out-Null
    $failures = @(Invoke-Sql "SELECT name || ': ' || failures FROM load_test.checks WHERE failures <> 0")
    # A verifier that cannot fail proves nothing, so each rule is tried on deliberately broken data, which is undone.
    $failures += @(Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'verify-self-test.sql') -Raw) | ForEach-Object { "verifier $_" })

    # Kafka's own count. The consumer skips capture and refund events, so nothing else shows that those arrived.
    $published = [long] (Invoke-Sql "SELECT count(*) FROM payment_events_outbox WHERE status = 'PUBLISHED'")
    $offsets = Invoke-Compose run --rm --no-deps -e KAFKA_HEAP_OPTS=-Xmx64m --entrypoint /opt/kafka/bin/kafka-get-offsets.sh kafka `
        --bootstrap-server kafka:9092 --topic kaipay.payment.requests 2>$null
    $messages = [long] ($offsets | Where-Object { $_ -match ':(\d+)$' } | ForEach-Object { [long] $_.Split(':')[-1] } | Measure-Object -Sum).Sum
    if ($messages -lt $published) { $failures += "Kafka holds $messages messages for $published published events" }

    $from, $until = (Invoke-Sql "SELECT to_char(now() AT TIME ZONE 'UTC' - interval '1 hour', 'YYYY-MM-DD""T""HH24:MI:SS""Z""') || '|' || to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD""T""HH24:MI:SS""Z""')").Split('|')
    $audited = 0
    foreach ($number in $merchants) {
        Assert-Unharmed $Others
        try {
            $report = Invoke-Compose run --rm --no-deps -e "AUDIT_BUILD_REVISION=$Commit" audit "10ad0000-0000-4000-8000-00000000000$number" $from $until 2>$null |
                ConvertFrom-Json -AsHashtable
        } catch { $report = $null }
        if (-not $report) { $failures += "accounting audit gave no report for merchant $number" }
        elseif ($report.hasInconsistencies -or $report.hasUnassessedRecords) { $failures += "accounting audit found a problem for merchant $number" }
        elseif ($report.classificationCounts.CONSISTENT -eq 0) { $failures += "accounting audit found nothing to check for merchant $number" }
        else { $audited++ }
    }
    @{ failures = @($failures); acceptedRecords = @($accepted).Count; events = $published; kafkaMessages = $messages; auditedMerchants = $audited }
}

# The series behind the charts, so that a run can be read without its containers. Returns the series that are missing,
# because KaiPay exports an explicit list of names and a renamed library metric would otherwise vanish unnoticed.
function Export-Timeline([string] $Output, [long] $From, [long] $Until) {
    $series = [ordered]@{
        finished_per_second = 'sum(rate(kaipay_authorization_duration_seconds_count[10s]))'
        outbox_pending      = 'max(kaipay_outbox_pending)'
        outbox_oldest_age   = 'max(kaipay_outbox_oldest_age_seconds)'
        consumer_lag        = 'sum(kafka_consumer_fetch_manager_records_lag{topic=~"kaipay[.].+"})' # Kafka also reports each under kaipay_...
        dead_letters        = 'max(kaipay_dead_letters)'
        db_connections      = 'max(hikaricp_connections_active)'
        db_waiting          = 'max(hikaricp_connections_pending)'
        process_cpu         = 'max(process_cpu_usage)'
        instances_up        = 'sum(up)'
        redis_failures      = ($Instances -eq 2) ? 'sum(kaipay_shared_state_failures_total)' : 'vector(0)'
    }
    $table = [Collections.Generic.SortedDictionary[long, hashtable]]::new()
    foreach ($name in $series.Keys) {
        $query = "query=$([Uri]::EscapeDataString($series[$name]))&start=$From&end=$Until&step=2"
        $reply = Invoke-Compose exec -T prometheus wget -qO- "http://127.0.0.1:9090/api/v1/query_range?$query" | ConvertFrom-Json -AsHashtable
        if (-not $reply.data.result) { "metric is missing: $name" }
        foreach ($point in @($reply.data.result | Select-Object -First 1 | ForEach-Object { $_.values } )) {
            if ($null -eq $point) { continue }
            $time = [long] $point[0]
            if (-not $table.ContainsKey($time)) { $table[$time] = @{} }
            $table[$time][$name] = $point[1]
        }
    }
    $payments = @{}
    foreach ($row in Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'timeline.sql') -Raw) @("from_s=$From", "until_s=$Until")) {
        $time, $values = $row.Split(',', 2)
        $payments[[long] $time] = $values
    }
    $rows = foreach ($time in $table.Keys) { (@($time) + @($series.Keys | ForEach-Object { $table[$time][$_] }) + $payments[$time]) -join ',' }
    $names = @('time') + @($series.Keys) + @('payments_created_per_second', 'payments_finished_per_second', 'payments_waiting')
    [IO.File]::WriteAllLines((Join-Path $Output 'timeline.csv'), [string[]] (@($names -join ',') + @($rows)))
}

function Remove-Stack { Invoke-Compose --profile two --profile load --profile audit down --volumes --remove-orphans --timeout 5 2>&1 | Out-Null }

function Save-Result([Collections.IDictionary] $Result, [string] $Output) { ConvertTo-Json $Result -Depth 8 | Set-Content (Join-Path $Output 'result.json') }

function Start-Run([int] $Number) {
    if (docker ps -aq --filter "label=com.docker.compose.project=$project") { throw "A $project stack already exists. Remove it with -Clean." }
    if (Get-NetTCPConnection -LocalPort 28180 -State Listen -ErrorAction SilentlyContinue) { throw 'Port 28180 is in use' }
    $jarFile = Get-Item $Jar
    if ($jarFile.LastWriteTimeUtc -lt [DateTimeOffset]::FromUnixTimeSeconds((git -C $PSScriptRoot log -1 --format=%ct -- ../backend)).UtcDateTime) {
        throw 'The jar is older than the last change of the backend. Build it again.'
    }
    $others = @(Get-OtherContainers)
    $free = Get-FreeMemoryMB { docker run --rm --network none --memory 16m --entrypoint cat postgres:16-alpine /proc/meminfo }
    if ($free -lt $MinimumFreeMBToStart) { throw "Docker has $free MB of free memory; the stack needs $MinimumFreeMBToStart MB" }
    $busy = [int] (1..5 | ForEach-Object { Start-Sleep -Seconds 1; Get-BusyPercent } | Measure-Object -Average).Average
    if ($busy -gt $MaximumBusyPercent) { throw "The computer is already $busy% busy. Results would describe that other work." }

    $id = "$(Get-Date -Format 'yyyyMMdd-HHmmss')-$Label"
    $output = (New-Item -ItemType Directory (Join-Path $resultsRoot $id)).FullName
    $script:lowestFreeMB = $free
    $peaks = @{}
    Write-Host "Run $Number of ${Runs}: $id"

    $env:KAIPAY_JAR = $jarFile.FullName
    $env:LOAD_OUTPUT = $output
    $env:LOAD_DB_PASSWORD = New-Secret
    $env:LOAD_REDIS_PASSWORD = New-Secret
    $env:LOAD_INSTANCES = $Instances
    $env:LOAD_BATCH_SIZE = $BatchSize
    $env:LOAD_SHARED_STATE = ($Instances -eq 2) ? 'redis' : 'none'
    $password = New-Secret
    $commit = git -C $PSScriptRoot rev-parse --short HEAD
    $changed = [bool] (git -C $PSScriptRoot status --porcelain -- . ../backend)
    $system = Get-CimInstance Win32_ComputerSystem
    $result = [ordered]@{
        id = $id; label = $Label; status = 'interrupted'; reason = $null
        # Runs are compared only if all of this is equal.
        setup = [ordered]@{
            jarSha256 = (Get-FileHash $jarFile -Algorithm SHA256).Hash.ToLowerInvariant()
            checkout = "$commit$(if ($changed) { ' with uncommitted changes' })"
            instances = $Instances; batchSize = $BatchSize; sharedState = ($Instances -eq 2) ? 'redis' : 'none'; failure = $Fail; paymentsUnderWayAtMost = $limit
            rates = $Rates -join ', '; stepSeconds = $StepSeconds; warmupSeconds = $WarmupSeconds
            processor = "$((Get-CimInstance Win32_Processor).Name.Trim()), $($system.NumberOfLogicalProcessors) logical processors"
            memoryGB = [Math]::Round($system.TotalPhysicalMemory / 1GB, 1); dockerMemoryMB = [int] ((docker info --format '{{.MemTotal}}') / 1MB)
        }
        freeDockerMemoryMB = $free; busyPercentBefore = $busy; maximumBusyPercent = $MaximumBusyPercent; otherContainers = $others.Count
    }
    Save-Result $result $output # Stays as it is if the run is interrupted, so that no run disappears.
    try {
        Invoke-Compose up -d --wait --quiet-pull 2>&1 | Out-Null
        Assert-Unharmed $others
        $result.images = @(Invoke-Compose ps -q | ForEach-Object { docker inspect --format '{{.Config.Image}} {{.Image}}' $_ } | Sort-Object)
        Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'seed.sql') -Raw) @("password=$password") | Out-Null
        $signIns = $merchants | ForEach-Object { Get-Session $_ $password }
        $result.signInMs = @($signIns.milliseconds)
        ConvertTo-Json @($signIns.session) | Set-Content (Join-Path $output 'sessions.json') -NoNewline

        $begin = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
        $result.steps = @(
            Invoke-Step 'warmup' $Rates[0] $WarmupSeconds $output $others @{} # A starting backend uses all it may have.
            foreach ($rate in $Rates) { Invoke-Step "rate$rate" $rate $StepSeconds $output $others $peaks ($Fail -ne 'none' -and $rate -eq $Rates[-1]) }
        )
        $missing = @(Export-Timeline $output $begin ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()))

        $result.correctness = Test-Correctness $output $commit $others
        $result.correctness.failures += $missing
        foreach ($step in $result.steps) { $result.correctness.failures += $step.problems }
        foreach ($container in @(Invoke-Compose ps -aq)) {
            $state = docker inspect --format '{{.Name}}|{{.State.Status}}|{{.State.OOMKilled}}|{{.RestartCount}}' $container
            if (-not $state.EndsWith('|running|false|0')) { $result.correctness.failures += "own container changed: $state" }
        }
        Assert-Unharmed $others
        $result.status = if ($result.correctness.failures.Count) { 'failed' } else { 'passed' }
    } catch [Aborted] {
        $result.status = 'aborted'; $result.reason = $_.Exception.Message
    } catch {
        $result.status = 'failed'; $result.reason = "$($_.Exception.Message) ($(($_.ScriptStackTrace -split '\r?\n')[0]))"
    } finally {
        Remove-Item (Join-Path $output 'sessions.json') -ErrorAction SilentlyContinue
        foreach ($service in $backends + 'postgres') {
            try { Invoke-Compose logs --no-color $service *> (Join-Path $output "$service.txt") } catch { Write-Warning "The log of $service could not be saved" }
        }
        try { Remove-Stack } catch { Write-Warning "The stack could not be removed. Remove it with -Clean." }
        $env:LOAD_DB_PASSWORD = $env:LOAD_REDIS_PASSWORD = $null
    }
    $result.lowestFreeDockerMemoryMB = $script:lowestFreeMB
    $result.peaks = $peaks
    Save-Result $result $output
    Write-Host "  $($result.status)$(if ($result.reason) { ": $($result.reason)" })"
    if ($result.Contains('correctness')) { $result.correctness.failures | Select-Object -First 10 | ForEach-Object { Write-Host "    $_" } }
    $result.status
}

if ($Clean) {
    # Compose wants every variable of the file, even to remove the stack.
    $env:KAIPAY_JAR = $env:LOAD_OUTPUT = $PSScriptRoot
    $env:LOAD_DB_PASSWORD = $env:LOAD_REDIS_PASSWORD = 'unused'
    Remove-Item (Join-Path $resultsRoot '*/sessions.json')
    Remove-Stack
    return
}
$statuses = foreach ($number in 1..$Runs) {
    $status = Start-Run $number
    $status
    if ($status -eq 'aborted') { break }
}
if (@($statuses | Where-Object { $_ -ne 'passed' }).Count) { exit 1 }
