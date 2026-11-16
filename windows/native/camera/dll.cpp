// opengarden-camera.dll: OpenGarden Camera's media source, for Windows' Camera Frame Server.
// Registered in HKLM (the Frame Server is a service: it reads no one's own registry) by
// `opengarden-media.exe --install-camera`, which copies it where a service may read it first.

#include "source.h"

#include <new>
#include <string>

namespace {

HMODULE self = nullptr;

class Factory final : public IClassFactory {
public:
    STDMETHODIMP QueryInterface(REFIID riid, void** out) override {
        if (!out) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IClassFactory)) {
            *out = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return 2; }
    STDMETHODIMP_(ULONG) Release() override { return 1; }
    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID riid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        auto* made = new (std::nothrow) camera::Activate();
        if (!made) return E_OUTOFMEMORY;
        HRESULT hr = made->QueryInterface(riid, out);
        made->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL lock) override {
        if (lock) camera::objects++;
        else camera::objects--;
        return S_OK;
    }
};

Factory factory;

std::wstring classKey() { return std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + camera::CLSID_TEXT; }

LSTATUS setText(HKEY root, std::wstring const& path, wchar_t const* name, std::wstring const& value) {
    HKEY key = nullptr;
    LSTATUS status = RegCreateKeyExW(root, path.c_str(), 0, nullptr, 0, KEY_WRITE | KEY_WOW64_64KEY, nullptr, &key, nullptr);
    if (status != ERROR_SUCCESS) return status;
    status = RegSetValueExW(key, name, 0, REG_SZ, reinterpret_cast<BYTE const*>(value.c_str()), static_cast<DWORD>((value.size() + 1) * sizeof(wchar_t)));
    RegCloseKey(key);
    return status;
}

} // namespace

BOOL APIENTRY DllMain(HMODULE module, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        self = module;
        DisableThreadLibraryCalls(module);
    }
    return TRUE;
}

STDAPI DllGetClassObject(REFCLSID clsid, REFIID riid, void** out) {
    if (!out) return E_POINTER;
    *out = nullptr;
    if (clsid != camera::CLSID_SOURCE) return CLASS_E_CLASSNOTAVAILABLE;
    return factory.QueryInterface(riid, out);
}

STDAPI DllCanUnloadNow() { return camera::objects.load() == 0 ? S_OK : S_FALSE; }

/** The class, machine-wide, at this DLL's own path. Needs administrator rights. */
STDAPI DllRegisterServer() {
    wchar_t path[MAX_PATH];
    if (!GetModuleFileNameW(self, path, MAX_PATH)) return HRESULT_FROM_WIN32(GetLastError());
    LSTATUS status = setText(HKEY_LOCAL_MACHINE, classKey(), nullptr, camera::NAME);
    if (status == ERROR_SUCCESS) status = setText(HKEY_LOCAL_MACHINE, classKey() + L"\\InprocServer32", nullptr, path);
    if (status == ERROR_SUCCESS) status = setText(HKEY_LOCAL_MACHINE, classKey() + L"\\InprocServer32", L"ThreadingModel", L"Both");
    return HRESULT_FROM_WIN32(status);
}

STDAPI DllUnregisterServer() {
    LSTATUS status = RegDeleteTreeW(HKEY_LOCAL_MACHINE, classKey().c_str());
    return status == ERROR_SUCCESS || status == ERROR_FILE_NOT_FOUND ? S_OK : HRESULT_FROM_WIN32(status);
}
