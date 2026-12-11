$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
& ./build.ps1
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
$jdk = $env:JAVA_HOME
if (!$jdk -or !(Test-Path -LiteralPath (Join-Path $jdk 'bin/javac.exe'))) {
  $jdk = (Get-ChildItem 'C:\Program Files\Java' -Directory | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/javac.exe') } | Sort-Object Name -Descending | Select-Object -First 1).FullName
}
New-Item -ItemType Directory -Force build/tests | Out-Null
& (Join-Path $jdk 'bin/javac.exe') --release 21 -encoding UTF-8 -cp 'build/classes;lib/*' -d build/tests tests/StoreTest.java
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }
& (Join-Path $jdk 'bin/java.exe') -ea -cp 'build/tests;build/classes;lib/*' StoreTest
if ($LASTEXITCODE -ne 0) { throw 'Tests failed' }
