param(
    [string]$JavaBin = 'C:\Program Files\AnyLogic 8.9 Personal Learning Edition\jre\bin',
    [switch]$ServiceTimeOnly
)
$ErrorActionPreference = 'Stop'
$taskRoot = $PSScriptRoot
$javaExe = Join-Path $JavaBin 'java.exe'
$javacExe = Join-Path $JavaBin 'javac.exe'
if (!(Test-Path -LiteralPath $javaExe) -or !(Test-Path -LiteralPath $javacExe)) {
    throw 'Java 17 JDK is required. Specify its bin directory with -JavaBin.'
}
$classes = Join-Path $taskRoot 'results\classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$sources = @(
    (Join-Path $taskRoot 'src\CloudSimulation.java'),
    (Join-Path $taskRoot 'src\CloudSimulationTest.java'),
    (Join-Path $taskRoot 'src\CloudExperiments.java'),
    (Join-Path $taskRoot 'src\CloudResultsAudit.java'),
    (Join-Path $taskRoot 'src\CloudServiceTimeExperiment.java'),
    (Join-Path $taskRoot 'src\CloudServiceTimeAudit.java'),
    (Join-Path $taskRoot 'src\CloudPresentationAudit.java')
)
& $javacExe -encoding UTF-8 -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "Java compilation failed: exit $LASTEXITCODE" }
if (!$ServiceTimeOnly) {
    & $javaExe -Xmx1024m -cp $classes CloudSimulationTest 2>&1 |
        Tee-Object -FilePath (Join-Path $taskRoot 'results\unit_tests.txt')
    if ($LASTEXITCODE -ne 0) { throw "Deterministic tests failed: exit $LASTEXITCODE" }
    & $javaExe -Xmx1024m -cp $classes CloudExperiments $taskRoot 2>&1 |
        Tee-Object -FilePath (Join-Path $taskRoot 'results\experiment_console.txt')
    if ($LASTEXITCODE -ne 0) { throw "Experiments failed: exit $LASTEXITCODE" }
    & $javaExe -Xmx1024m -cp $classes CloudResultsAudit $taskRoot
    if ($LASTEXITCODE -ne 0) { throw "Independent CSV audit failed: exit $LASTEXITCODE" }
}
& $javaExe -Xmx1024m -cp $classes CloudServiceTimeExperiment $taskRoot 2>&1 |
    Tee-Object -FilePath (Join-Path $taskRoot 'results\service_time_console.txt')
if ($LASTEXITCODE -ne 0) { throw "Service-time experiments failed: exit $LASTEXITCODE" }
& $javaExe -Xmx1024m -cp $classes CloudServiceTimeAudit $taskRoot
if ($LASTEXITCODE -ne 0) { throw "Independent service-time audit failed: exit $LASTEXITCODE" }
& $javaExe -Xmx1024m -cp $classes CloudPresentationAudit $taskRoot 2>&1 |
    Tee-Object -FilePath (Join-Path $taskRoot 'results\presentation_audit_console.txt')
if ($LASTEXITCODE -ne 0) { throw "Presentation API audit failed: exit $LASTEXITCODE" }
$webDir = Join-Path $taskRoot 'docs\web'
if (Test-Path -LiteralPath $webDir -PathType Container) {
    if (!$ServiceTimeOnly) {
        Copy-Item -LiteralPath (Join-Path $taskRoot 'results\main_aggregate.csv') -Destination $webDir
        Copy-Item -LiteralPath (Join-Path $taskRoot 'results\paired_effects.csv') -Destination $webDir
    }
    Copy-Item -LiteralPath (Join-Path $taskRoot 'results\service_time_aggregate.csv') -Destination (Join-Path $webDir 'service_time.csv')
}
if ($ServiceTimeOnly) {
    Write-Host 'The 240 additional service-time runs and independent checks completed. Original results retained.'
} else {
    Write-Host 'All 750 experiment runs and invariant checks completed. See results\.'
}
