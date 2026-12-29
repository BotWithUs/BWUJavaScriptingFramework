<#
Runs the tests that need Windows, and fails unless each of them really ran.

The Linux `build` job skips these tests and still passes, so this script does not
trust a green Gradle build:
- It finds the classes itself: every test source that looks at the operating system
  ($looksAtTheOs). A test added later is picked up with no list to edit.
- It deletes old results and forces the test tasks to run, so an earlier run or an
  up-to-date task cannot stand in for this one.
- It then reads the JUnit XML. Every class must have run at least one test, and no
  test in it may fail or be skipped, except what $maySkip names with a reason.

What it cannot see:
- A Windows-only test that never mentions the operating system, unless $ownTask lists
  it. RunningClientCacheInstallTest is one: it also needs an installed game, so it
  skips on a hosted runner. A test gated by @EnabledIf on anything else is another.
- A test that is empty at run time: a @TestFactory that returns nothing, or a
  parameterized test with no arguments, still counts as one that ran.
- Sources outside <module>/src/test/java.

Works locally too: ./.github/scripts/run-windows-tests.ps1
#>
$ErrorActionPreference = 'Stop'

$looksAtTheOs = 'EnabledOnOs|DisabledOnOs|\bOS\.WINDOWS\b|"os\.name"'

# Classes to run with a task other than `test`, found by the scan or not: '<class>' = '<module>:<task>'.
$ownTask = @{
    'com.botwithus.bot.core.launcher.LauncherScopeLiveTest' = 'core:launcherLiveTest'
}

# '<class>' or '<class>#<method>' = why it may be skipped here.
$maySkip = @{
    'com.botwithus.bot.core.secrets.WindowsCredentialStoreLiveTest' =
        'opt-in (botwithus.smoke.live): writes to the user''s credential store'
    'com.botwithus.bot.core.voice.SapiVoiceLiveTest' =
        'opt-in (botwithus.smoke.live): needs a speech recogniser and a voice'
}

# One top-level type per file, so the class named after the file is all there is to check.
# Annotations may stand on the same line, before the modifiers.
$topLevelType = '^(?:@(?!interface\b)[\w.]+(?:\(.*\))?\s+)*(?:(?:public|final|abstract|sealed|non-sealed|strictfp)\s+)*(?:class|record|enum|interface|@interface)\s+\w+'

function New-Test($class, $module, $task, $types) {
    [pscustomobject]@{ Class = $class; Module = $module; Task = $task; TopLevelTypes = $types }
}

function Find-Tests($root) {
    foreach ($class in $ownTask.Keys) {
        $module, $task = $ownTask[$class] -split ':'
        New-Test $class $module $task 1
    }
    foreach ($module in Get-ChildItem $root -Directory) {
        $sources = Join-Path $module.FullName 'src/test/java'
        if (-not (Test-Path $sources)) { continue }
        Get-ChildItem $sources -Recurse -Filter *.java |
            Where-Object { Select-String -Path $_.FullName -Pattern $looksAtTheOs -CaseSensitive -Quiet } |
            ForEach-Object {
                $relative = $_.FullName.Substring((Resolve-Path $sources).Path.Length + 1)
                $class = ($relative -replace '\.java$', '') -replace '[\\/]', '.'
                if ($ownTask.ContainsKey($class)) { return }
                $types = @(Select-String -Path $_.FullName -Pattern $topLevelType -CaseSensitive).Count
                New-Test $class $module.Name 'test' $types
            }
    }
}

function Get-ResultsDir($root, $test) { Join-Path $root "$($test.Module)/build/test-results/$($test.Task)" }

function Invoke-Tests($root, $tests) {
    $gradleArgs = @('--continue')
    foreach ($group in $tests | Group-Object Module, Task) {
        $first = $group.Group[0]
        $results = Get-ResultsDir $root $first
        if (Test-Path $results) { Remove-Item $results -Recurse -Force }
        $gradleArgs += ":$($first.Module):$($first.Task)", '--rerun'
        foreach ($test in $group.Group) { $gradleArgs += '--tests', $test.Class }
    }
    Push-Location $root
    try { & ./gradlew.bat @gradleArgs | Out-Host } finally { Pop-Location }
    $LASTEXITCODE
}

# The test cases of one class and its nested classes, from this run's XML.
function Get-Cases($root, $test) {
    $results = Get-ResultsDir $root $test
    if (-not (Test-Path $results)) { return }
    foreach ($file in Get-ChildItem $results -Filter *.xml) {
        $xml = New-Object System.Xml.XmlDocument
        $xml.Load($file.FullName)
        foreach ($case in $xml.SelectNodes('/testsuite/testcase')) {
            $class = $case.GetAttribute('classname')
            if ($class -ne $test.Class -and -not $class.StartsWith($test.Class + '$')) { continue }
            $method = $case.GetAttribute('name') -replace '\(.*$', ''
            [pscustomobject]@{
                Id = $class + '#' + $method
                IsBroken = $null -ne $case.SelectSingleNode('failure|error')
                IsSkipped = $null -ne $case.SelectSingleNode('skipped')
            }
        }
    }
}

$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$problems = @()
$tests = @(Find-Tests $root)
if ($tests.Count -eq 0) { throw "found no test that looks at the operating system under $root" }

$gradleExit = Invoke-Tests $root $tests
if ($gradleExit -ne 0) { $problems += "Gradle failed with exit code $gradleExit" }

Write-Host "`nexecuted  skipped  class"
foreach ($test in $tests) {
    $cases = @(Get-Cases $root $test)
    $skipped = @($cases | Where-Object IsSkipped)
    $executed = $cases.Count - $skipped.Count
    Write-Host ('{0,8}  {1,7}  {2}' -f $executed, $skipped.Count, $test.Class)

    if ($test.TopLevelTypes -ne 1) {
        $problems += "$($test.Class): its file declares $($test.TopLevelTypes) top-level types; give each its own file"
    }
    foreach ($case in $cases | Where-Object IsBroken) { $problems += "$($case.Id): failed" }
    foreach ($name in $maySkip.Keys) {
        if (($name -split '#')[0] -eq $test.Class -and @($cases | Where-Object { $name -in $test.Class, $_.Id }).Count -eq 0) {
            $problems += "`$maySkip names $name, but no such test is in the results"
        }
    }
    if ($maySkip.ContainsKey($test.Class)) {
        Write-Host "                   may skip: $($maySkip[$test.Class])"
        continue
    }
    if ($executed -eq 0) { $problems += "$($test.Class): no test ran" }
    foreach ($case in $skipped) {
        if ($maySkip.ContainsKey($case.Id)) {
            Write-Host "                   may skip: $($case.Id): $($maySkip[$case.Id])"
        } else {
            $problems += "$($case.Id): skipped, and not listed in `$maySkip"
        }
    }
}
foreach ($name in $maySkip.Keys) {
    if ($tests.Class -notcontains ($name -split '#')[0]) { $problems += "`$maySkip names $name, which was not found" }
}

if ($problems.Count -gt 0) {
    Write-Host "`nFAILED:"
    $problems | ForEach-Object { Write-Host "  $_" }
    exit 1
}
Write-Host "`nEvery Windows test above ran, apart from the listed exceptions."
