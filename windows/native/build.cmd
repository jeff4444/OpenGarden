@echo off
rem Builds the Windows app's native layer (windows\native\src) to windows\build\native\opengarden-native.exe,
rem and OpenGarden Media (windows\native\media, on the same bridge) to opengarden-media.exe beside it.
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
    windowsapp.lib dnsapi.lib iphlpapi.lib ws2_32.lib powrprof.lib bcrypt.lib ole32.lib oleaut32.lib bthprops.lib ^
    user32.lib gdi32.lib shell32.lib windowscodecs.lib propsys.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\*.obj" 2>nul
rem OpenGarden Media: live sessions, in a process of its own (media\main.cpp says why).
if not exist "%OUT%\media" mkdir "%OUT%\media"
cl /nologo /std:c++20 /EHsc /O2 /MT /W3 /permissive- /utf-8 /DUNICODE /D_UNICODE ^
    /Fo"%OUT%\media\\" media\*.cpp src\bridge.cpp /Fe"%OUT%\opengarden-media.exe" ^
    /link /SUBSYSTEM:WINDOWS /ENTRY:wmainCRTStartup ^
    windowsapp.lib ws2_32.lib bcrypt.lib advapi32.lib ole32.lib oleaut32.lib user32.lib gdi32.lib shell32.lib ^
    d3d11.lib dxgi.lib mfplat.lib mfuuid.lib mf.lib strmiids.lib propsys.lib winmm.lib dwmapi.lib d2d1.lib dwrite.lib mfsensorgroup.lib mfreadwrite.lib windowscodecs.lib shlwapi.lib crypt32.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\media\*.obj" 2>nul
rem OpenGarden Camera: the media source Windows' Camera Frame Server loads for the virtual camera
rem (camera\source.h says how), a DLL that opengarden-camera-setup.exe (below) installs.
rem Built reproducibly (/Brepro: no time in it), so the same code is the same file, and an OpenGarden
rem carrying the same camera again finds it installed (it is installed under a hash of what it holds).
if not exist "%OUT%\camera" mkdir "%OUT%\camera"
cl /nologo /std:c++20 /EHsc /O2 /MT /W3 /permissive- /utf-8 /DUNICODE /D_UNICODE /DNOMINMAX /Brepro /LD ^
    /Fo"%OUT%\camera\\" camera\*.cpp /Fe"%OUT%\opengarden-camera.dll" ^
    /link /Brepro /DEF:camera\camera.def ^
    windowsapp.lib ole32.lib advapi32.lib cfgmgr32.lib mfplat.lib mfuuid.lib d2d1.lib dwrite.lib windowscodecs.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\camera\*.obj" "%OUT%\opengarden-camera.exp" "%OUT%\opengarden-camera.lib" 2>nul
rem OpenGarden Camera's setup: the only part that runs as an administrator (setup\setup.cpp says
rem why it is apart). It copies only the camera built just now: its SHA-256 is built into it. It
rem uses only Windows' own known DLLs (no /MD runtime, no other import library), so nothing planted
rem beside it in the person's folder is loaded.
set "CAMERA_SHA256="
for /f "usebackq tokens=*" %%h in (`powershell -NoProfile -NonInteractive -Command "(Get-FileHash -Algorithm SHA256 -LiteralPath '%OUT%\opengarden-camera.dll').Hash.ToLower()"`) do set "CAMERA_SHA256=%%h"
if not defined CAMERA_SHA256 (
    echo The camera's SHA-256 couldn't be worked out. 1>&2
    exit /b 1
)
if not exist "%OUT%\setup" mkdir "%OUT%\setup"
cl /nologo /std:c++20 /EHsc /O2 /MT /W3 /permissive- /utf-8 /DUNICODE /D_UNICODE /DNOMINMAX "/DCAMERA_SHA256=L\"%CAMERA_SHA256%\"" ^
    /Fo"%OUT%\setup\\" setup\setup.cpp /Fe"%OUT%\opengarden-camera-setup.exe" ^
    /link /SUBSYSTEM:WINDOWS /ENTRY:wmainCRTStartup /DEPENDENTLOADFLAG:0x800 kernel32.lib advapi32.lib ole32.lib shell32.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\setup\*.obj" 2>nul
rem Dragging files that are on another device out of the app's window into Explorer (virtual
rem files): a DLL the app loads into itself (WindowsDragOut), since a drag starts on the window's thread.
cl /nologo /std:c++20 /EHsc /O2 /MT /W3 /permissive- /utf-8 /DUNICODE /D_UNICODE /DNOMINMAX /LD ^
    /Fo"%OUT%\\" drag\drag.cpp /Fe"%OUT%\opengarden-drag.dll" ^
    /link /DEF:drag\drag.def ole32.lib shell32.lib shlwapi.lib user32.lib uuid.lib
if errorlevel 1 exit /b 1
del /q "%OUT%\drag.obj" "%OUT%\opengarden-drag.exp" "%OUT%\opengarden-drag.lib" 2>nul
exit /b 0
