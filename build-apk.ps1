$ErrorActionPreference = 'Stop'

$projectRoot = (Resolve-Path -LiteralPath $PSScriptRoot).Path.TrimEnd('\')
$rootPrefix = $projectRoot + '\'
$classesDir = [System.IO.Path]::GetFullPath((Join-Path $projectRoot 'app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes'))
if (-not $classesDir.StartsWith($rootPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw 'Refusing to clear a compiler output directory outside the project.'
}
if (Test-Path -LiteralPath $classesDir) {
    Remove-Item -LiteralPath $classesDir -Recurse -Force
}

$gradle = Join-Path $projectRoot 'gradlew.bat'
$compileLog = Join-Path $projectRoot 'app\build\mobile-javac.log'
$nativeCommand = '"' + $gradle + '" --no-daemon --no-configuration-cache --max-workers=1 --no-watch-fs :app:compileDebugJavaWithJavac > "' + $compileLog + '" 2>&1'
& $env:ComSpec /d /c $nativeCommand
$compileExitCode = $LASTEXITCODE
$compileText = Get-Content -Raw -LiteralPath $compileLog
Write-Host $compileText

if ($compileExitCode -ne 0) {
    $expectedWindowsZipFsFailure = $compileText -match 'AccessDeniedException:' -and $compileText -match 'compile_r_class_jar' -and $compileText -match 'generateDebugRFile' -and $compileText -match 'R\.jar' -and $compileText -notmatch '(?im)(?:^|:\s*)error:\s+|^\s*\d+\s+errors?\s*$|\u9519\u8bef\s*[:\uFF1A]|^\s*\d+\s*\u4E2A\u9519\u8BEF'
    $sourceDir = Join-Path $projectRoot 'app\src\main\java\com\wlist\mobile'
    $requiredClasses = Get-ChildItem -LiteralPath $sourceDir -Filter '*.java' -File | ForEach-Object { $_.BaseName + '.class' }
    $classesPresent = $true
    foreach ($className in $requiredClasses) {
        if (-not (Test-Path -LiteralPath (Join-Path $classesDir ('com\wlist\mobile\' + $className)))) {
            $classesPresent = $false
            break
        }
    }
    if (-not $expectedWindowsZipFsFailure -or -not $classesPresent) {
        throw 'Java compilation did not produce a complete app class set.'
    }
    Write-Warning 'Java classes compiled; this Windows Gradle/JDK combination failed only while closing its generated R.jar file system. Continuing to package those verified class outputs.'
}

& $gradle --no-daemon --no-configuration-cache --max-workers=1 --no-watch-fs :app:assembleDebug -x :app:compileDebugJavaWithJavac
if ($LASTEXITCODE -ne 0) { throw 'Android APK packaging failed.' }

$apk = Join-Path $projectRoot 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path -LiteralPath $apk)) { throw 'Gradle reported success but the APK is missing.' }
Get-Item -LiteralPath $apk | Select-Object FullName, Length, LastWriteTime
