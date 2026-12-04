[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ImageDir,
    [switch]$NativeCli
)

$ErrorActionPreference = 'Stop'
if ($env:BITFERRY_NATIVE_CLI -eq '1') {
    $NativeCli = $true
}
$image = (Resolve-Path $ImageDir).Path

$requiredFiles = @(
    'bitferry.exe',
    'bitferry-gui.exe',
    'lib\bitferry-gui.aot',
    'lib\jnidispatch.dll',
    'runtime\bin\jansi.dll',
    'bin\rclone.exe',
    'bin\restic.exe'
)
if (-not $NativeCli) {
    $requiredFiles += 'lib\bitferry-cli.aot'
}
foreach ($relativePath in $requiredFiles) {
    if (-not (Test-Path (Join-Path $image $relativePath) -PathType Leaf)) {
        throw "Missing packaged file: $relativePath"
    }
}

if ($NativeCli) {
    foreach ($forbiddenPath in @('lib\bitferry-cli.aot', 'app\bitferry.cfg', 'runtime\bin\bitferry.exe')) {
        if (Test-Path (Join-Path $image $forbiddenPath)) {
            throw "Unexpected JVM CLI artifact in native-cli image: $forbiddenPath"
        }
    }
}

foreach ($duplicatePath in @(
    'runtime\lib\bitferry-cli.aot',
    'runtime\lib\bitferry-gui.aot'
)) {
    if (Test-Path (Join-Path $image $duplicatePath)) {
        throw "Unexpected duplicate file in packaged runtime: $duplicatePath"
    }
}

$expectedOptions = @{
    'bitferry-gui.cfg' = @(
        'java-options=-XX:AOTCache=$APPDIR/../lib/bitferry-gui.aot',
        'java-options=-Djna.boot.library.path=$APPDIR/../lib',
        'java-options=-Dbitferry.rclone=$APPDIR/../bin/rclone.exe',
        'java-options=-Dbitferry.restic=$APPDIR/../bin/restic.exe'
    )
}
if (-not $NativeCli) {
    $expectedOptions['bitferry.cfg'] = @(
        'java-options=-XX:AOTCache=$APPDIR/../lib/bitferry-cli.aot',
        'java-options=-Djna.boot.library.path=$APPDIR/../lib',
        'java-options=-Dbitferry.rclone=$APPDIR/../bin/rclone.exe',
        'java-options=-Dbitferry.restic=$APPDIR/../bin/restic.exe'
    )
}

foreach ($configName in $expectedOptions.Keys) {
    $config = Get-Content -Raw (Join-Path $image "app\$configName")
    foreach ($option in $expectedOptions[$configName]) {
        if (-not $config.Contains($option)) {
            throw "Missing or invalid option in ${configName}: $option"
        }
    }
}

foreach ($engine in @('rclone', 'restic')) {
    & (Join-Path $image "bin\$engine.exe") version
    if ($LASTEXITCODE -ne 0) {
        throw "Packaged $engine exited with code $LASTEXITCODE"
    }
}

if ($NativeCli) {
    $nativeExe = Join-Path $image 'bitferry.exe'
    & $nativeExe -V
    if ($LASTEXITCODE -ne 0) {
        throw "native bitferry.exe -V exited with code $LASTEXITCODE"
    }
    & $nativeExe info | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "native bitferry.exe info exited with code $LASTEXITCODE"
    }
    $smokeRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("bitferry-smoke-" + [guid]::NewGuid())
    $smokeTmp = Join-Path $smokeRoot 'tmp'
    $smokeVol = Join-Path $smokeRoot 'vol'
    New-Item -ItemType Directory -Force -Path $smokeTmp, (Join-Path $smokeVol 'src'), (Join-Path $smokeVol 'dst') | Out-Null
    $prevTemp = $env:TEMP
    $prevTmp = $env:TMP
    $prevPath = $env:BITFERRY_PATH
    try {
        $env:TEMP = $smokeTmp
        $env:TMP = $smokeTmp
        $volOut = & $nativeExe create volume $smokeVol | Out-String
        if ($LASTEXITCODE -ne 0) {
            throw "native bitferry.exe create volume exited with code $LASTEXITCODE"
        }
        $volMatch = [regex]::Match($volOut, 'Volume ([0-9a-f]{8}) created')
        if (-not $volMatch.Success) {
            throw "Could not parse created volume tag from: $volOut"
        }
        $volTag = $volMatch.Groups[1].Value
        $env:BITFERRY_PATH = $smokeVol
        & $nativeExe create task copy (Join-Path $smokeVol 'src') (Join-Path $smokeVol 'dst') | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "native bitferry.exe create task exited with code $LASTEXITCODE"
        }
        $infoOut = & $nativeExe info | Out-String
        if ($LASTEXITCODE -ne 0) {
            throw "native bitferry.exe info exited with code $LASTEXITCODE"
        }
        $taskMatch = [regex]::Match($infoOut, "(?m)^\s+([0-9a-f]{8})\s+copy :${volTag}:")
        if (-not $taskMatch.Success) {
            throw "Could not parse created task tag from: $infoOut"
        }
        $taskTag = $taskMatch.Groups[1].Value
        & $nativeExe delete task --force $taskTag | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "native bitferry.exe delete task exited with code $LASTEXITCODE"
        }
        & $nativeExe delete volume --force $volTag | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "native bitferry.exe delete volume exited with code $LASTEXITCODE"
        }
        $extracted = Get-ChildItem -Path $smokeTmp -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '^(jna|jansi)' }
        if ($extracted) {
            throw "Native CLI extracted libraries into TEMP: $($extracted.Name -join ', ')"
        }
    } finally {
        $env:TEMP = $prevTemp
        $env:TMP = $prevTmp
        if ($null -eq $prevPath) {
            Remove-Item Env:BITFERRY_PATH -ErrorAction SilentlyContinue
        } else {
            $env:BITFERRY_PATH = $prevPath
        }
        Remove-Item -Recurse -Force $smokeRoot -ErrorAction SilentlyContinue
    }
} else {
    $env:JAVA_TOOL_OPTIONS = '-Xlog:aot'

    # Windows PowerShell 5 turns redirected native stderr into a NativeCommandError;
    # the JDK writes AOT logs to stderr even when the launch succeeds.
    $previousErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = 'SilentlyContinue'
    try {
        $output = & (Join-Path $image 'bitferry.exe') -V 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
    $text = $output | Out-String
    Write-Output $text
    if ($exitCode -ne 0) {
        throw "bitferry.exe exited with code $exitCode"
    }
    if ($text -match 'Failed to open AOT cache|Loading static archive failed|Unable to map shared spaces') {
        throw 'bitferry.exe could not load its AOT cache'
    }
    if ($text -notmatch 'Opened AOT cache') {
        throw 'bitferry.exe did not report successful AOT-cache loading'
    }
}

# A GUI-subsystem executable has no console stream to capture. Its config paths
# were asserted above; launch its self-terminating training mode and check exit.
$gui = Start-Process -FilePath (Join-Path $image 'bitferry-gui.exe') `
    -ArgumentList '--train' -Wait -PassThru
if ($gui.ExitCode -ne 0) {
    throw "bitferry-gui.exe --train exited with code $($gui.ExitCode)"
}
Write-Output 'bitferry-gui.exe --train exited successfully'

Write-Output "Windows app-image smoke test passed: $image"
