$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$outputDir = Join-Path $projectRoot 'build/assistant-checks'
New-Item -ItemType Directory -Force -Path $outputDir | Out-Null
$javaBin = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin' } else { 'D:/System/Java/temurin-21/bin' }
& (Join-Path $javaBin 'javac.exe') -encoding UTF-8 -d $outputDir (Join-Path $projectRoot 'app/src/main/java/com/wlist/mobile/AssistantText.java') (Join-Path $projectRoot 'app/src/main/java/com/wlist/mobile/AssistantContextText.java') (Join-Path $PSScriptRoot 'AssistantTextCheck.java')
if ($LASTEXITCODE -ne 0) { throw 'Assistant speech checks did not compile.' }
& (Join-Path $javaBin 'java.exe') -cp $outputDir com.wlist.mobile.AssistantTextCheck
if ($LASTEXITCODE -ne 0) { throw 'Assistant speech checks failed.' }
