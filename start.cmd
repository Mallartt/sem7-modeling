@echo off
setlocal EnableExtensions
set "SEM7_MODEL=%~dp0Cloud_Load_Coursework.alp"
set "SEM7_WORKSPACE=%~dp0.anylogic-workspace"
set "SEM7_ANYLOGIC="

if not exist "%SEM7_MODEL%" goto model_missing

for /d %%D in ("%ProgramFiles%\AnyLogic 8.9*Personal Learning Edition") do (
    if exist "%%~fD\AnyLogic.exe" set "SEM7_ANYLOGIC=%%~fD\AnyLogic.exe"
)
if not defined SEM7_ANYLOGIC (
    for /d %%D in ("%ProgramFiles(x86)%\AnyLogic 8.9*Personal Learning Edition") do (
        if exist "%%~fD\AnyLogic.exe" set "SEM7_ANYLOGIC=%%~fD\AnyLogic.exe"
    )
)
if not defined SEM7_ANYLOGIC (
    for /d %%D in ("%ProgramFiles%\AnyLogic*Personal Learning Edition") do (
        if exist "%%~fD\AnyLogic.exe" set "SEM7_ANYLOGIC=%%~fD\AnyLogic.exe"
    )
)
if not defined SEM7_ANYLOGIC (
    for /d %%D in ("%ProgramFiles(x86)%\AnyLogic*Personal Learning Edition") do (
        if exist "%%~fD\AnyLogic.exe" set "SEM7_ANYLOGIC=%%~fD\AnyLogic.exe"
    )
)
if not defined SEM7_ANYLOGIC (
    for /f "delims=" %%D in ('where AnyLogic.exe 2^>nul') do (
        if not defined SEM7_ANYLOGIC set "SEM7_ANYLOGIC=%%D"
    )
)
if not defined SEM7_ANYLOGIC goto anylogic_missing

if /i "%~1"=="--check" (
    echo "%SEM7_ANYLOGIC%" -data "%SEM7_WORKSPACE%" -r "%SEM7_MODEL%" Simulation
    exit /b 0
)

start "" /D "%~dp0" "%SEM7_ANYLOGIC%" -data "%SEM7_WORKSPACE%" -r "%SEM7_MODEL%" Simulation
if errorlevel 1 goto launch_failed
exit /b 0

:model_missing
echo Cloud_Load_Coursework.alp must be in the same folder as start.cmd.
goto failed

:anylogic_missing
echo AnyLogic Personal Learning Edition was not found in Program Files or PATH.
echo Install AnyLogic 8.9 / 8.9.9 or newer, then try again.
goto failed

:launch_failed
echo Windows could not start AnyLogic.

:failed
pause
exit /b 1
