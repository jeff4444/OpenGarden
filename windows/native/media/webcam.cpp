// OpenGarden Camera from Media's side: see webcam.h.

#include "webcam.h"
#include "encoder.h"
#include "../src/bridge.h"

#include <bcrypt.h>
#include <mfapi.h>
#include <shlobj.h>

#include <cstring>
#include <filesystem>
#include <fstream>
#include <vector>

namespace live {

namespace {

std::wstring classKey() { return std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + camera::CLSID_TEXT + L"\\InprocServer32"; }

/** Where the camera goes: Program Files, which the Frame Server (LOCAL SERVICE) may read. */
std::filesystem::path cameraFolder() {
    PWSTR programs = nullptr;
    std::filesystem::path out;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_ProgramFiles, 0, nullptr, &programs))) out = std::filesystem::path(programs) / L"OpenGarden Camera";
    CoTaskMemFree(programs);
    return out;
}

std::wstring registeredDll() {
    wchar_t path[MAX_PATH];
    DWORD size = sizeof(path);
    if (RegGetValueW(HKEY_LOCAL_MACHINE, classKey().c_str(), nullptr, RRF_RT_REG_SZ | RRF_SUBKEY_WOW6464KEY, nullptr, path, &size) != ERROR_SUCCESS) return L"";
    return path;
}

using Registration = HRESULT(STDAPICALLTYPE*)();

HRESULT callExport(std::filesystem::path const& dll, char const* name) {
    HMODULE module = LoadLibraryExW(dll.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!module) return HRESULT_FROM_WIN32(GetLastError());
    auto call = reinterpret_cast<Registration>(GetProcAddress(module, name));
    HRESULT hr = call ? call() : E_NOINTERFACE;
    FreeLibrary(module);
    return hr;
}

} // namespace

CameraMeeting& cameraMeeting() {
    static CameraMeeting meeting;
    return meeting;
}

VirtualCamera& virtualCamera() {
    static VirtualCamera camera;
    return camera;
}

bool VirtualCamera::on() const { return made.load(); }

bool cameraInstalled() {
    std::wstring dll = registeredDll();
    return !dll.empty() && GetFileAttributesW(dll.c_str()) != INVALID_FILE_ATTRIBUTES;
}

/** The name a copy of [dll] is installed under: its own, with the time it was built. */
/**
 * The name a copy of [dll] is installed under: its own, with the start of a SHA-256 of what it holds.
 * The same camera always has the same name, whenever it was built, so an OpenGarden that carries it
 * again finds it installed and asks Windows nothing; a changed one has another name, so a Frame
 * Server still holding the one before loads the new one.
 */
std::wstring installedName(std::wstring const& dll) {
    std::ifstream file(dll, std::ios::binary);
    if (!file) return L"";
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    if (bytes.empty()) return L"";
    uint8_t digest[32];
    if (!BCRYPT_SUCCESS(BCryptHash(BCRYPT_SHA256_ALG_HANDLE, nullptr, 0, bytes.data(), static_cast<ULONG>(bytes.size()), digest, sizeof(digest)))) return L"";
    wchar_t hex[17];
    for (int i = 0; i < 8; i++) swprintf_s(hex + i * 2, 3, L"%02x", digest[i]);
    return std::wstring(L"opengarden-camera-") + hex + L".dll";
}

bool cameraCurrent() {
    if (!cameraInstalled()) return false;
    wchar_t self[MAX_PATH];
    if (!GetModuleFileNameW(nullptr, self, MAX_PATH)) return true;
    auto carried = std::filesystem::path(self).parent_path() / L"opengarden-camera.dll";
    if (!std::filesystem::exists(carried)) return true;
    auto name = installedName(carried.wstring());
    return name.empty() || std::filesystem::path(registeredDll()).filename().wstring() == name;
}

int installCamera(std::wstring const& dll) {
    auto folder = cameraFolder();
    if (folder.empty()) return 2;
    std::error_code error;
    std::filesystem::create_directories(folder, error);
    // Each version under a name of its own: the Frame Server may hold the one before loaded for a
    // while, and would go on using it if the new one took its name.
    auto name = installedName(dll);
    if (name.empty()) return 3;
    auto to = folder / name;
    if (!std::filesystem::exists(to) && !CopyFileW(dll.c_str(), to.c_str(), FALSE)) return 4;
    if (FAILED(callExport(to, "DllRegisterServer"))) return 5;
    // The versions before go: now, or when Windows restarts if one is still loaded.
    for (auto const& entry : std::filesystem::directory_iterator(folder, error)) {
        if (entry.path() == to || entry.path().extension() != L".dll" && entry.path().extension() != L".old") continue;
        if (!DeleteFileW(entry.path().c_str())) MoveFileExW(entry.path().c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT);
    }
    return 0;
}

int uninstallCamera() {
    std::wstring dll = registeredDll();
    if (!dll.empty() && GetFileAttributesW(dll.c_str()) != INVALID_FILE_ATTRIBUTES) callExport(dll, "DllUnregisterServer");
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, (std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + camera::CLSID_TEXT).c_str());
    auto folder = cameraFolder();
    std::error_code error;
    if (!folder.empty()) {
        for (auto const& entry : std::filesystem::directory_iterator(folder, error)) {
            if (!DeleteFileW(entry.path().c_str())) MoveFileExW(entry.path().c_str(), nullptr, MOVEFILE_DELAY_UNTIL_REBOOT);
        }
        RemoveDirectoryW(folder.c_str());
    }
    return 0;
}

bool VirtualCamera::start(std::wstring& why) {
    if (camera) return true;
    if (!cameraInstalled()) {
        why = L"OpenGarden Camera isn't installed";
        return false;
    }
    try {
        startMediaFoundation();
    } catch (...) {
        why = L"Media Foundation didn't start";
        return false;
    }
    winrt::com_ptr<IMFVirtualCamera> made;
    HRESULT hr = MFCreateVirtualCamera(MFVirtualCameraType_SoftwareCameraSource, MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser,
                                       camera::NAME, camera::CLSID_TEXT, nullptr, 0, made.put());
    bool made1 = SUCCEEDED(hr);
    if (made1) hr = made->Start(nullptr);
    if (FAILED(hr)) {
        wchar_t code[16];
        swprintf_s(code, L"%08X", static_cast<unsigned>(hr));
        why = std::wstring(made1 ? L"Windows didn't start the camera (" : L"Windows didn't make the camera (") + code + L")";
        if (made) made->Shutdown();
        return false;
    }
    camera = made;
    this->made = true;
    return true;
}

void VirtualCamera::stop() {
    if (!camera) return;
    this->made = false;
    // Only let go of it: a camera made for this session goes when nothing holds it. Remove() would
    // take the device away from every other Media that made the same camera, the app's too.
    camera->Shutdown();
    camera = nullptr;
}

bool CameraMeeting::open() {
    if (shared) return true;
    // Not too often: the camera makes it only while an app has it.
    ULONGLONG now = GetTickCount64();
    if (triedAt && now - triedAt < 500) return false;
    triedAt = now;
    auto test = camera::testName();
    std::wstring testFrame = test + L"Frame";
    std::pair<wchar_t const*, wchar_t const*> names = test.empty() ? std::pair{camera::SECTION, camera::FRAME_EVENT} : std::pair{test.c_str(), testFrame.c_str()};
    for (auto [sectionName, eventName] : {names}) {
        section = OpenFileMappingW(FILE_MAP_READ | FILE_MAP_WRITE, FALSE, sectionName);
        if (!section) continue;
        shared = static_cast<camera::Shared*>(MapViewOfFile(section, FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, sizeof(camera::Shared)));
        if (!shared || shared->magic != camera::MAGIC || shared->version != camera::VERSION) {
            if (shared) UnmapViewOfFile(shared);
            shared = nullptr;
            CloseHandle(section);
            section = nullptr;
            continue;
        }
        frame = OpenEventW(EVENT_MODIFY_STATE | SYNCHRONIZE, FALSE, eventName);
        return true;
    }
    return false;
}

void CameraMeeting::close() {
    std::lock_guard<std::mutex> held(lock);
    if (shared) UnmapViewOfFile(shared);
    if (frame) CloseHandle(frame);
    if (section) CloseHandle(section);
    shared = nullptr;
    frame = nullptr;
    section = nullptr;
    staging = nullptr;
}

CameraMeeting::Readers CameraMeeting::readers() {
    std::lock_guard<std::mutex> held(lock);
    Readers out;
    if (!open()) return out;
    // A camera that hasn't said it is there for a few seconds has gone (the Frame Server let it go).
    ULONGLONG alive = static_cast<ULONGLONG>(InterlockedCompareExchange64(&shared->alive, 0, 0));
    if (GetTickCount64() - alive > 3000 && InterlockedCompareExchange(&shared->readers, 0, 0) == 0) {
        UnmapViewOfFile(shared);
        CloseHandle(section);
        if (frame) CloseHandle(frame);
        shared = nullptr;
        section = nullptr;
        frame = nullptr;
        return out;
    }
    out.count = InterlockedCompareExchange(&shared->readers, 0, 0);
    out.width = InterlockedCompareExchange(&shared->width, 0, 0);
    out.height = InterlockedCompareExchange(&shared->height, 0, 0);
    return out;
}

void CameraMeeting::put(uint8_t const* nv12, int width, int height) {
    std::lock_guard<std::mutex> held(lock);
    if (!open() || width <= 0 || height <= 0 || static_cast<size_t>(width) * height * 3 / 2 > camera::MAX_FRAME) return;
    LONG64 next = InterlockedCompareExchange64(&shared->written, 0, 0) + 1;
    int slot = static_cast<int>(next % 2);
    // Odd while it is written, so that the camera, reading the slot meanwhile, copies it again.
    InterlockedIncrement64(&shared->slotWriting[slot]);
    std::memcpy(shared->slots[slot], nv12, static_cast<size_t>(width) * height * 3 / 2);
    InterlockedExchange(&shared->frameWidth, width);
    InterlockedExchange(&shared->frameHeight, height);
    InterlockedIncrement64(&shared->slotWriting[slot]);
    InterlockedExchange64(&shared->writtenAt, static_cast<LONG64>(GetTickCount64()));
    InterlockedExchange64(&shared->written, next);
    if (frame) SetEvent(frame);
}

void CameraMeeting::put(Gpu& gpu, ID3D11Texture2D* texture, UINT subresource, int width, int height) {
    std::lock_guard<std::mutex> held(lock);
    if (!open() || width <= 0 || height <= 0 || static_cast<size_t>(width) * height * 3 / 2 > camera::MAX_FRAME) return;
    D3D11_TEXTURE2D_DESC desc{};
    if (staging) staging->GetDesc(&desc);
    if (!staging || desc.Width != static_cast<UINT>(width) || desc.Height != static_cast<UINT>(height)) {
        desc = {};
        desc.Width = static_cast<UINT>(width);
        desc.Height = static_cast<UINT>(height);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_STAGING;
        desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        staging = nullptr;
        if (FAILED(gpu.device->CreateTexture2D(&desc, nullptr, staging.put()))) return;
    }
    D3D11_BOX box{0, 0, 0, static_cast<UINT>(width), static_cast<UINT>(height), 1};
    gpu.context->CopySubresourceRegion(staging.get(), 0, 0, 0, 0, texture, subresource, &box);
    D3D11_MAPPED_SUBRESOURCE mapped{};
    if (FAILED(gpu.context->Map(staging.get(), 0, D3D11_MAP_READ, 0, &mapped))) return;
    LONG64 next = InterlockedCompareExchange64(&shared->written, 0, 0) + 1;
    int slot = static_cast<int>(next % 2);
    InterlockedIncrement64(&shared->slotWriting[slot]);
    uint8_t* to = shared->slots[slot];
    auto const* from = static_cast<uint8_t const*>(mapped.pData);
    for (int y = 0; y < height; y++) std::memcpy(to + static_cast<size_t>(y) * width, from + static_cast<size_t>(y) * mapped.RowPitch, static_cast<size_t>(width));
    uint8_t const* fromUv = from + static_cast<size_t>(mapped.RowPitch) * height;
    uint8_t* toUv = to + static_cast<size_t>(width) * height;
    for (int y = 0; y < height / 2; y++) std::memcpy(toUv + static_cast<size_t>(y) * width, fromUv + static_cast<size_t>(y) * mapped.RowPitch, static_cast<size_t>(width));
    gpu.context->Unmap(staging.get(), 0);
    InterlockedExchange(&shared->frameWidth, width);
    InterlockedExchange(&shared->frameHeight, height);
    InterlockedIncrement64(&shared->slotWriting[slot]);
    InterlockedExchange64(&shared->writtenAt, static_cast<LONG64>(GetTickCount64()));
    InterlockedExchange64(&shared->written, next);
    if (frame) SetEvent(frame);
}

} // namespace live
