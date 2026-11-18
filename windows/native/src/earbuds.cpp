// AirPods on this PC, for hand-off: seeing where they are and what they say, connecting and letting
// go, pausing, keeping the speakers quiet, and the beacons devices tell each other with. No rules
// here: when to do any of it is the shared core's HandoffEngine. The same commands as the Mac's:
//
//   earbuds.watch {addresses?, keys?, encs?, self?}  start reporting. addresses: the garden's AirPods,
//                                 to pick which paired ones are meant; keys: their identity keys (hex),
//                                 to tell their broadcasts from anyone else's; encs: their encryption
//                                 keys (hex), to read who has them from those broadcasts; self: the
//                                 app's pid, whose own sounds aren't the person playing something
//   -> earbuds.seen {found, name, address, here, heardAgo, worn, state, holder, holderIsMe, playing, media, sinceInput, bluetooth}
//                                 ten times a second: everything the engine needs to see. playing:
//                                 a sound of the person's in the last moment (never Windows' own
//                                 chimes); media: one of those from an app for music or video (a
//                                 browser, a player, OpenGarden's own Media), which may take the
//                                 earbuds at once, where any other sound must go on a while first
//   earbuds.take {}               connect them here and make them the sound output
//   -> earbuds.took {ok, seconds, why}   why: which stage it got to, and how long each took
//   earbuds.release {}            let them go
//   media.pause {}                pause what is playing
//   speakers.quiet {on}           silence this PC's own speakers, or let them sound again
//   beacon.say {uuid?}            broadcast this (nothing, if missing)
//   beacon.listen {uuids}         report these when heard
//   -> beacon.heard {uuid}
//
// How Windows is made to do each: the AirPods' broadcasts and the beacons are Bluetooth LE
// advertisements (WinRT). Connecting is a Bluetooth link first (an uncached service query), then
// the Bluetooth audio driver's own "one-shot reconnect"; releasing is its "disconnect". Both are
// reached through the sound output's kernel-streaming filter (what the Sound settings' Connect
// button does). Which output is playing, and how loud, is Core Audio;
// choosing the output is the policy interface every sound-switching tool uses. Pausing is the
// system's media controls (the ones the media keys drive).

#include "bridge.h"

#include <ole2.h>
#include <initguid.h>
#include <mmdeviceapi.h>
#include <audiopolicy.h>
#include <devicetopology.h>
#include <endpointvolume.h>
#include <functiondiscoverykeys_devpkey.h>
#include <ks.h>
#include <ksmedia.h>
#include <bcrypt.h>
#include <powrprof.h>

#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Bluetooth.Advertisement.h>
#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <winrt/Windows.Devices.Bluetooth.Rfcomm.h>
#include <winrt/Windows.Devices.Enumeration.h>
#include <winrt/Windows.Devices.Radios.h>
#include <winrt/Windows.Media.Control.h>
#include <winrt/Windows.Storage.Streams.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <map>
#include <mutex>
#include <optional>
#include <set>

using namespace bridge;
using namespace winrt::Windows::Devices::Bluetooth;
using namespace winrt::Windows::Devices::Bluetooth::Advertisement;
using namespace winrt::Windows::Devices::Bluetooth::GenericAttributeProfile;
using namespace winrt::Windows::Devices::Enumeration;
using namespace winrt::Windows::Devices::Radios;
using namespace winrt::Windows::Media::Control;
using Clock = std::chrono::steady_clock;

// The interface Windows' own Sound settings use to choose the output. Not in the SDK, but the same
// since Windows 7; only the order of its methods matters here.
interface DECLSPEC_UUID("f8679f50-850a-41cf-9c72-430f290290c8") IPolicyConfig : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetMixFormat(PCWSTR, WAVEFORMATEX**) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetDeviceFormat(PCWSTR, INT, WAVEFORMATEX**) = 0;
    virtual HRESULT STDMETHODCALLTYPE ResetDeviceFormat(PCWSTR) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDeviceFormat(PCWSTR, WAVEFORMATEX*, WAVEFORMATEX*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetProcessingPeriod(PCWSTR, INT, PINT64, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetProcessingPeriod(PCWSTR, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetShareMode(PCWSTR, void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetShareMode(PCWSTR, void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetPropertyValue(PCWSTR, BOOL, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetPropertyValue(PCWSTR, BOOL, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDefaultEndpoint(PCWSTR, ERole) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetEndpointVisibility(PCWSTR, INT) = 0;
};
class DECLSPEC_UUID("870af99c-171d-4f9e-af0d-e63df40c2bc9") CPolicyConfigClient;

namespace {

using Key = std::array<uint8_t, 16>;

// ---- What is known (main thread, unless locked) ----

struct Paired {
    uint64_t address = 0;
    std::wstring name;
    winrt::guid container{};
    bool hasContainer = false;
};
std::optional<Paired> paired;
std::vector<uint64_t> wanted;
DWORD appPid = 0;

/** The AirPods' last broadcast that was theirs. Written on Bluetooth's thread. */
struct Advert {
    bool worn = false;
    int state = 0;
    int rssi = -127;
    Clock::time_point at{};
    /** The end of the Bluetooth address of the device that has them now, from the encrypted part (with an encryption key). */
    std::optional<std::array<uint8_t, 3>> holder;
};
std::mutex advertLock;
std::optional<Advert> advert;
std::vector<Key> keys; // guarded by advertLock
std::vector<Key> encs; // guarded by advertLock
/** The end of this PC's own Bluetooth address, as the AirPods say a holder's (once known). */
std::optional<std::array<uint8_t, 3>> ownTail; // guarded by advertLock

std::mutex beaconLock;
std::set<std::wstring> listening;
std::map<std::wstring, Clock::time_point> lastHeard;

std::atomic<int> radio{0}; // 0 starting, 1 on, 2 off, 3 none
BluetoothLEAdvertisementWatcher watcher{nullptr};
BluetoothLEAdvertisementPublisher publisher{nullptr};
GattServiceProvider gattBeacon{nullptr};
std::optional<winrt::guid> saying;

// Sound
winrt::com_ptr<IMMDeviceEnumerator> sound;
std::vector<winrt::com_ptr<IMMDevice>> theirOutputs; // the AirPods' outputs, headphones first
std::vector<winrt::com_ptr<IAudioSessionManager2>> activeOutputs;
Clock::time_point lastSound{};
std::wstring quieted;
int quietTries = 0;

bool taking = false;
Clock::time_point takeStarted{};
// The take in progress: the Bluetooth device it linked to (kept while taking), when the link came
// up (ms after the start, -1 if it didn't), one-shots sent, and when their output became active.
BluetoothDevice linking{nullptr};
winrt::event_token linkWatch{};
std::atomic<long long> linkSeenAt{-1}; // when Windows said the link was up (ms after the start); any thread
std::wstring linkHow;                  // how the link step went, for the log
long long linkedAfter = -1;
int shots = 0;
Clock::time_point lastShot{};
Clock::time_point activeSince{};
bool reporting = false;

// ---- Small things ----

std::wstring addressText(uint64_t address) {
    wchar_t text[18];
    swprintf_s(text, L"%02X:%02X:%02X:%02X:%02X:%02X", static_cast<int>((address >> 40) & 0xFF), static_cast<int>((address >> 32) & 0xFF),
               static_cast<int>((address >> 24) & 0xFF), static_cast<int>((address >> 16) & 0xFF), static_cast<int>((address >> 8) & 0xFF),
               static_cast<int>(address & 0xFF));
    return text;
}

std::optional<uint64_t> parseAddress(std::wstring const& text) {
    uint64_t value = 0;
    int digits = 0;
    for (wchar_t c : text) {
        if (c == L':' || c == L'-') continue;
        int digit = iswdigit(c) ? c - L'0' : (towupper(c) >= L'A' && towupper(c) <= L'F') ? towupper(c) - L'A' + 10 : -1;
        if (digit < 0) return std::nullopt;
        value = (value << 4) | static_cast<uint64_t>(digit);
        digits++;
    }
    if (digits != 12) return std::nullopt;
    return value;
}

std::optional<Key> parseKey(std::wstring const& hex) {
    if (hex.size() != 32) return std::nullopt;
    Key key{};
    for (size_t i = 0; i < 16; i++) {
        wchar_t pair[3] = {hex[2 * i], hex[2 * i + 1], 0};
        wchar_t* end = nullptr;
        key[i] = static_cast<uint8_t>(wcstoul(pair, &end, 16));
        if (end != pair + 2) return std::nullopt;
    }
    return key;
}

/** A UUID as the app writes it: lower case, with dashes, no braces. */
std::wstring uuidText(winrt::guid const& g) {
    wchar_t text[37];
    swprintf_s(text, L"%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x", g.Data1, g.Data2, g.Data3, g.Data4[0], g.Data4[1], g.Data4[2], g.Data4[3],
               g.Data4[4], g.Data4[5], g.Data4[6], g.Data4[7]);
    return text;
}

std::optional<winrt::guid> parseUuid(std::wstring text) {
    text.erase(std::remove(text.begin(), text.end(), L'-'), text.end());
    if (text.size() != 32) return std::nullopt;
    auto part = [&](size_t at, size_t length) { return std::wcstoull(text.substr(at, length).c_str(), nullptr, 16); };
    winrt::guid g{};
    g.Data1 = static_cast<uint32_t>(part(0, 8));
    g.Data2 = static_cast<uint16_t>(part(8, 4));
    g.Data3 = static_cast<uint16_t>(part(12, 4));
    for (size_t i = 0; i < 8; i++) g.Data4[i] = static_cast<uint8_t>(part(16 + 2 * i, 2));
    return g;
}

long long millisSince(Clock::time_point then) { return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - then).count(); }

// ---- Telling the AirPods' broadcasts from anyone else's ----

/** AES-128 of one block, as the Bluetooth specification's e() function (both reversed, as LibrePods does). */
std::array<uint8_t, 16> e(Key const& key, std::array<uint8_t, 16> const& data) {
    static BCRYPT_ALG_HANDLE aes = [] {
        BCRYPT_ALG_HANDLE handle = nullptr;
        BCryptOpenAlgorithmProvider(&handle, BCRYPT_AES_ALGORITHM, nullptr, 0);
        BCryptSetProperty(handle, BCRYPT_CHAINING_MODE, reinterpret_cast<PUCHAR>(const_cast<wchar_t*>(BCRYPT_CHAIN_MODE_ECB)), sizeof(BCRYPT_CHAIN_MODE_ECB), 0);
        return handle;
    }();
    Key swappedKey;
    std::reverse_copy(key.begin(), key.end(), swappedKey.begin());
    std::array<uint8_t, 16> in, out{};
    std::reverse_copy(data.begin(), data.end(), in.begin());
    BCRYPT_KEY_HANDLE handle = nullptr;
    if (BCryptGenerateSymmetricKey(aes, &handle, nullptr, 0, swappedKey.data(), 16, 0) != 0) return out;
    ULONG got = 0;
    BCryptEncrypt(handle, in.data(), 16, nullptr, nullptr, 0, out.data(), 16, &got, 0);
    BCryptDestroyKey(handle);
    std::reverse(out.begin(), out.end());
    return out;
}

/** AES-128 decryption of one block, the key and block as they are (as LibrePods reads the AirPods' broadcasts). */
std::array<uint8_t, 16> decrypt(Key const& key, uint8_t const* block) {
    static BCRYPT_ALG_HANDLE aes = [] {
        BCRYPT_ALG_HANDLE handle = nullptr;
        BCryptOpenAlgorithmProvider(&handle, BCRYPT_AES_ALGORITHM, nullptr, 0);
        BCryptSetProperty(handle, BCRYPT_CHAINING_MODE, reinterpret_cast<PUCHAR>(const_cast<wchar_t*>(BCRYPT_CHAIN_MODE_ECB)), sizeof(BCRYPT_CHAIN_MODE_ECB), 0);
        return handle;
    }();
    std::array<uint8_t, 16> in{}, out{};
    std::copy(block, block + 16, in.begin());
    BCRYPT_KEY_HANDLE handle = nullptr;
    if (BCryptGenerateSymmetricKey(aes, &handle, nullptr, 0, const_cast<uint8_t*>(key.data()), 16, 0) != 0) return out;
    ULONG got = 0;
    BCryptDecrypt(handle, in.data(), 16, nullptr, nullptr, 0, out.data(), 16, &got, 0);
    BCryptDestroyKey(handle);
    return out;
}

/** Whether a broadcast's random address was made with this identity key (the specification's ah()). */
bool resolves(uint64_t address, Key const& key) {
    std::array<uint8_t, 6> rpa; // least significant byte first, as LibrePods reverses the written address
    for (int i = 0; i < 6; i++) rpa[i] = static_cast<uint8_t>((address >> (8 * i)) & 0xFF);
    std::array<uint8_t, 16> padded{};
    padded[0] = rpa[3];
    padded[1] = rpa[4];
    padded[2] = rpa[5];
    auto hash = e(key, padded);
    return hash[0] == rpa[0] && hash[1] == rpa[1] && hash[2] == rpa[2];
}

/** Bluetooth's thread. One of Apple's "proximity pairing" broadcasts: 07 19, then 25 bytes. */
void heardApple(std::vector<uint8_t> const& d, uint64_t from, int rssi) {
    if (d.size() < 27 || d[0] != 0x07 || d[1] != 0x19) return;
    std::lock_guard<std::mutex> lock(advertLock);
    bool theirs;
    if (!keys.empty()) {
        theirs = std::any_of(keys.begin(), keys.end(), [&](Key const& key) { return resolves(from, key); });
    } else {
        // Without the AirPods' key (no phone in the garden has given it yet), the closest AirPods
        // are taken to be these: close enough to be in this person's ears.
        theirs = rssi >= -60 && (!advert || millisSince(advert->at) > 1500 || rssi >= advert->rssi - 6);
    }
    if (!theirs) return;
    // Either bud in an ear: bits 1 and 3 of the status byte, whichever is the primary.
    uint8_t status = d[5];
    Advert heard{(status & 0x0A) != 0, d[10], rssi, Clock::now()};
    // Who has them: bytes 4 to 6 of the last 16, decrypted with their encryption key.
    if (!encs.empty()) {
        auto plain = decrypt(encs.front(), d.data() + d.size() - 16);
        heard.holder = std::array<uint8_t, 3>{plain[4], plain[5], plain[6]};
    }
    advert = heard;
}

void heardServices(winrt::Windows::Foundation::Collections::IVector<winrt::guid> const& uuids) {
    std::lock_guard<std::mutex> lock(beaconLock);
    if (listening.empty()) return;
    auto now = Clock::now();
    for (auto const& uuid : uuids) {
        std::wstring text = uuidText(uuid);
        if (!listening.count(text)) continue;
        auto& last = lastHeard[text];
        if (now - last < std::chrono::milliseconds(250)) continue;
        last = now;
        JsonObject o;
        putText(o, L"uuid", text);
        say(L"beacon.heard", o);
    }
}

void startWatching() {
    if (watcher) {
        if (watcher.Status() != BluetoothLEAdvertisementWatcherStatus::Started) {
            try {
                watcher.Start();
            } catch (...) {
            }
        }
        return;
    }
    watcher = BluetoothLEAdvertisementWatcher();
    watcher.ScanningMode(BluetoothLEScanningMode::Active);
    watcher.Received([](auto const&, BluetoothLEAdvertisementReceivedEventArgs const& args) {
        try {
            auto advertisement = args.Advertisement();
            auto uuids = advertisement.ServiceUuids();
            if (uuids.Size() > 0) heardServices(uuids);
            for (auto const& data : advertisement.ManufacturerData()) {
                if (data.CompanyId() != 0x004C) continue;
                auto buffer = data.Data();
                std::vector<uint8_t> bytes(buffer.Length());
                winrt::Windows::Storage::Streams::DataReader::FromBuffer(buffer).ReadBytes(bytes);
                heardApple(bytes, args.BluetoothAddress(), args.RawSignalStrengthInDBm());
            }
        } catch (...) {
        }
    });
    try {
        watcher.Start();
    } catch (winrt::hresult_error const& e) {
        log(L"couldn't listen over Bluetooth: " + std::wstring(e.message()));
    }
}

// ---- Beacons ----

void stopSaying() {
    if (publisher) {
        try {
            publisher.Stop();
        } catch (...) {
        }
        publisher = nullptr;
    }
    if (gattBeacon) {
        try {
            gattBeacon.StopAdvertising();
        } catch (...) {
        }
        gattBeacon = nullptr;
    }
}

/** Broadcasts one 128-bit service UUID and nothing else, the way the phone and the Mac do. */
void sayBeacon(std::optional<winrt::guid> uuid) {
    if (uuid == saying) return;
    stopSaying();
    saying = uuid;
    if (!uuid) return;
    // Windows decides what an app may put in a broadcast; try the plain way first, then the
    // advertisement of a service, which carries the same UUID.
    try {
        BluetoothLEAdvertisement advertisement;
        advertisement.ServiceUuids().Append(*uuid);
        BluetoothLEAdvertisementPublisher candidate(advertisement);
        candidate.Start();
        publisher = candidate;
        log(L"beacon: as a service UUID");
        return;
    } catch (winrt::hresult_error const& e) {
        log(L"beacon: no service UUIDs (" + std::wstring(e.message()) + L")");
    }
    try {
        // A complete list of 128-bit service UUIDs (type 7), least significant byte first.
        std::array<uint8_t, 16> bytes{};
        std::array<uint8_t, 16> big = {static_cast<uint8_t>(uuid->Data1 >> 24), static_cast<uint8_t>(uuid->Data1 >> 16), static_cast<uint8_t>(uuid->Data1 >> 8),
                                       static_cast<uint8_t>(uuid->Data1), static_cast<uint8_t>(uuid->Data2 >> 8), static_cast<uint8_t>(uuid->Data2),
                                       static_cast<uint8_t>(uuid->Data3 >> 8), static_cast<uint8_t>(uuid->Data3)};
        for (int i = 0; i < 8; i++) big[8 + i] = uuid->Data4[i];
        std::reverse_copy(big.begin(), big.end(), bytes.begin());
        winrt::Windows::Storage::Streams::DataWriter writer;
        writer.WriteBytes(bytes);
        BluetoothLEAdvertisementDataSection section(0x07, writer.DetachBuffer());
        BluetoothLEAdvertisement advertisement;
        advertisement.DataSections().Append(section);
        BluetoothLEAdvertisementPublisher candidate(advertisement);
        candidate.Start();
        publisher = candidate;
        log(L"beacon: as a data section");
        return;
    } catch (winrt::hresult_error const& e) {
        log(L"beacon: no data section (" + std::wstring(e.message()) + L")");
    }
    auto wanted = *uuid;
    background([wanted] {
        try {
            auto made = GattServiceProvider::CreateAsync(wanted).get();
            if (made.Error() != BluetoothError::Success) return;
            auto provider = made.ServiceProvider();
            GattServiceProviderAdvertisingParameters parameters;
            parameters.IsDiscoverable(true);
            parameters.IsConnectable(false);
            provider.StartAdvertising(parameters);
            log(L"beacon: as a GATT service");
            post([provider, wanted] {
                if (saying == wanted) gattBeacon = provider;
                else provider.StopAdvertising();
            });
        } catch (winrt::hresult_error const& e) {
            log(L"couldn't broadcast a beacon: " + std::wstring(e.message()));
        }
    });
}

// ---- Sound ----

std::wstring idOf(IMMDevice* device) {
    LPWSTR id = nullptr;
    if (FAILED(device->GetId(&id))) return L"";
    std::wstring text(id);
    CoTaskMemFree(id);
    return text;
}

DWORD stateOf(IMMDevice* device) {
    DWORD state = 0;
    device->GetState(&state);
    return state;
}

std::wstring defaultOutput() {
    winrt::com_ptr<IMMDevice> device;
    if (!sound || FAILED(sound->GetDefaultAudioEndpoint(eRender, eMultimedia, device.put()))) return L"";
    return idOf(device.get());
}

std::wstring textProperty(IPropertyStore* store, PROPERTYKEY const& key) {
    PROPVARIANT value;
    PropVariantInit(&value);
    std::wstring text;
    if (SUCCEEDED(store->GetValue(key, &value)) && value.vt == VT_LPWSTR && value.pwszVal) text = value.pwszVal;
    PropVariantClear(&value);
    return text;
}

/** Every 2 s on the main thread: which outputs are the AirPods', and which outputs are in use. */
void refreshOutputs() {
    if (!sound) {
        CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(sound.put()));
        if (!sound) return;
    }
    std::vector<std::pair<int, winrt::com_ptr<IMMDevice>>> theirs;
    std::vector<winrt::com_ptr<IAudioSessionManager2>> active;
    winrt::com_ptr<IMMDeviceCollection> all;
    if (FAILED(sound->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE | DEVICE_STATE_UNPLUGGED, all.put()))) return;
    UINT count = 0;
    all->GetCount(&count);
    for (UINT i = 0; i < count; i++) {
        winrt::com_ptr<IMMDevice> device;
        if (FAILED(all->Item(i, device.put()))) continue;
        if (stateOf(device.get()) == DEVICE_STATE_ACTIVE) {
            winrt::com_ptr<IAudioSessionManager2> sessions;
            if (SUCCEEDED(device->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr, sessions.put_void()))) active.push_back(sessions);
        }
        if (!paired) continue;
        winrt::com_ptr<IPropertyStore> store;
        if (FAILED(device->OpenPropertyStore(STGM_READ, store.put()))) continue;
        bool same = false;
        PROPVARIANT value;
        PropVariantInit(&value);
        if (paired->hasContainer && SUCCEEDED(store->GetValue(PKEY_Device_ContainerId, &value)) && value.vt == VT_CLSID && value.puuid) {
            same = memcmp(value.puuid, &paired->container, sizeof(GUID)) == 0;
        }
        PropVariantClear(&value);
        if (!same) same = !paired->name.empty() && textProperty(store.get(), PKEY_DeviceInterface_FriendlyName) == paired->name;
        if (!same) continue;
        PropVariantInit(&value);
        int form = 0;
        if (SUCCEEDED(store->GetValue(PKEY_AudioEndpoint_FormFactor, &value)) && value.vt == VT_UI4) form = static_cast<int>(value.ulVal);
        PropVariantClear(&value);
        // Stereo headphones (A2DP) first: that is the output for music; the headset (HFP) is for calls.
        theirs.emplace_back(form == Headphones ? 0 : 1, device);
    }
    std::stable_sort(theirs.begin(), theirs.end(), [](auto const& a, auto const& b) { return a.first < b.first; });
    theirOutputs.clear();
    for (auto& [rank, device] : theirs) theirOutputs.push_back(device);
    activeOutputs = active;
}

/** When their output here last came up (main thread): a broadcast from before then says nothing about it. */
Clock::time_point outputUpSince{};

/** Whether one of their outputs is up, as Windows says; notes since when. */
bool outputUp() {
    bool up = std::any_of(theirOutputs.begin(), theirOutputs.end(), [](auto const& device) { return stateOf(device.get()) == DEVICE_STATE_ACTIVE; });
    if (!up) outputUpSince = {};
    else if (outputUpSince == Clock::time_point{}) outputUpSince = Clock::now();
    return up;
}

/**
 * Whether the AirPods' own broadcast, heard since their output here came up, says another device
 * has them. Windows keeps that output for a long while after another device took them (19 s seen,
 * with a Mac), but the broadcast says so at once; and when they come here, it says this PC a
 * moment before the output shows (0.3 to 1.4 s seen). False when it can't say: without their
 * encryption key, or before this PC's own address is known.
 */
bool elsewhere() {
    std::lock_guard<std::mutex> lock(advertLock);
    return advert && advert->holder && ownTail && advert->at >= outputUpSince && *advert->holder != *ownTail;
}

/** The end of the address of the device their broadcast says has them, "3c:a7:23" (or empty). */
std::wstring holderText() {
    std::lock_guard<std::mutex> lock(advertLock);
    if (!advert || !advert->holder) return L"";
    wchar_t text[16];
    swprintf_s(text, L"%02x:%02x:%02x", (*advert->holder)[0], (*advert->holder)[1], (*advert->holder)[2]);
    return text;
}

/** Whether the AirPods are connected to this PC: their output is up, and they don't say another device has them. */
bool here() {
    return outputUp() && !elsewhere();
}

bool isTheirs(std::wstring const& id) {
    return std::any_of(theirOutputs.begin(), theirOutputs.end(), [&](auto const& device) { return idOf(device.get()) == id; });
}

/** A process's program, lowercase, without ".exe": "msedge". Kept for each process id while it runs. */
std::wstring programOf(DWORD pid) {
    static std::map<DWORD, std::wstring> known;
    if (auto found = known.find(pid); found != known.end()) return found->second;
    std::wstring name;
    if (HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid)) {
        wchar_t path[MAX_PATH * 2];
        DWORD size = static_cast<DWORD>(std::size(path));
        if (QueryFullProcessImageNameW(process, 0, path, &size)) {
            name.assign(path, size);
            if (auto slash = name.find_last_of(L"\\/"); slash != std::wstring::npos) name = name.substr(slash + 1);
            for (auto& c : name) c = static_cast<wchar_t>(towlower(c));
            if (name.size() > 4 && name.compare(name.size() - 4, 4, L".exe") == 0) name.resize(name.size() - 4);
        }
        CloseHandle(process);
    }
    // Process ids are used again once a process ends: what is kept is forgotten now and then.
    if (known.size() > 512) known.clear();
    known[pid] = name;
    return name;
}

/**
 * Windows' own programs that make a sound of their own now and then (a notification, the shell's
 * clicks), outside the system sounds session that plays most of them: never the person playing
 * something, so never a reason to take the earbuds (as a Mac ignores usernoted and
 * systemsoundserverd). A toast's chime, on Windows 11, is the system sounds session.
 */
bool chimes(std::wstring const& program) {
    static std::set<std::wstring> const shell = {
        L"shellexperiencehost", L"startmenuexperiencehost", L"searchhost", L"lockapp", L"explorer", L"systemsettings",
        L"windowsinternal.composableshell.experiences.textinput.inputapp", L"textinputhost",
    };
    return shell.count(program) > 0;
}

/**
 * Apps for music and video, whose sound starting just after the person pressed something is them
 * pressing play: browsers (YouTube, Spotify on the web), players, and OpenGarden's own Media (a
 * phone's sound or picture played here). Anything else must go on a while before it counts.
 */
bool media(std::wstring const& program) {
    static std::set<std::wstring> const apps = {
        L"msedge", L"chrome", L"firefox", L"brave", L"opera", L"vivaldi", L"arc",
        L"spotify", L"music.ui", L"microsoft.media.player", L"wmplayer", L"vlc", L"itunes", L"applemusic", L"foobar2000",
        L"mpv", L"netflix", L"plex", L"plex htpc", L"opengarden-media",
    };
    if (apps.count(program)) return true;
    // Each in its 32- and 64-bit, and mini, builds.
    for (wchar_t const* family : {L"mpc-hc", L"mpc-be", L"potplayer"}) {
        if (program.rfind(family, 0) == 0) return true;
    }
    return false;
}

/** When a media app (see [media]) last made a sound. */
Clock::time_point lastMedia{};

/** Whether what is playing now is a media app's: a sound of one in the last moment. Read after [playing]. */
bool playingMedia() { return lastMedia != Clock::time_point{} && millisSince(lastMedia) < 1500; }

/**
 * Whether the person's own sound is playing: a session that isn't system sounds, Windows' own
 * chimes or this app, with sound in the last moment. Notes whether that sound is a media app's too.
 */
bool playing() {
    DWORD self = GetCurrentProcessId();
    for (auto const& manager : activeOutputs) {
        winrt::com_ptr<IAudioSessionEnumerator> sessions;
        if (FAILED(manager->GetSessionEnumerator(sessions.put()))) continue;
        int count = 0;
        sessions->GetCount(&count);
        for (int i = 0; i < count; i++) {
            winrt::com_ptr<IAudioSessionControl> session;
            if (FAILED(sessions->GetSession(i, session.put()))) continue;
            AudioSessionState state;
            if (FAILED(session->GetState(&state)) || state != AudioSessionStateActive) continue;
            auto described = session.try_as<IAudioSessionControl2>();
            if (!described || described->IsSystemSoundsSession() == S_OK) continue;
            DWORD pid = 0;
            described->GetProcessId(&pid);
            if (pid == self || (appPid && pid == appPid)) continue;
            auto meter = session.try_as<IAudioMeterInformation>();
            float peak = 0;
            if (!meter || FAILED(meter->GetPeakValue(&peak)) || peak <= 0.0005f) continue;
            std::wstring program = programOf(pid);
            if (chimes(program)) continue;
            lastSound = Clock::now();
            if (media(program)) lastMedia = lastSound;
        }
    }
    // A song's quiet moments are still the song.
    return lastSound != Clock::time_point{} && millisSince(lastSound) < 1500;
}

/** Asks the Bluetooth audio driver behind [output] to connect (or disconnect) the device, as Sound settings' Connect does. */
bool oneShot(IMMDevice* output, ULONG what) {
    try {
        winrt::com_ptr<IDeviceTopology> topology;
        winrt::check_hresult(output->Activate(__uuidof(IDeviceTopology), CLSCTX_ALL, nullptr, topology.put_void()));
        winrt::com_ptr<IConnector> connector;
        winrt::check_hresult(topology->GetConnector(0, connector.put()));
        winrt::com_ptr<IConnector> other;
        winrt::check_hresult(connector->GetConnectedTo(other.put()));
        auto part = other.as<IPart>();
        winrt::com_ptr<IDeviceTopology> filterTopology;
        winrt::check_hresult(part->GetTopologyObject(filterTopology.put()));
        LPWSTR filterId = nullptr;
        winrt::check_hresult(filterTopology->GetDeviceId(&filterId));
        winrt::com_ptr<IMMDevice> filter;
        HRESULT got = sound->GetDevice(filterId, filter.put());
        CoTaskMemFree(filterId);
        winrt::check_hresult(got);
        winrt::com_ptr<IKsControl> control;
        winrt::check_hresult(filter->Activate(__uuidof(IKsControl), CLSCTX_ALL, nullptr, control.put_void()));
        KSPROPERTY property{};
        property.Set = KSPROPSETID_BtAudio;
        property.Id = what;
        property.Flags = KSPROPERTY_TYPE_GET;
        ULONG returned = 0;
        return SUCCEEDED(control->KsProperty(&property, sizeof(property), nullptr, 0, &returned));
    } catch (...) {
        return false;
    }
}

void makeDefault(std::wstring const& id) {
    winrt::com_ptr<IPolicyConfig> policy;
    if (FAILED(CoCreateInstance(__uuidof(CPolicyConfigClient), nullptr, CLSCTX_ALL, __uuidof(IPolicyConfig), policy.put_void()))) return;
    policy->SetDefaultEndpoint(id.c_str(), eConsole);
    policy->SetDefaultEndpoint(id.c_str(), eMultimedia);
}

bool setMuted(std::wstring const& id, bool muted) {
    winrt::com_ptr<IMMDevice> device;
    if (!sound || FAILED(sound->GetDevice(id.c_str(), device.put()))) return false;
    winrt::com_ptr<IAudioEndpointVolume> volume;
    if (FAILED(device->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr, volume.put_void()))) return false;
    return SUCCEEDED(volume->SetMute(muted, nullptr));
}

std::optional<bool> isMuted(std::wstring const& id) {
    winrt::com_ptr<IMMDevice> device;
    if (!sound || FAILED(sound->GetDevice(id.c_str(), device.put()))) return std::nullopt;
    winrt::com_ptr<IAudioEndpointVolume> volume;
    if (FAILED(device->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr, volume.put_void()))) return std::nullopt;
    BOOL muted = FALSE;
    if (FAILED(volume->GetMute(&muted))) return std::nullopt;
    return muted != FALSE;
}

/** Silences this PC's own speakers (never the earbuds), or undoes that. After the earbuds leave,
 *  the output falls back to the speakers a moment later, so this keeps trying briefly. */
void tryQuiet() {
    if (quietTries <= 0 || !quieted.empty()) return;
    quietTries--;
    std::wstring out = defaultOutput();
    if (!out.empty() && !isTheirs(out)) {
        if (isMuted(out) == false && setMuted(out, true)) quieted = out;
        return;
    }
    after(30, tryQuiet);
}

void quiet(bool on) {
    if (!on) {
        quietTries = 0;
        if (!quieted.empty()) {
            setMuted(quieted, false);
            quieted.clear();
        }
        return;
    }
    quietTries = 20;
    tryQuiet();
}

// ---- Taking and letting go ----

// A take, from a device that holds the AirPods, in two steps (measured on 14 Nov 2026 with AirPods
// Pro held by a Pixel, on Windows 11):
//
// First a Bluetooth link to them: an uncached service query makes Windows open one, in 0.7 to 2.4 s.
// The AirPods drop the device that had them about half a second later, but a link counts as a
// source, so a Mac's Smart Routing still leaves them alone. Windows closes an idle link after about
// 3 s, which would leave them free (and a Mac would take them), so a query every HOLD_EVERY keeps it.
//
// Then the audio driver's one-shot connect (what Sound settings' Connect does). Windows ignores it
// until about 10 s after a fresh link (one at 8.2 s failed, every one from 10.2 s worked, in 0.1 to
// 1.1 s); the hands-free output has the same wait. So one-shots go from SHOT_FROM after the link,
// every SHOT_EVERY, until their output is there. Without the link first, the one-shot does nothing
// at all while another device holds them: it never even reaches them.
//
// So a take from a busy device takes 11 to 13 s; the core allows a PC 15 s, and the take stays
// inside that, unless the link came late: 10.9 s once (17 Nov 2026, the phone playing to them),
// and the audio's wait after it still has to pass. A take that has its link goes on until
// LINKED_FOR after it, to TAKE_MOST at most; let go before that, and the AirPods are free and a
// Mac takes them (seen 7 s later, with OpenGarden not running on it).
constexpr long long TAKE_FOR = 14000;
constexpr long long LINKED_FOR = 14000;
constexpr long long TAKE_MOST = 25000;
constexpr long long LINK_FOR = 4000;
constexpr long long HOLD_EVERY = 2000;
constexpr long long SHOT_FROM = 8000;
constexpr long long SHOT_EVERY = 1500;
long long firstShotAt = 0; // ms after the start of the take
Clock::time_point lastHold{};

std::wstring secondsText(long long ms) {
    wchar_t text[32];
    swprintf_s(text, L"%.1f s", ms / 1000.0);
    return text;
}

/** What happened, for the hand-off log: which stage the take got to, and how long each took. */
std::wstring takeStory() {
    std::wstring link = linkedAfter >= 0 ? L"linked in " + secondsText(linkedAfter) : L"no Bluetooth link to them";
    if (!linkHow.empty()) link += L" (" + linkHow + L")";
    return link + L", " + std::to_wstring(shots) + (shots == 1 ? L" one-shot" : L" one-shots");
}

void finishTake(bool ok, std::wstring const& why) {
    taking = false;
    if (linking) {
        try {
            linking.ConnectionStatusChanged(linkWatch);
        } catch (...) {
        }
    }
    linking = nullptr;
    JsonObject o;
    putFlag(o, L"ok", ok);
    putNumber(o, L"seconds", millisSince(takeStarted) / 1000.0);
    putText(o, L"why", why);
    say(L"earbuds.took", o);
}

void shoot() {
    if (theirOutputs.empty()) return;
    shots++;
    lastShot = Clock::now();
    oneShot(theirOutputs.front().get(), KSPROPERTY_ONESHOT_RECONNECT);
}

/** Keeps the link up (or brings it up, if it isn't yet): Windows closes one with nothing on it. */
void holdLink() {
    lastHold = Clock::now();
    if (!linking) return;
    try {
        linking.GetRfcommServicesAsync(BluetoothCacheMode::Uncached); // answered or not, it does its work
    } catch (...) {
    }
}

void waitForOutput() {
    if (!taking) return;
    // A link that came up late (on a later query) starts the wait for the audio from then.
    if (linkedAfter < 0 && linkSeenAt >= 0) {
        linkedAfter = linkSeenAt;
        firstShotAt = linkedAfter + SHOT_FROM;
    }
    outputUp();
    // An output Windows still shows after another device took them is not them coming here.
    bool away = elsewhere();
    if (!theirOutputs.empty()) {
        auto& target = theirOutputs.front();
        if (stateOf(target.get()) == DEVICE_STATE_ACTIVE && !away) {
            if (activeSince == Clock::time_point{}) activeSince = Clock::now();
            std::wstring id = idOf(target.get());
            if (defaultOutput() == id) {
                finishTake(true, takeStory() + L", sound after " + secondsText(millisSince(takeStarted)));
                return;
            }
            // Windows usually switches by itself; if the output is there and it hasn't, switch.
            if (millisSince(activeSince) > 1000) makeDefault(id);
        } else {
            if (millisSince(takeStarted) >= firstShotAt && millisSince(lastShot) >= SHOT_EVERY) shoot();
            if (millisSince(lastHold) >= HOLD_EVERY) holdLink();
        }
    }
    long long deadline = linkedAfter < 0 ? TAKE_FOR : std::clamp(linkedAfter + LINKED_FOR, TAKE_FOR, TAKE_MOST);
    if (millisSince(takeStarted) > deadline) {
        bool came = !theirOutputs.empty() && stateOf(theirOutputs.front().get()) == DEVICE_STATE_ACTIVE;
        std::wstring holder = holderText();
        finishTake(false, takeStory() + (away ? L", but they stayed with another device (address ending " + holder + L")"
                                         : came ? L", but Windows didn't make them the output"
                                                : L", but no sound output appeared"));
        return;
    }
    after(50, waitForOutput);
}

/** Main thread, once the link step is over (up or not): the audio, then waiting for it. */
void afterLink(BluetoothDevice const& device, winrt::event_token watch, bool up, std::wstring const& how) {
    linking = device;
    linkWatch = watch;
    if (!taking) {
        finishTake(false, L"");
        return;
    }
    linkHow = how;
    if (up) {
        long long seen = linkSeenAt.load();
        linkedAfter = seen >= 0 ? seen : millisSince(takeStarted);
    }
    // Windows won't connect their audio until about 10 s after a fresh link; until then, only hold it.
    firstShotAt = (linkedAfter >= 0 ? linkedAfter : millisSince(takeStarted)) + SHOT_FROM;
    lastShot = {};
    lastHold = Clock::now();
    refreshOutputs();
    waitForOutput();
}

void take() {
    if (taking) return;
    takeStarted = Clock::now();
    linkedAfter = -1;
    linkSeenAt = -1;
    linkHow.clear();
    shots = 0;
    activeSince = {};
    firstShotAt = 0;
    lastShot = {};
    if (!paired) {
        finishTake(false, L"no AirPods are paired with this PC");
        return;
    }
    refreshOutputs();
    if (theirOutputs.empty()) {
        finishTake(false, L"Windows has no sound output for them");
        return;
    }
    taking = true;
    if (here()) {
        // Already connected here: only the output to choose.
        linkedAfter = 0;
        waitForOutput();
        return;
    }
    uint64_t address = paired->address;
    background([address] {
        using winrt::Windows::Foundation::AsyncStatus;
        BluetoothDevice device{nullptr};
        winrt::event_token watch{};
        bool up = false;
        std::wstring how;
        try {
            device = BluetoothDevice::FromBluetoothAddressAsync(address).get();
            if (!device) {
                how = L"Windows doesn't know them";
            } else {
                // Listening for the link, from before asking for it: it says the moment it is up,
                // and without a listener Windows may not keep ConnectionStatus current.
                watch = device.ConnectionStatusChanged([](BluetoothDevice const& changed, auto const&) {
                    if (changed.ConnectionStatus() != BluetoothConnectionStatus::Connected) return;
                    long long none = -1;
                    linkSeenAt.compare_exchange_strong(none, millisSince(takeStarted));
                });
                up = device.ConnectionStatus() == BluetoothConnectionStatus::Connected;
                if (up) {
                    how = L"already linked";
                } else {
                    auto start = Clock::now();
                    auto query = device.GetRfcommServicesAsync(BluetoothCacheMode::Uncached);
                    AsyncStatus status = query.wait_for(std::chrono::milliseconds(LINK_FOR));
                    if (status == AsyncStatus::Completed) {
                        auto result = query.GetResults();
                        // An answer from them needs a link, whatever ConnectionStatus says yet.
                        if (result.Error() == BluetoothError::Success) {
                            up = true;
                            how = L"answered in " + secondsText(millisSince(start));
                        } else {
                            how = L"query error " + std::to_wstring(static_cast<int>(result.Error())) + L" after " + secondsText(millisSince(start));
                        }
                    } else {
                        query.Cancel();
                        how = status == AsyncStatus::Error ? L"query failed after " + secondsText(millisSince(start)) : L"no answer in " + secondsText(LINK_FOR);
                    }
                    // The link shows a moment after the query is answered.
                    while (!up && device.ConnectionStatus() != BluetoothConnectionStatus::Connected && millisSince(start) < LINK_FOR) Sleep(20);
                    up = up || device.ConnectionStatus() == BluetoothConnectionStatus::Connected || linkSeenAt >= 0;
                }
            }
        } catch (winrt::hresult_error const& e) {
            how = L"error " + std::wstring(e.message());
        } catch (...) {
            how = L"error";
        }
        post([device, watch, up, how] { afterLink(device, watch, up, how); });
    });
}

void release() {
    for (auto const& output : theirOutputs) {
        if (stateOf(output.get()) == DEVICE_STATE_ACTIVE) oneShot(output.get(), KSPROPERTY_ONESHOT_DISCONNECT);
    }
}

// ---- Finding them ----

/** Background. Which paired Bluetooth device is the AirPods: the garden's, or failing that any AirPods. */
void findPaired() {
    std::vector<uint64_t> wantedNow;
    {
        std::lock_guard<std::mutex> lock(advertLock);
        wantedNow = wanted;
    }
    background([wantedNow] {
        std::optional<Paired> chosen;
        bool exact = false;
        auto selector = BluetoothDevice::GetDeviceSelectorFromPairingState(true);
        auto properties = winrt::single_threaded_vector<winrt::hstring>({L"System.Devices.Aep.ContainerId"});
        for (auto const& info : DeviceInformation::FindAllAsync(selector, properties).get()) {
            BluetoothDevice device{nullptr};
            try {
                device = BluetoothDevice::FromIdAsync(info.Id()).get();
            } catch (...) {
            }
            if (!device) continue;
            Paired candidate{device.BluetoothAddress(), std::wstring(device.Name())};
            if (auto value = info.Properties().TryLookup(L"System.Devices.Aep.ContainerId")) {
                if (auto container = value.try_as<winrt::Windows::Foundation::IReference<winrt::guid>>()) {
                    candidate.container = container.Value();
                    candidate.hasContainer = true;
                }
            }
            if (std::find(wantedNow.begin(), wantedNow.end(), candidate.address) != wantedNow.end()) {
                chosen = candidate;
                exact = true;
                break;
            }
            if (!chosen && candidate.name.find(L"AirPods") != std::wstring::npos) chosen = candidate;
        }
        (void)exact;
        post([chosen] {
            bool changed = chosen.has_value() != paired.has_value() || (chosen && paired && chosen->address != paired->address);
            paired = chosen;
            if (changed) refreshOutputs();
        });
    });
}

void watchRadio() {
    background([] {
        try {
            auto adapter = BluetoothAdapter::GetDefaultAsync().get();
            if (!adapter || !adapter.IsLowEnergySupported()) {
                radio = 3;
                return;
            }
            auto found = adapter.GetRadioAsync().get();
            if (!found) {
                radio = 3;
                return;
            }
            radio = found.State() == RadioState::On ? 1 : 2;
            found.StateChanged([](Radio const& changed, auto const&) {
                radio = changed.State() == RadioState::On ? 1 : 2;
                if (radio == 1) post([] { startWatching(); });
            });
            static Radio kept{nullptr}; // its events last as long as it does
            kept = found;
        } catch (...) {
            radio = 3;
        }
    });
}

// ---- Reporting ----

void report() {
    JsonObject seen;
    putFlag(seen, L"found", paired.has_value());
    int state = radio.load();
    putText(seen, L"bluetooth", state == 0 ? L"starting" : state == 1 ? L"on" : state == 2 ? L"Bluetooth is off" : L"unsupported");
    if (paired) {
        putText(seen, L"name", paired->name.empty() ? L"AirPods" : paired->name);
        putText(seen, L"address", addressText(paired->address));
        putFlag(seen, L"here", here());
    }
    {
        std::lock_guard<std::mutex> lock(advertLock);
        long long age = advert ? millisSince(advert->at) : -1;
        putNumber(seen, L"heardAgo", advert && age < 3'600'000 ? static_cast<double>(age) : -1);
        if (advert) {
            putFlag(seen, L"worn", advert->worn);
            putNumber(seen, L"state", advert->state);
            if (advert->holder) {
                wchar_t text[8];
                swprintf_s(text, L"%02x%02x%02x", (*advert->holder)[0], (*advert->holder)[1], (*advert->holder)[2]);
                putText(seen, L"holder", text);
                if (ownTail) putFlag(seen, L"holderIsMe", *advert->holder == *ownTail);
            }
        }
    }
    putFlag(seen, L"playing", playing());
    putFlag(seen, L"media", playingMedia());
    // Since the last key press, click or move of the pointer on this PC.
    LASTINPUTINFO input{sizeof(LASTINPUTINFO)};
    double idle = GetLastInputInfo(&input) ? static_cast<double>(GetTickCount() - input.dwTime) : 0;
    putNumber(seen, L"sinceInput", idle);
    say(L"earbuds.seen", seen);
}

// A PC that goes to sleep holding the earbuds would keep every other device from them.
ULONG CALLBACK powerChanged(PVOID, ULONG type, PVOID) {
    if (type == PBT_APMSUSPEND) {
        HANDLE done = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        post([done] {
            release();
            SetEvent(done);
        });
        WaitForSingleObject(done, 1500);
        CloseHandle(done);
    }
    return 0;
}

} // namespace

void registerEarbuds() {
    on(L"earbuds.watch", [](JsonObject const& ask, Answer const& answer) {
        {
            std::lock_guard<std::mutex> lock(advertLock);
            wanted.clear();
            for (auto const& text : texts(ask, L"addresses")) {
                if (auto address = parseAddress(text)) wanted.push_back(*address);
            }
            keys.clear();
            for (auto const& text : texts(ask, L"keys")) {
                if (auto key = parseKey(text)) keys.push_back(*key);
            }
            encs.clear();
            for (auto const& text : texts(ask, L"encs")) {
                if (auto key = parseKey(text)) encs.push_back(*key);
            }
        }
        // This PC's own address, to know a broadcast that says this PC has them.
        background([] {
            try {
                auto adapter = winrt::Windows::Devices::Bluetooth::BluetoothAdapter::GetDefaultAsync().get();
                if (!adapter) return;
                uint64_t own = adapter.BluetoothAddress();
                std::lock_guard<std::mutex> lock(advertLock);
                ownTail = std::array<uint8_t, 3>{static_cast<uint8_t>(own >> 16), static_cast<uint8_t>(own >> 8), static_cast<uint8_t>(own)};
            } catch (...) {
            }
        });
        if (ask.HasKey(L"self")) appPid = static_cast<DWORD>(number(ask, L"self"));
        if (!reporting) {
            reporting = true;
            refreshOutputs();
            watchRadio();
            startWatching();
            every(100, report);
            every(2000, [] {
                refreshOutputs();
                if (radio == 1) startWatching();
            });
            every(15000, findPaired);
            static DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS power{powerChanged, nullptr};
            static HPOWERNOTIFY registration = nullptr;
            PowerRegisterSuspendResumeNotification(DEVICE_NOTIFY_CALLBACK, &power, reinterpret_cast<PHPOWERNOTIFY>(&registration));
        }
        findPaired();
        answer(JsonObject());
    });
    on(L"earbuds.take", [](JsonObject const&, Answer const& answer) {
        take();
        answer(JsonObject());
    });
    on(L"earbuds.release", [](JsonObject const&, Answer const& answer) {
        release();
        answer(JsonObject());
    });
    on(L"media.pause", [](JsonObject const&, Answer const& answer) {
        background([answer] {
            bool paused = false;
            try {
                auto media = GlobalSystemMediaTransportControlsSessionManager::RequestAsync().get();
                for (auto const& session : media.GetSessions()) {
                    if (session.GetPlaybackInfo().PlaybackStatus() == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing) {
                        paused = session.TryPauseAsync().get() || paused;
                    }
                }
            } catch (...) {
            }
            JsonObject o;
            putFlag(o, L"ok", paused);
            answer(o);
        });
    });
    on(L"speakers.quiet", [](JsonObject const& ask, Answer const& answer) {
        quiet(flag(ask, L"on"));
        answer(JsonObject());
    });
    on(L"beacon.say", [](JsonObject const& ask, Answer const& answer) {
        sayBeacon(ask.HasKey(L"uuid") ? parseUuid(text(ask, L"uuid")) : std::nullopt);
        answer(JsonObject());
    });
    on(L"beacon.listen", [](JsonObject const& ask, Answer const& answer) {
        {
            std::lock_guard<std::mutex> lock(beaconLock);
            listening.clear();
            for (auto const& uuid : texts(ask, L"uuids")) {
                std::wstring lowered = uuid;
                for (auto& c : lowered) c = towlower(c);
                listening.insert(lowered);
            }
        }
        if (!watcher) startWatching();
        answer(JsonObject());
    });
    // For trying it out: what this PC's Bluetooth can do.
    on(L"bluetooth.info", [](JsonObject const&, Answer const& answer) {
        background([answer] {
            JsonObject o;
            try {
                auto adapter = BluetoothAdapter::GetDefaultAsync().get();
                putFlag(o, L"adapter", adapter != nullptr);
                if (adapter) {
                    putFlag(o, L"lowEnergy", adapter.IsLowEnergySupported());
                    putFlag(o, L"central", adapter.IsCentralRoleSupported());
                    putFlag(o, L"peripheral", adapter.IsPeripheralRoleSupported());
                    putFlag(o, L"advertisementOffload", adapter.IsAdvertisementOffloadSupported());
                }
            } catch (winrt::hresult_error const& e) {
                putText(o, L"why", std::wstring(e.message()));
            }
            answer(o);
        });
    });
    atExit([] {
        // Nothing this did may outlast the app: the speakers sound again, and the beacon stops.
        quiet(false);
        stopSaying();
        if (watcher) {
            try {
                watcher.Stop();
            } catch (...) {
            }
        }
    });
}
