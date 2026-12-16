@echo off
setlocal
if defined PROCESSOR_ARCHITEW6432 (
    "%SystemRoot%\Sysnative\cmd.exe" /d /c ""%~f0""
    exit /b
)
for %%F in (pinyin.bin wubi.tsv links.tsv rare.tsv sentence.bin) do if not exist "%~dp0data\%%F" goto missing
set "native=%SystemRoot%\System32\regsvr32.exe"
set "x86=%SystemRoot%\SysWOW64\regsvr32.exe"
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
echo Registered Prelude. Add it to Chinese ^(Simplified^) in Language options.
exit /b 0
:missing
echo Missing IME binaries or data. Extract the entire package first.
exit /b 1
:failed
echo Registration failed. Run from an elevated terminal and check the DLL architecture.
exit /b 1
