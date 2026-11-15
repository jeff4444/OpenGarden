// What this PC shows on its device page that only Windows' own interfaces know: its battery, what
// is playing (and playing and skipping it), and thumbnails from the shell. The files and photos
// themselves are read by the app, through Java's own file calls; nothing here decides anything.
//
//   power.status {}           -> {battery?, ac, charging}  battery 0 to 100, left out on a PC with none
//   media.now {}              -> {present, playing, title, artist, app, output, speakers}
//                                what the media flyout would show; present false if nothing has a
//                                session. output is the sound output's name, speakers whether it is
//                                the PC's own speakers
//   media.control {action}    play, next or previous, on what media.now shows (pausing is media.pause)
//   overview.watch {}         start reporting the two below
//   -> power.changed {}       plugged in or out, or the battery level moved
//   -> media.changed {}       something started, stopped or changed track
//   shell.thumbnail {path, size, out} -> {width, height}
//                                the shell's thumbnail of the file at path (from its cache, or the
//                                file type's own thumbnail handler: photos, videos, PDFs), no wider
//                                or taller than size, written to out as a JPEG. Fails when the shell
//                                has none: it never gives the file type's icon instead
//
// Pausing stays hand-off's media.pause (earbuds.cpp), which pauses whatever plays; the rest uses
// the same media transport controls.

#include "bridge.h"

#include <shlobj.h>
#include <shobjidl.h>
#include <wincodec.h>
#include <powrprof.h>
#include <powersetting.h>
#include <mmdeviceapi.h>

#include <winrt/Windows.Media.Control.h>

#include <algorithm>
#include <atomic>
#include <cstdlib>
#include <map>
#include <thread>
#include <vector>

using namespace bridge;
using namespace winrt::Windows::Media::Control;

namespace {

using Session = GlobalSystemMediaTransportControlsSession;
using Manager = GlobalSystemMediaTransportControlsSessionManager;
using Status = GlobalSystemMediaTransportControlsSessionPlaybackStatus;

// The keys and settings this needs, by value: the SDK's headers only declare them.
const GUID acdcSource{0x5d3e9a59, 0xe9d5, 0x4b00, {0xa6, 0xbd, 0xff, 0x34, 0xff, 0x51, 0x65, 0x48}};  // GUID_ACDC_POWER_SOURCE
const GUID batteryLeft{0xa7ad8041, 0xb45a, 0x4cae, {0x87, 0xa3, 0xee, 0xcb, 0xb4, 0x68, 0xa9, 0xe1}}; // GUID_BATTERY_PERCENTAGE_REMAINING
const PROPERTYKEY interfaceName{{0x026e516e, 0xb814, 0x414b, {0x83, 0xcd, 0x85, 0x6d, 0x6f, 0xef, 0x48, 0x22}}, 2}; // PKEY_DeviceInterface_FriendlyName
const PROPERTYKEY formFactor{{0x1da5d803, 0xd492, 0x4edd, {0x8c, 0x23, 0xe0, 0xc0, 0xff, 0xee, 0x7f, 0x0e}}, 0};   // PKEY_AudioEndpoint_FormFactor

// ---- The battery ----

JsonObject powerStatus() {
    JsonObject o;
    SYSTEM_POWER_STATUS power{};
    if (!GetSystemPowerStatus(&power)) return o;
    // 128: this PC has no battery (a desktop); 255: Windows can't say.
    bool battery = power.BatteryFlag != 128 && power.BatteryFlag != 255 && power.BatteryLifePercent <= 100;
    if (battery) putNumber(o, L"battery", power.BatteryLifePercent);
    putFlag(o, L"ac", power.ACLineStatus == 1);
    putFlag(o, L"charging", battery && (power.BatteryFlag & 8) != 0);
    return o;
}

// Called on a thread of Windows' own.
ULONG CALLBACK powerChanged(PVOID, ULONG type, PVOID) {
    if (type == PBT_POWERSETTINGCHANGE) say(L"power.changed");
    return 0;
}

// ---- What is playing (the background thread only) ----

Manager media{nullptr};
Manager::SessionsChanged_revoker sessionsChanged;
Manager::CurrentSessionChanged_revoker currentChanged;
std::vector<Session::MediaPropertiesChanged_revoker> propertiesChanged;
std::vector<Session::PlaybackInfoChanged_revoker> playbackChanged;
std::map<std::wstring, std::wstring> appNames;

Manager manager() {
    if (!media) media = Manager::RequestAsync().get();
    return media;
}

bool isPlaying(Session const& session) {
    return session.GetPlaybackInfo().PlaybackStatus() == Status::Playing;
}

/** What the media flyout would show: what is playing, the current session first; else the current one, paused. */
Session nowSession() {
    auto all = manager();
    auto current = all.GetCurrentSession();
    if (current && isPlaying(current)) return current;
    for (auto const& session : all.GetSessions()) {
        if (isPlaying(session)) return session;
    }
    return current;
}

/** The app as the Start menu names it ("Spotify", "Microsoft Edge"); else its id as Windows gives it. */
std::wstring appName(std::wstring const& id) {
    if (id.empty()) return L"";
    auto known = appNames.find(id);
    if (known != appNames.end()) return known->second;
    std::wstring name = id;
    winrt::com_ptr<IShellItem> item;
    if (SUCCEEDED(SHCreateItemFromParsingName((L"shell:AppsFolder\\" + id).c_str(), nullptr, IID_PPV_ARGS(item.put())))) {
        PWSTR display = nullptr;
        if (SUCCEEDED(item->GetDisplayName(SIGDN_NORMALDISPLAY, &display)) && display) {
            if (*display) name = display;
            CoTaskMemFree(display);
        }
    }
    appNames[id] = name;
    return name;
}

/** Where it is heard: the default sound output's name, and whether it is the PC's own speakers. */
void putOutput(JsonObject& o) {
    winrt::com_ptr<IMMDeviceEnumerator> devices;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(devices.put())))) return;
    winrt::com_ptr<IMMDevice> device;
    if (FAILED(devices->GetDefaultAudioEndpoint(eRender, eMultimedia, device.put()))) return;
    winrt::com_ptr<IPropertyStore> store;
    if (FAILED(device->OpenPropertyStore(STGM_READ, store.put()))) return;
    PROPVARIANT value;
    PropVariantInit(&value);
    if (SUCCEEDED(store->GetValue(interfaceName, &value)) && value.vt == VT_LPWSTR && value.pwszVal) putText(o, L"output", value.pwszVal);
    PropVariantClear(&value);
    PropVariantInit(&value);
    if (SUCCEEDED(store->GetValue(formFactor, &value)) && value.vt == VT_UI4) putFlag(o, L"speakers", value.ulVal == Speakers);
    PropVariantClear(&value);
}

JsonObject nowPlaying() {
    JsonObject o;
    auto session = nowSession();
    putFlag(o, L"present", static_cast<bool>(session));
    if (!session) return o;
    putFlag(o, L"playing", isPlaying(session));
    auto properties = session.TryGetMediaPropertiesAsync().get();
    if (properties) {
        putText(o, L"title", std::wstring(properties.Title()));
        putText(o, L"artist", std::wstring(properties.Artist()));
    }
    putText(o, L"app", appName(std::wstring(session.SourceAppUserModelId())));
    putOutput(o);
    return o;
}

void changed() { say(L"media.changed"); }

/** Hears every session that is there now: a new track, playing or paused. */
void followSessions() {
    propertiesChanged.clear();
    playbackChanged.clear();
    for (auto const& session : manager().GetSessions()) {
        propertiesChanged.push_back(session.MediaPropertiesChanged(winrt::auto_revoke, [](auto const&, auto const&) { changed(); }));
        playbackChanged.push_back(session.PlaybackInfoChanged(winrt::auto_revoke, [](auto const&, auto const&) { changed(); }));
    }
    changed();
}

// ---- Thumbnails (a thread of their own each) ----

std::atomic<int> making{0};

/** A bitmap the shell made, deleted when done with. */
struct Bitmap {
    HBITMAP handle = nullptr;
    ~Bitmap() {
        if (handle) DeleteObject(handle);
    }
};

/** Writes [bitmap] to [out] as a JPEG, and says how big it is. */
std::pair<UINT, UINT> writeJpeg(HBITMAP bitmap, std::wstring const& out) {
    BITMAP info{};
    if (!GetObjectW(bitmap, sizeof(info), &info) || info.bmWidth <= 0 || info.bmHeight == 0) winrt::throw_hresult(E_FAIL);
    UINT width = static_cast<UINT>(info.bmWidth);
    UINT height = static_cast<UINT>(std::abs(info.bmHeight));
    // Its pixels, the top row first, four bytes each: blue, green, red, alpha.
    BITMAPINFO want{};
    want.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    want.bmiHeader.biWidth = static_cast<LONG>(width);
    want.bmiHeader.biHeight = -static_cast<LONG>(height);
    want.bmiHeader.biPlanes = 1;
    want.bmiHeader.biBitCount = 32;
    want.bmiHeader.biCompression = BI_RGB;
    std::vector<BYTE> pixels(static_cast<size_t>(width) * height * 4);
    HDC screen = GetDC(nullptr);
    int rows = GetDIBits(screen, bitmap, 0, height, pixels.data(), &want, DIB_RGB_COLORS);
    ReleaseDC(nullptr, screen);
    if (rows != static_cast<int>(height)) winrt::throw_hresult(E_FAIL);
    // A thumbnail with see-through parts (a PNG with a clear background) has its colours already
    // multiplied by their alpha: it is laid on white, as a page would show it. One with no alpha
    // at all has zeros there and is left as it is.
    bool alpha = false;
    for (size_t i = 3; i < pixels.size() && !alpha; i += 4) alpha = pixels[i] != 0;
    if (alpha) {
        for (size_t i = 0; i < pixels.size(); i += 4) {
            int clear = 255 - pixels[i + 3];
            for (size_t c = 0; c < 3; c++) pixels[i + c] = static_cast<BYTE>(std::min(255, pixels[i + c] + clear));
        }
    }
    winrt::com_ptr<IWICImagingFactory> factory;
    winrt::check_hresult(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(factory.put())));
    winrt::com_ptr<IWICBitmap> source;
    winrt::check_hresult(factory->CreateBitmapFromMemory(width, height, GUID_WICPixelFormat32bppBGR, width * 4, static_cast<UINT>(pixels.size()), pixels.data(), source.put()));
    winrt::com_ptr<IWICFormatConverter> opaque;
    winrt::check_hresult(factory->CreateFormatConverter(opaque.put()));
    winrt::check_hresult(opaque->Initialize(source.get(), GUID_WICPixelFormat24bppBGR, WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom));
    winrt::com_ptr<IWICStream> file;
    winrt::check_hresult(factory->CreateStream(file.put()));
    winrt::check_hresult(file->InitializeFromFilename(out.c_str(), GENERIC_WRITE));
    winrt::com_ptr<IWICBitmapEncoder> encoder;
    winrt::check_hresult(factory->CreateEncoder(GUID_ContainerFormatJpeg, nullptr, encoder.put()));
    winrt::check_hresult(encoder->Initialize(file.get(), WICBitmapEncoderNoCache));
    winrt::com_ptr<IWICBitmapFrameEncode> frame;
    winrt::check_hresult(encoder->CreateNewFrame(frame.put(), nullptr));
    winrt::check_hresult(frame->Initialize(nullptr));
    winrt::check_hresult(frame->SetSize(width, height));
    WICPixelFormatGUID format = GUID_WICPixelFormat24bppBGR;
    winrt::check_hresult(frame->SetPixelFormat(&format));
    winrt::check_hresult(frame->WriteSource(opaque.get(), nullptr));
    winrt::check_hresult(frame->Commit());
    winrt::check_hresult(encoder->Commit());
    return {width, height};
}

/** Why a step failed: Windows' own words where it has any, and the code either way (the shell's
 *  and the imaging component's codes have no words). */
std::wstring reason(wchar_t const* step, winrt::hresult_error const& e) {
    wchar_t code[16];
    swprintf_s(code, L"0x%08X", static_cast<uint32_t>(e.code().value));
    std::wstring words(e.message());
    bool none = words.empty() || words.find(L"could not be found") != std::wstring::npos;
    return std::wstring(step) + L": " + (none ? L"" : words + L" ") + L"(" + code + L")";
}

JsonObject thumbnail(std::wstring const& path, int size, std::wstring const& out) {
    wchar_t const* step = L"opening the file";
    try {
        winrt::com_ptr<IShellItemImageFactory> shell;
        winrt::check_hresult(SHCreateItemFromParsingName(path.c_str(), nullptr, IID_PPV_ARGS(shell.put())));
        Bitmap bitmap;
        // A thumbnail only, fitted inside size by size: never the file type's icon.
        step = L"making the thumbnail";
        winrt::check_hresult(shell->GetImage(SIZE{size, size}, SIIGBF_THUMBNAILONLY, &bitmap.handle));
        step = L"writing the JPEG";
        auto [width, height] = writeJpeg(bitmap.handle, out);
        JsonObject o;
        putNumber(o, L"width", width);
        putNumber(o, L"height", height);
        return o;
    } catch (winrt::hresult_error const& e) {
        return failed(reason(step, e));
    } catch (...) {
        return failed(std::wstring(step) + L": failed");
    }
}

} // namespace

void registerPages() {
    on(L"power.status", [](JsonObject const&, Answer const& answer) { answer(powerStatus()); });

    on(L"media.now", [](JsonObject const&, Answer const& answer) {
        background([answer] {
            try {
                answer(nowPlaying());
            } catch (winrt::hresult_error const& e) {
                answer(failed(std::wstring(e.message())));
            } catch (...) {
                answer(failed(L"what is playing can't be read"));
            }
        });
    });

    on(L"media.control", [](JsonObject const& ask, Answer const& answer) {
        std::wstring action = text(ask, L"action");
        background([answer, action] {
            bool done = false;
            try {
                auto session = nowSession();
                if (session) {
                    if (action == L"play") done = session.TryPlayAsync().get();
                    else if (action == L"next") done = session.TrySkipNextAsync().get();
                    else if (action == L"previous") done = session.TrySkipPreviousAsync().get();
                }
            } catch (...) {
            }
            JsonObject o;
            putFlag(o, L"ok", done);
            answer(o);
        });
    });

    on(L"overview.watch", [](JsonObject const&, Answer const& answer) {
        static bool watching = false;
        if (!watching) {
            watching = true;
            static DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS power{powerChanged, nullptr};
            static HPOWERNOTIFY plugged = nullptr;
            static HPOWERNOTIFY level = nullptr;
            PowerSettingRegisterNotification(&acdcSource, DEVICE_NOTIFY_CALLBACK, &power, &plugged);
            PowerSettingRegisterNotification(&batteryLeft, DEVICE_NOTIFY_CALLBACK, &power, &level);
            background([] {
                try {
                    auto all = manager();
                    // Windows' events come on threads of its own; the sessions are followed on the background thread.
                    sessionsChanged = all.SessionsChanged(winrt::auto_revoke, [](auto const&, auto const&) { background(followSessions); });
                    currentChanged = all.CurrentSessionChanged(winrt::auto_revoke, [](auto const&, auto const&) { changed(); });
                    followSessions();
                } catch (...) {
                    log(L"pages: what is playing can't be followed");
                }
            });
        }
        answer(JsonObject());
    });

    on(L"shell.thumbnail", [](JsonObject const& ask, Answer const& answer) {
        std::wstring path = text(ask, L"path");
        std::wstring out = text(ask, L"out");
        int size = static_cast<int>(number(ask, L"size", 256));
        if (path.empty() || out.empty() || size < 16 || size > 4096) {
            answer(failed(L"path, out and a size from 16 to 4096 are needed"));
            return;
        }
        // The app asks a few at a time; more than this means something is stuck.
        if (making.load() >= 6) {
            answer(failed(L"busy"));
            return;
        }
        making++;
        // The shell wants a single-threaded apartment of its own, and a slow file (one in the cloud)
        // mustn't hold up the background thread, which hand-off and the clipboard use.
        std::thread([path, size, out, answer] {
            HRESULT com = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
            answer(thumbnail(path, size, out));
            if (SUCCEEDED(com)) CoUninitialize();
            making--;
        }).detach();
    });
}
