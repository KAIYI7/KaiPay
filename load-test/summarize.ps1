#Requires -Version 7.4
<#
.SYNOPSIS
Prints the median, lowest and highest value of every measure over all passed runs with one label, as Markdown.
.EXAMPLE
./load-test/summarize.ps1 -Label baseline
#>
[CmdletBinding()]
param([Parameter(Mandatory)] [string] $Label)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)

$all = @(Get-ChildItem (Join-Path $PSScriptRoot 'results/*/result.json') | ForEach-Object { Get-Content $_ -Raw | ConvertFrom-Json -AsHashtable } |
    Where-Object { $_.label -eq $Label })
$runs = @($all | Where-Object { $_.status -eq 'passed' })
if (-not $runs) { throw "No passed run with the label '$Label'" }
$setups = @($runs | ForEach-Object { ConvertTo-Json @($_.setup, $_.images) -Compress } | Select-Object -Unique)
if ($setups.Count -ne 1) { throw "The runs with the label '$Label' cannot be compared, because their setups differ:`n$($setups -join "`n")" }

function Format-Spread([object[]] $Values, [string] $Format = 'N0') {
    $sorted = @($Values | Where-Object { $null -ne $_ } | ForEach-Object { [double] $_ } | Sort-Object)
    if ($sorted.Count -eq 0) { return '-' }
    $middle = [Math]::Floor($sorted.Count / 2)
    $median = if ($sorted.Count % 2) { $sorted[$middle] } else { ($sorted[$middle - 1] + $sorted[$middle]) / 2 }
    $c = [Globalization.CultureInfo]::InvariantCulture
    "$($median.ToString($Format, $c)) ($($sorted[0].ToString($Format, $c))–$($sorted[-1].ToString($Format, $c)))"
}

# Every run counts: one that failed, was aborted or was interrupted is named here, never left out silently.
"$($all.Count) runs: $(@($all | Group-Object { $_.status } | ForEach-Object { "$($_.Count) $($_.Name)" }) -join ', ')"
$all | Where-Object { $_.status -ne 'passed' } | ForEach-Object {
    "- $($_.id): $($_.status) $($_.reason) $(if ($_.Contains('correctness')) { $_.correctness.failures | Select-Object -First 1 })"
}
''
$runs[0].setup.Keys | ForEach-Object { "- ${_}: $($runs[0].setup[$_])" }
''
$measures = [ordered]@{
    'Finished per second'      = { param($s) $s.database.finishedPerSecond }, 'N1'
    'Create p50 ms'            = { param($s) $s.create.med }, 'N0'
    'Create p95 ms'            = { param($s) $s.create['p(95)'] }, 'N0'
    'Create p99 ms'            = { param($s) $s.create['p(99)'] }, 'N0'
    'Capture p50 ms'           = { param($s) $s.capture.med }, 'N0'
    'Capture p95 ms'           = { param($s) $s.capture['p(95)'] }, 'N0'
    'Capture p99 ms'           = { param($s) $s.capture['p(99)'] }, 'N0'
    'Final state p50 ms'       = { param($s) $s.database.finalP50 }, 'N0'
    'Final state p95 ms'       = { param($s) $s.database.finalP95 }, 'N0'
    'Final state p99 ms'       = { param($s) $s.database.finalP99 }, 'N0'
    'RM8,888 final p50 ms'     = { param($s) $s.database.slowP50 }, 'N0'
    'Waiting at the end'       = { param($s) $s.database.waitingAtEnd }, 'N0'
    'Dropped arrivals'         = { param($s) if ($s.dropped) { $s.dropped.count } else { 0 } }, 'N0'
    'Repeated requests (in no response time above)' = { param($s) if ($s.retries) { $s.retries.count } else { 0 } }, 'N0'
    'Drain seconds'            = { param($s) $s.database.drainSeconds }, 'N1'
    'Processor use outside the test containers, with Docker itself and the runner, %' = { param($s) $s.otherWorkPercent }, 'N0'
}
$steps = @($runs[0].steps | Where-Object { $_.step -like 'rate*' } | ForEach-Object { $_.step })
function Get-Step([string] $Step) { $runs | ForEach-Object { $_.steps | Where-Object { $_.step -eq $Step } } }
"| Measure, median (lowest–highest) of $($runs.Count) | $(@($steps | ForEach-Object { "$($_ -replace 'rate')/s" }) -join ' | ') |"
"| --- |$(' --- |' * $steps.Count)"
# Without dropped arrivals a step can still be too much: the unfinished work grows, and the waiting time with it. So at
# most the arrivals of 1.5 seconds may still be waiting at the end.
$cells = foreach ($step in $steps) {
    $sustained = @(Get-Step $step | Where-Object { -not $_.dropped -and $_.database.finishedPerSecond -ge 0.95 * $_.rate -and $_.database.waitingAtEnd -le 1.5 * $_.rate }).Count
    if ($sustained -eq $runs.Count) { 'yes' } elseif ($sustained) { "in $sustained of $($runs.Count)" } else { 'no' }
}
"| Sustained: nothing dropped, 95% finished, at most 1.5 s of arrivals waiting | $($cells -join ' | ') |"
foreach ($name in $measures.Keys) {
    $read, $format = $measures[$name]
    $cells = foreach ($step in $steps) { Format-Spread @(Get-Step $step | ForEach-Object { & $read $_ }) $format }
    "| $name | $($cells -join ' | ') |"
}
''
"Sign-in ms, one at a time: $(Format-Spread @($runs | ForEach-Object { $_.signInMs }))"
"Computer busy before the run, %: $(Format-Spread @($runs | ForEach-Object { $_.busyPercentBefore })); highest allowed: $(@($runs | ForEach-Object { $_.maximumBusyPercent } | Sort-Object -Unique) -join ', ')"
"Lowest free Docker memory MB: $(Format-Spread @($runs | ForEach-Object { $_.lowestFreeDockerMemoryMB }))"
''
'| Highest sampled use after the warm-up | Memory, % of its limit | Processor, % of one core |'
'| --- | --- | --- |'
foreach ($service in @($runs[0].peaks.Keys | Sort-Object)) {
    $use = @($runs | Where-Object { $_.peaks.Contains($service) } | ForEach-Object { $_.peaks[$service] })
    "| $service | $(Format-Spread @($use | ForEach-Object { $_.memoryPercent })) | $(Format-Spread @($use | ForEach-Object { $_.corePercent })) |"
}
