<#
Runs the tests that need Windows, and fails unless each of them really ran.

The Linux `build` job skips these tests and still passes, so this script does not
trust a green Gradle build:
- It finds the classes itself: every test source that looks at the operating system
  ($looksAtTheOs). A test added later is picked up with no list to edit.
- It deletes old results and forces the test tasks to run, so an earlier run or an
  up-to-date task cannot stand in for this one.
- It then reads the JUnit XML. Every class must have run at least one test, and no
  test in it may be skipped, except what $maySkip names with a reason.

Not found by this script: a Windows-only test that never mentions the operating
system. :core:launcherLiveTest is the one such test today; it is a task of its own.

Works locally too: ./.github/scripts/run-windows-tests.ps1
#>
$ErrorActionPreference = 'Stop'

$looksAtTheOs = 'EnabledOnOs|DisabledOnOs|\bOS\.WINDOWS\b|"os\.name"'

# '<class>' or '<class>#<method>' = why it may be skipped here.
$maySkip = @{
    'com.botwithus.bot.core.secrets.WindowsCredentialStoreLiveTest' =
        'opt-in (botwithus.smoke.live): writes to the user''s credential store'
    'com.botwithus.bot.core.voice.SapiVoiceLiveTest' =
        'opt-in (botwithus.smoke.live): needs a speech recogniser and a voice'
    'com.botwithus.bot.core.window.GameWindowsTest#explorersWindow_isFound_belongsToIt_andHasAnArea' =
        'needs an Explorer window on the desktop, which a hosted runner may not have'
}

function Find-Tests($root) {
    foreach ($module in Get-ChildItem $root -Directory) {
        $sources = Join-Path $module.FullName 'src/test/java'
        if (-not (Test-Path $sources)) { continue }
        Get-ChildItem $sources -Recurse -Filter *.java |
            Where-Object { Select-String -Path $_.FullName -Pattern $looksAtTheOs -CaseSensitive -Quiet } |
            ForEach-Object {
                $relative = $_.FullName.Substring((Resolve-Path $sources).Path.Length + 1)
                [pscustomobject]@{
                    Module = $module.Name
                    Class = ($relative -replace '\.java$', '') -replace '[\\/]', '.'
                }
            }
    }
}

function Get-ResultsDir($root, $module) { Join-Path $root "$module/build/test-results/test" }

function Invoke-Tests($root, $tests) {
    $gradleArgs = @('--continue')
    foreach ($group in $tests | Group-Object Module) {
        $results = Get-ResultsDir $root $group.Name
        if (Test-Path $results) { Remove-Item $results -Recurse -Force }
        $gradleArgs += ":$($group.Name):test", '--rerun'
        foreach ($test in $group.Group) { $gradleArgs += '--tests', $test.Class }
    }
    Push-Location $root
    try { & ./gradlew.bat @gradleArgs | Out-Host } finally { Pop-Location }
    $LASTEXITCODE
}

# The test cases of one class and its nested classes, from this run's XML.
function Get-Cases($root, $test) {
    $results = Get-ResultsDir $root $test.Module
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
