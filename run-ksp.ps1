Set-Location 'D:\Dev\x-codes'

# Clear every cache that could hold a stale KSP result
Remove-Item -Recurse -Force 'D:\Dev\x-codes\core\database\build' -ErrorAction SilentlyContinue
Remove-Item -Recurse -Force 'D:\Dev\x-codes\core\database\.gradle' -ErrorAction SilentlyContinue

# Completely fresh KSP run: no build cache, no incremental, no daemon
Start-Process -FilePath '.\gradlew.bat' `
  -ArgumentList ':core:database:kspDebugKotlin','--no-daemon','--rerun-tasks','--no-build-cache','--info' `
  -RedirectStandardOutput 'D:\Dev\x-codes\kspclean.log' `
  -RedirectStandardError 'D:\Dev\x-codes\kspclean-err.log' `
  -NoNewWindow

Write-Output 'gradle launched in background; see kspclean.log'