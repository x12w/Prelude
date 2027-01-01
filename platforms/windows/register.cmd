@echo off
setlocal
if defined PROCESSOR_ARCHITEW6432 (
    "%SystemRoot%\Sysnative\cmd.exe" /d /c ""%~f0""
    exit /b
)
for %%F in (pinyin.bin wubi.tsv links.tsv rare.tsv sentence.bin) do if not exist "%~dp0data\%%F" goto missing
set "native=%SystemRoot%\System32\regsvr32.exe"
set "x86=%SystemRoot%\SysWOW64\regsvr32.exe"
if not exist "%~dp0PreludeServer.exe" if not exist "%~dp0PreludeServer32.exe" goto missing
if not exist "%x86%" (
    if not exist "%~dp0Prelude32.dll" goto missing
    "%native%" /s "%~dp0Prelude32.dll" || goto failed
    goto ready
)
if not exist "%~dp0Prelude.dll" goto missing
"%native%" /s "%~dp0Prelude.dll" || goto failed
if exist "%~dp0Prelude32.dll" (
    "%x86%" /s "%~dp0Prelude32.dll" || goto failed
)
:ready
rem Sandboxed applications load the DLL, too. Program Files already lets them
rem read it, other folders do not. They never read the data or your profile.
for %%F in (Prelude.dll Prelude32.dll) do if exist "%~dp0%%F" (
    icacls "%~dp0%%F" /grant "*S-1-15-2-1:(RX)" "*S-1-15-2-2:(RX)" >nul || goto failed
)
echo Registered Prelude. Add it to Chinese ^(Simplified^) in Language options.
echo The shared input service starts with the first application that uses it.
exit /b 0
:missing
echo Missing IME binaries or data. Extract the entire package first.
exit /b 1
:failed
echo Registration failed. Run from an elevated terminal and check the DLL architecture.
exit /b 1
