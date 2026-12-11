$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$jdk = $env:JAVA_HOME
if (!$jdk -or !(Test-Path -LiteralPath (Join-Path $jdk 'bin/javac.exe'))) {
  $jdk = (Get-ChildItem 'C:\Program Files\Java' -Directory -ErrorAction SilentlyContinue | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/javac.exe') } | Sort-Object Name -Descending | Select-Object -First 1).FullName
}
if (!$jdk) { throw 'Install JDK 21+ and set JAVA_HOME.' }
New-Item -ItemType Directory -Force build/classes | Out-Null
Get-ChildItem -LiteralPath build/classes -Filter *.class -File | Remove-Item
$sources = @(Get-ChildItem src -Filter *.java | ForEach-Object { $_.FullName })
& (Join-Path $jdk 'bin/javac.exe') --release 21 -encoding UTF-8 -cp 'lib/*' -d build/classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }
& (Join-Path $jdk 'bin/jar.exe') --create --file cashier-bot.jar --main-class Main -C build/classes .
if ($LASTEXITCODE -ne 0) { throw 'JAR build failed' }
Write-Output 'Built cashier-bot.jar'
