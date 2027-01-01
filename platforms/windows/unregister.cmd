@echo off
setlocal
if defined PROCESSOR_ARCHITEW6432 (
    "%SystemRoot%\Sysnative\cmd.exe" /d /c ""%~f0""
    exit /b
)
set "native=%SystemRoot%\System32\regsvr32.exe"
set "x86=%SystemRoot%\SysWOW64\regsvr32.exe"
if not exist "%x86%" (
    "%native%" /u /s "%~dp0Prelude32.dll" || goto failed
    goto done
)
set "result=0"
if exist "%~dp0Prelude32.dll" (
    "%x86%" /u /s "%~dp0Prelude32.dll" || set "result=1"
)
"%native%" /u /s "%~dp0Prelude.dll" || goto failed
if "%result%"=="1" goto failed
:done
rem Holds the dictionaries open. No unsaved input can be in it at this point.
for %%F in (PreludeServer.exe PreludeServer32.exe) do taskkill /f /im %%F >nul 2>&1
echo Unregistered Prelude. Close applications before removing the files.
exit /b 0
:failed
echo Unregistration failed. Run from an elevated terminal in the installed directory.
exit /b 1
