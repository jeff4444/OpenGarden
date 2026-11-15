@echo off
rem Builds the Windows app's native layer (windows\native\src) to windows\build\native\opengarden-native.exe.
rem Needs Visual Studio's C++ tools (2022 or later, any edition, or the Build Tools) with the Windows
rem SDK: the "Desktop development with C++" workload has both. Finds them by itself.
setlocal
cd /d "%~dp0"
set "OUT=%~dp0..\build\native"
if not exist "%OUT%" mkdir "%OUT%"
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if not exist "%VSWHERE%" (
    echo Visual Studio's installer isn't here, so its C++ tools can't be found. 1>&2
    exit /b 1
)
set "VS="
for /f "usebackq tokens=*" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VS=%%i"
if not defined VS (
    echo No Visual Studio with the C++ tools was found. Install the "Desktop development with C++" workload. 1>&2
    exit /b 1
)
call "%VS%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
rem A Windows program with no window and no console of its own: the app starts it and speaks to it
rem through its standard input and output. The C runtime is linked in, so it needs nothing installed.
cl /nologo /std:c++20 /EHsc /O2 /MT /W3 /permissive- /utf-8 /DUNICODE /D_UNICODE ^
    /Fo"%OUT%\\" src\*.cpp /Fe"%OUT%\opengarden-native.exe" ^
    /link /SUBSYSTEM:WINDOWS /ENTRY:wmainCRTStartup ^
    windowsapp.lib dnsapi.lib iphlpapi.lib ws2_32.lib powrprof.lib bcrypt.lib ole32.lib oleaut32.lib ^
    user32.lib gdi32.lib shell32.lib windowscodecs.lib propsys.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\*.obj" 2>nul
exit /b 0
