param(
    [int]$SmtpPort = 1025,
    [int]$WebPort = 8025,
    [string]$Bind = '127.0.0.1',
    [switch]$AcceptAnyAuth,
    [string]$User = '',
    [string]$Pass = '',
    [Alias('OutDir', 'Dir')]
    [string]$EmlDir = '',
    [switch]$NoLoadExisting,
    [switch]$Rebuild
)

$env:JAVA_HOME = "D:\jdk-17"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

$ErrorActionPreference = 'Stop'
$projectDir = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($EmlDir)) {
    $EmlDir = Join-Path $projectDir 'received-emails'
} elseif ($EmlDir -ine 'none' -and -not [System.IO.Path]::IsPathRooted($EmlDir)) {
    $EmlDir = Join-Path (Get-Location).Path $EmlDir
}

if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $javaExe = (Get-Command java.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1).Source
    if (-not $javaExe) {
        throw 'Configure Java 17 or newer before starting FakeMailServer. Set JAVA_HOME or add Java to PATH.'
    }
} else {
    $javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) {
        throw "JAVA_HOME does not point to a Java installation. Cannot find $javaExe."
    }
}

try {
    $version = & $javaExe --version 2>$null
} catch {
    throw "Cannot verify Java 17 or newer at $javaExe. Check JAVA_HOME and PATH."
}
if ($LASTEXITCODE -ne 0 -or ($version -join "`n") -notmatch '(?m)^(?:openjdk|java) (\d+)' -or [int]$Matches[1] -lt 17) {
    throw "Java 17 or newer is required. Check JAVA_HOME and PATH. Selected executable is $javaExe."
}

$jarPath = Join-Path $projectDir 'target\fakemailer.jar'
$sourcePath = Join-Path $projectDir 'src\main\java\com\amps\fakemailer\FakeMailServer.java'
$needsBuild = $Rebuild -or (-not (Test-Path $jarPath)) -or (
    (Test-Path $sourcePath) -and ((Get-Item $sourcePath).LastWriteTimeUtc -gt (Get-Item $jarPath).LastWriteTimeUtc)
)
if ($needsBuild) {
    if (-not (Get-Command mvn.cmd -CommandType Application -ErrorAction SilentlyContinue)) {
        throw 'Building fakemailer.jar requires Maven. Add Maven to PATH and configure a JDK 17 or newer.'
    }
    Write-Host "Building fakemailer.jar..."
    Push-Location $projectDir
    try {
        & mvn.cmd package "-DskipTests"
        if ($LASTEXITCODE -ne 0) { throw "Maven build failed with exit code $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
}

$javaArgs = @(
    '-Dfile.encoding=UTF-8',
    '-jar', $jarPath,
    '--bind', $Bind,
    '--smtp-port', "$SmtpPort",
    '--http-port', "$WebPort",
    '--eml-dir', $EmlDir
)

if ($NoLoadExisting) {
    $javaArgs += '--no-load-existing'
}
if ($AcceptAnyAuth) {
    $javaArgs += '--accept-any-auth'
}
if ($User -ne '') {
    $javaArgs += @('--user', $User, '--pass', $Pass)
}

& $javaExe @javaArgs

