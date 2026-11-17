/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

// OpenGarden Camera's setup: the one part of OpenGarden that runs as an administrator, after
// Windows asks the person (UAC), to put the camera (opengarden-camera.dll) where Windows' Camera
// Frame Server may load it, and to take it away again.
//
//   opengarden-camera-setup.exe --install <opengarden-camera.dll>
//   opengarden-camera-setup.exe --uninstall
//
// OpenGarden is installed for one person, in a folder that person's programs may write to. So this
// program trusts nothing in that folder (security #7):
//
// - It loads no library from there. It uses only libraries Windows itself keeps and always loads
//   from System32 (kernel32, advapi32, ole32, shell32: "known DLLs"), and the C runtime is built
//   into it, so a library planted beside it is never loaded. Anything loaded later is looked for
//   in System32 alone.
// - It copies only the camera it was built with: it reads the DLL it is given once, checks those
//   bytes against the SHA-256 built into it (CAMERA_SHA256, by build.cmd), and writes those very
//   bytes. A DLL swapped in after the check is never the one copied.
// - It runs the camera's own registration only from where it was copied to, in Program Files,
//   which only administrators may change.

#include "../camera/shared.h"

#include <windows.h>
#include <shlobj.h>
#include <wincrypt.h>

#include <string>
#include <vector>

#ifndef CAMERA_SHA256
#error "build.cmd passes the camera's SHA-256 as CAMERA_SHA256"
#endif

namespace {

/** The camera's class in HKLM, which its own registration writes. */
std::wstring clsidKey() {
    return std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + camera::CLSID_TEXT;
}

/** C:\Program Files\OpenGarden Camera, where only administrators may write. */
std::wstring cameraFolder() {
    PWSTR programs = nullptr;
    std::wstring out;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_ProgramFiles, 0, nullptr, &programs))) out = std::wstring(programs) + L"\\OpenGarden Camera";
    CoTaskMemFree(programs);
    return out;
}

bool readAll(std::wstring const& path, std::vector<BYTE>& bytes) {
    HANDLE file = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (file == INVALID_HANDLE_VALUE) return false;
    LARGE_INTEGER size{};
    bool ok = GetFileSizeEx(file, &size) && size.QuadPart > 0 && size.QuadPart < 64LL * 1024 * 1024;
    if (ok) {
        bytes.resize(static_cast<size_t>(size.QuadPart));
        DWORD read = 0;
        ok = ReadFile(file, bytes.data(), static_cast<DWORD>(bytes.size()), &read, nullptr) && read == bytes.size();
    }
    CloseHandle(file);
    return ok;
}

/** The SHA-256 of [bytes] as lowercase hex, through CryptoAPI (advapi32), or empty. */
std::wstring sha256(std::vector<BYTE> const& bytes) {
    HCRYPTPROV provider = 0;
    HCRYPTHASH hash = 0;
    std::wstring out;
    if (CryptAcquireContextW(&provider, nullptr, nullptr, PROV_RSA_AES, CRYPT_VERIFYCONTEXT)) {
        if (CryptCreateHash(provider, CALG_SHA_256, 0, 0, &hash)) {
            BYTE digest[32];
            DWORD length = sizeof(digest);
            if (CryptHashData(hash, bytes.data(), static_cast<DWORD>(bytes.size()), 0) && CryptGetHashParam(hash, HP_HASHVAL, digest, &length, 0) && length == 32) {
                wchar_t hex[65];
                for (int i = 0; i < 32; i++) swprintf_s(hex + i * 2, 3, L"%02x", digest[i]);
                out = hex;
            }
            CryptDestroyHash(hash);
        }
        CryptReleaseContext(provider, 0);
    }
    return out;
}

bool same(std::wstring a, std::wstring b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); i++) if (towlower(a[i]) != towlower(b[i])) return false;
    return true;
}

using Registration = HRESULT(STDAPICALLTYPE*)();

/** Calls [name] in the DLL at [dll], a full path in Program Files; what it needs is looked for there, then in System32. */
HRESULT callExport(std::wstring const& dll, char const* name) {
    HMODULE module = LoadLibraryExW(dll.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!module) return HRESULT_FROM_WIN32(GetLastError());
    auto call = reinterpret_cast<Registration>(GetProcAddress(module, name));
    HRESULT hr = call ? call() : E_NOINTERFACE;
    FreeLibrary(module);
    return hr;
}

std::wstring registeredDll() {
    wchar_t path[MAX_PATH];
    DWORD size = sizeof(path);
    std::wstring key = clsidKey() + L"\\InprocServer32";
    if (RegGetValueW(HKEY_LOCAL_MACHINE, key.c_str(), nullptr, RRF_RT_REG_SZ | RRF_SUBKEY_WOW6464KEY, nullptr, path, &size) != ERROR_SUCCESS) return L"";
    return path;
}

/**
 * Each other file in the camera's folder goes: now, or, if one is still loaded and [later] says so,
 * when Windows restarts. Whether one was still loaded.
 */
bool removeOthers(std::wstring const& folder, std::wstring const& keep, bool later) {
    WIN32_FIND_DATAW found;
    HANDLE search = FindFirstFileW((folder + L"\\*").c_str(), &found);
    if (search == INVALID_HANDLE_VALUE) return false;
    bool loaded = false;
    do {
        if (found.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) continue;
        std::wstring path = folder + L"\\" + found.cFileName;
        if (!keep.empty() && same(path, keep)) continue;
        if (DeleteFileW(path.c_str())) continue;
        loaded = true;
        if (later) MoveFileExW(path.c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT);
    } while (FindNextFileW(search, &found));
    FindClose(search);
    return loaded;
}

/**
 * Restarts Windows' Camera Frame Server, which keeps a camera it has loaded until it stops: so a
 * camera installed over one still loaded is used now, not after Windows restarts. (The one before
 * may not even meet this OpenGarden's Media: security #8 gave each person's camera a place of its
 * own.) An app reading a camera this moment loses it for a second, as when the camera is unplugged.
 */
void restartFrameServer() {
    SC_HANDLE manager = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!manager) return;
    SC_HANDLE service = OpenServiceW(manager, L"FrameServer", SERVICE_STOP | SERVICE_START | SERVICE_QUERY_STATUS);
    if (service) {
        SERVICE_STATUS status{};
        if (ControlService(service, SERVICE_CONTROL_STOP, &status) || GetLastError() == ERROR_SERVICE_NOT_ACTIVE) {
            for (int i = 0; i < 100 && QueryServiceStatus(service, &status) && status.dwCurrentState != SERVICE_STOPPED; i++) Sleep(100);
        }
        StartServiceW(service, 0, nullptr);
        CloseServiceHandle(service);
    }
    CloseServiceHandle(manager);
}

int install(std::wstring const& given) {
    std::vector<BYTE> bytes;
    if (!readAll(given, bytes)) return 3;
    std::wstring hash = sha256(bytes);
    // Only the camera this setup was built with.
    if (hash.empty() || !same(hash, CAMERA_SHA256)) return 6;
    std::wstring folder = cameraFolder();
    if (folder.empty()) return 2;
    if (!CreateDirectoryW(folder.c_str(), nullptr) && GetLastError() != ERROR_ALREADY_EXISTS) return 2;
    // Each version under a name of its own: the Frame Server may hold the one before loaded for a
    // while, and would go on using it if the new one took its name.
    std::wstring to = folder + L"\\opengarden-camera-" + hash.substr(0, 16) + L".dll";
    std::vector<BYTE> there;
    if (!readAll(to, there) || !same(sha256(there), hash)) {
        DeleteFileW(to.c_str());
        HANDLE out = CreateFileW(to.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (out == INVALID_HANDLE_VALUE) return 4;
        DWORD written = 0;
        bool ok = WriteFile(out, bytes.data(), static_cast<DWORD>(bytes.size()), &written, nullptr) && written == bytes.size();
        CloseHandle(out);
        if (!ok) {
            DeleteFileW(to.c_str());
            return 4;
        }
    }
    if (FAILED(callExport(to, "DllRegisterServer"))) return 5;
    // The one before, if the Frame Server still has it loaded: it is let go of now.
    if (removeOthers(folder, to, false)) {
        restartFrameServer();
        removeOthers(folder, to, true);
    }
    return 0;
}

int uninstall() {
    std::wstring dll = registeredDll();
    std::wstring folder = cameraFolder();
    // Its own unregistration only from the camera's folder in Program Files.
    if (!dll.empty() && !folder.empty() && dll.size() > folder.size() && same(dll.substr(0, folder.size() + 1), folder + L"\\") &&
        GetFileAttributesW(dll.c_str()) != INVALID_FILE_ATTRIBUTES) {
        callExport(dll, "DllUnregisterServer");
    }
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, clsidKey().c_str());
    if (!folder.empty()) {
        if (removeOthers(folder, L"", false)) {
            restartFrameServer();
            removeOthers(folder, L"", true);
        }
        RemoveDirectoryW(folder.c_str());
    }
    return 0;
}

} // namespace

int wmain(int argc, wchar_t** argv) {
    // Whatever is loaded from here on comes from System32 alone, never from beside this program.
    SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (argc == 3 && std::wstring(argv[1]) == L"--install") return install(argv[2]);
    if (argc == 2 && std::wstring(argv[1]) == L"--uninstall") return uninstall();
    return 1;
}
