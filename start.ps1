$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$jdk = $env:JAVA_HOME
if (!$jdk -or !(Test-Path -LiteralPath (Join-Path $jdk 'bin/java.exe'))) {
  $jdk = (Get-ChildItem 'C:\Program Files\Java' -Directory -ErrorAction SilentlyContinue | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/java.exe') } | Sort-Object Name -Descending | Select-Object -First 1).FullName
}
if (!$jdk) { throw 'Install JDK 21+ and set JAVA_HOME.' }
if (!(Test-Path -LiteralPath config.properties)) { Copy-Item config.example.properties config.properties }
& (Join-Path $jdk 'bin/java.exe') -cp 'cashier-bot.jar;lib/*' Main
exit $LASTEXITCODE
