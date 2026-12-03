// AirPods on this PC, for hand-off: seeing where they are and what they say, connecting and letting
// go, pausing, keeping the speakers quiet, and the beacons devices tell each other with. No rules
// here: when to do any of it is the shared core's HandoffEngine. The same commands as the Mac's:
//
//   earbuds.watch {addresses?, keys?, encs?, self?, observe?}  start reporting. addresses: the garden's
//                                 AirPods, to pick which paired ones are meant; keys: their identity keys
//                                 (hex), to tell their broadcasts from anyone else's; encs: their
//                                 encryption keys (hex), to read who has them from those broadcasts;
//                                 self: the app's pid, whose own sounds aren't the person playing
//                                 something; observe (on the first watch only): only watch and report,
//                                 as the test rig's copy beside the app does, never changing the microphone
//   -> earbuds.seen {found, name, address, here, heardAgo, worn, state, flags, lid, holder, holderIsMe, playing,
//                    media, call, sinceInput, bluetooth, link, audio, output, quieted}
//                                 ten times a second: everything the engine needs to see. playing:
//                                 a sound of the person's in the last moment (never Windows' own
//                                 chimes), another app's only once it has gone on 0.5 s, so it reads
//                                 as long as it played; media: one of those from an app for music or video (a
//                                 browser, a player, OpenGarden's own Media), which may take the
//                                 earbuds at once, where any other sound must go on a while first;
//                                 call: an app (not OpenGarden) both listening to a microphone and
//                                 playing sound, as a call does (listening alone, as voice typing or
//                                 a recorder does, isn't one); while there is one and they're here,
//                                 their microphone is the default, and the one before comes back
//                                 after it; caller: the program it's in (for the hand-off log).
//                                 flags, lid: their broadcast's status and lid bytes as
//                                 they are, for diagnostics. For the health checks: link, Windows'
//                                 Bluetooth connection to them is up (missing until it is known);
//                                 audio, one of their sound outputs is there; output, the default
//                                 output is theirs; quieted, this PC's speakers are silenced by
//                                 hand-off
//   earbuds.take {forSound?}      connect them here and make them the sound output; forSound: the take is
//                                 for a sound here, so it ends at once, not taken, if nothing has
//                                 played for 0.7 s (the decision may have read a moment-old sound)
//   -> earbuds.took {ok, seconds, why, calledOff?}   why: which stage it got to, and how long each took;
//                                 calledOff: a take for a sound that had already stopped, not begun (not a failure)
//   earbuds.release {}            let them go: their audio, every default output that is theirs
//                                 (console, media, communications), and a moment later the link
//   -> earbuds.note {text}        what the native layer did on its own, for the hand-off log
//   earbuds.repair {what}         put one missing piece right, as hand-off's health check asks (not
//                                 while a take is going on): "audio" (their output isn't there: the
//                                 audio driver's one-shot connect, with the link brought up first if
//                                 it is down), "route" (their output is there but isn't the default:
//                                 made the default); "control" and "forget" are a phone's, and do
//                                 nothing here
//   media.pause {}                pause what is playing
//   media.play {}                 carry on what media.pause paused (the earbuds came back)
//   -> {ok}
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
#include <winioctl.h>
#include <bluetoothapis.h>
#include <bthdef.h>
#include <bthioctl.h>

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
#include <thread>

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
    /** How many broadcasts in a row have named [holder]. */
    int sameHolder = 0;
    /** How many broadcasts in a row have named a device other than this PC, whichever ones. */
    int notMine = 0;
    /** The broadcast's status byte (which bud is in an ear or the case) and lid byte, as they are, for diagnostics. */
    int flags = 0;
    int lid = 0;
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
std::vector<winrt::com_ptr<IAudioSessionManager2>> activeInputs; // microphones in use, for telling a call
Clock::time_point lastSound{};
std::wstring quieted;
int quietTries = 0;

// The paired AirPods' Bluetooth device, kept for its link (the health checks' "link"): Windows says
// when it changes, as long as something listens.
BluetoothDevice linkDevice{nullptr}; // main thread
winrt::event_token linkToken{};
bool linkPending = false;
std::atomic<uint64_t> linkAddress{0};
std::atomic<int> linkState{-1}; // -1 not known yet, 0 down, 1 up; any thread
// Windows still shows their link up, but it's gone: dropping it found no connection (another device
// took them without this PC letting go; Windows keeps the link "connected" for up to 20 s). Said as
// down to the core until Windows' status next changes, so its count of how long this PC's link has
// been up starts from a real one.
std::atomic<bool> linkDead{false};

// What media.pause paused (each app's ID in the system media controls), for media.play.
std::mutex pausedLock;
std::vector<std::wstring> pausedApps;

bool taking = false;
Clock::time_point takeStarted{};
// The take in progress: the Bluetooth device it linked to (kept while taking), when the link came
// up (ms after the start, -1 if it didn't), one-shots sent, and when their output became active.
BluetoothDevice linking{nullptr};
winrt::event_token linkWatch{};
std::atomic<long long> linkSeenAt{-1}; // when Windows said the link was up (ms after the start); any thread
std::wstring linkHow;                  // how the link step went, for the log
long long linkedAfter = -1;
long long arrivedAfter = -1; // when their broadcast first named this PC during the take (ms after its start)
int shots = 0;
int shotsLost = 0;   // one-shots the driver never got (no filter behind the endpoint, or it said no)
int shotsWaited = 0; // half seconds a one-shot waited because Windows had no stereo output for them just then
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
    heard.flags = status;
    heard.lid = d[8];
    // Who has them: bytes 4 to 6 of the last 16, decrypted with their encryption key.
    if (!encs.empty()) {
        auto plain = decrypt(encs.front(), d.data() + d.size() - 16);
        heard.holder = std::array<uint8_t, 3>{plain[4], plain[5], plain[6]};
        heard.sameHolder = advert && advert->holder == heard.holder ? advert->sameHolder + 1 : 1;
        heard.notMine = ownTail && *heard.holder != *ownTail ? (advert ? advert->notMine : 0) + 1 : 0;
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

std::wstring defaultOutput(ERole role = eMultimedia) {
    winrt::com_ptr<IMMDevice> device;
    if (!sound || FAILED(sound->GetDefaultAudioEndpoint(eRender, role, device.put()))) return L"";
    return idOf(device.get());
}

/** For the hand-off log as well as the native log: what this layer did on its own. */
void note(std::wstring const& text) {
    log(text);
    JsonObject o;
    putText(o, L"text", text);
    say(L"earbuds.note", o);
}

std::wstring textProperty(IPropertyStore* store, PROPERTYKEY const& key) {
    PROPVARIANT value;
    PropVariantInit(&value);
    std::wstring text;
    if (SUCCEEDED(store->GetValue(key, &value)) && value.vt == VT_LPWSTR && value.pwszVal) text = value.pwszVal;
    PropVariantClear(&value);
    return text;
}

/** Whether a sound endpoint is the paired AirPods': the same container, or failing that the same name. */
bool belongsToThem(IMMDevice* device) {
    if (!paired) return false;
    winrt::com_ptr<IPropertyStore> store;
    if (FAILED(device->OpenPropertyStore(STGM_READ, store.put()))) return false;
    bool same = false;
    PROPVARIANT value;
    PropVariantInit(&value);
    if (paired->hasContainer && SUCCEEDED(store->GetValue(PKEY_Device_ContainerId, &value)) && value.vt == VT_CLSID && value.puuid) {
        same = memcmp(value.puuid, &paired->container, sizeof(GUID)) == 0;
    }
    PropVariantClear(&value);
    if (!same) same = !paired->name.empty() && textProperty(store.get(), PKEY_DeviceInterface_FriendlyName) == paired->name;
    return same;
}

/** Their microphone (the hands-free one), refreshed with the outputs. */
winrt::com_ptr<IMMDevice> theirMic;

/** Whether Windows has their stereo output (present, connected or not) just now: it takes it away while it rebuilds it. */
bool stereoThere = false;
/** The ids of all their stereo outputs Windows has just now (sorted): the set changes when Windows rebuilds them. */
std::vector<std::wstring> stereoIds;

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
        if (!belongsToThem(device.get())) continue;
        winrt::com_ptr<IPropertyStore> store;
        if (FAILED(device->OpenPropertyStore(STGM_READ, store.put()))) continue;
        PROPVARIANT value;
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
    stereoThere = !theirs.empty() && theirs.front().first == 0;
    stereoIds.clear();
    for (auto& [rank, device] : theirs) {
        if (rank == 0) stereoIds.push_back(idOf(device.get()));
    }
    std::sort(stereoIds.begin(), stereoIds.end());
    activeOutputs = active;
    // The microphones (any of them: a call may use the PC's own, or theirs), for telling a call; and theirs.
    std::vector<winrt::com_ptr<IAudioSessionManager2>> inputs;
    winrt::com_ptr<IMMDevice> mic;
    winrt::com_ptr<IMMDeviceCollection> captures;
    if (SUCCEEDED(sound->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, captures.put()))) {
        UINT inputCount = 0;
        captures->GetCount(&inputCount);
        for (UINT i = 0; i < inputCount; i++) {
            winrt::com_ptr<IMMDevice> device;
            if (FAILED(captures->Item(i, device.put()))) continue;
            winrt::com_ptr<IAudioSessionManager2> sessions;
            if (SUCCEEDED(device->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr, sessions.put_void()))) inputs.push_back(sessions);
            if (!mic && belongsToThem(device.get())) mic = device;
        }
    }
    activeInputs = inputs;
    theirMic = mic;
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
 * moment before the output shows (0.3 to 1.4 s seen). It must name another device twice in a row:
 * during a call here one broadcast named a phone ("d68f93", the Pixel 10 Pro, 2 Dec 2026) for a
 * moment while the call's sound went on here, and one broadcast isn't enough to count them gone.
 * Any other device, not the same one: when a Mac took them from a phone while Windows still kept a
 * leftover link here, the first broadcast naming the Mac made the PC "here" again for a moment
 * (rig, 13:40:54 on 2 Dec), and core saw them leave a second time. False when it can't say:
 * without their encryption key, or before this PC's own address is known.
 */
bool elsewhere() {
    std::lock_guard<std::mutex> lock(advertLock);
    return advert && advert->holder && ownTail && advert->at >= outputUpSince && *advert->holder != *ownTail && advert->notMine >= 2;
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
/** When another app last made a sound, and since when it has gone on (with no gap longer than [OTHER_HOLD]). */
Clock::time_point lastOther{};
Clock::time_point otherSince{};
// Another app's sound counts only once it has gone on OTHER_FROM, and only until OTHER_HOLD after it
// stops: so how long it reads as playing is how long it played. With the 1.5 s a song's quiet
// moments are held for, the rig's 1 s tone read as 1.53 s, over core's 1.5 s bar, and only the
// take being called off kept a chime from moving them (2 Dec). A media app's counts at once, and is
// held 1.5 s, so a song the person starts comes over quickly.
constexpr long long OTHER_FROM = 500;
constexpr long long OTHER_HOLD = 500;

/** Whether what is playing now is a media app's: a sound of one in the last moment. Read after [playing]. */
bool playingMedia() { return lastMedia != Clock::time_point{} && millisSince(lastMedia) < 1500; }

/**
 * Whether the person's own sound is playing: a session that isn't system sounds, Windows' own
 * chimes or this app, with sound in the last moment (a media app's), or going on a while (another
 * app's). Notes whether that sound is a media app's too.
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
            if (media(program)) {
                lastMedia = lastSound;
            } else {
                if (lastOther == Clock::time_point{} || millisSince(lastOther) > OTHER_HOLD) otherSince = lastSound;
                lastOther = lastSound;
            }
        }
    }
    // A song's quiet moments are still the song.
    bool song = lastMedia != Clock::time_point{} && millisSince(lastMedia) < 1500;
    bool other = lastOther != Clock::time_point{} && millisSince(lastOther) < OTHER_HOLD && millisSince(otherSince) >= OTHER_FROM;
    return song || other;
}

/** The processes with a running session on any of [managers] (system sounds left out). */
std::set<DWORD> runningSessions(std::vector<winrt::com_ptr<IAudioSessionManager2>> const& managers) {
    std::set<DWORD> found;
    for (auto const& manager : managers) {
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
            if (SUCCEEDED(described->GetProcessId(&pid)) && pid != 0) found.insert(pid);
        }
    }
    return found;
}

/**
 * Whether the person is on a call here: one process (not OpenGarden's: this one, the app, or its
 * Media) listening to a microphone and playing sound at once, as a call does whether anyone is
 * talking or not. Chrome and Edge do both in their one audio process, Teams and Zoom in theirs.
 * Listening alone (voice typing, a recorder) isn't a call. Looked at twice a second.
 */
std::wstring caller; // the program a call here is in, while there is one

bool calling() {
    static Clock::time_point lookedAt{};
    static bool was = false;
    if (lookedAt != Clock::time_point{} && millisSince(lookedAt) < 500) return was;
    lookedAt = Clock::now();
    was = false;
    caller.clear();
    auto listening = runningSessions(activeInputs);
    if (listening.empty()) return was;
    auto sounding = runningSessions(activeOutputs);
    DWORD self = GetCurrentProcessId();
    for (DWORD pid : listening) {
        if (pid == self || (appPid && pid == appPid) || !sounding.count(pid)) continue;
        std::wstring program = programOf(pid);
        if (program == L"opengarden-media") continue;
        was = true;
        caller = program;
        break;
    }
    return was;
}

// ---- Their microphone on a call ----
//
// Windows makes the AirPods the sound output when they come, but leaves the microphone as it was:
// a call that brought them here went on with the PC's own microphone (Meet in Chrome, 2 Dec 2026).
// So for a call, their hands-free microphone becomes the default (console and communications),
// once per call (one the person picks during it stays), and the ones before come back after it. What
// to put back is kept in a file, so it comes back even if the app stopped or crashed meanwhile.

std::wstring defaultInput(ERole role) {
    winrt::com_ptr<IMMDevice> device;
    if (!sound || FAILED(sound->GetDefaultAudioEndpoint(eCapture, role, device.put()))) return L"";
    return idOf(device.get());
}

void makeDefaultFor(std::wstring const& id, std::initializer_list<ERole> roles) {
    winrt::com_ptr<IPolicyConfig> policy;
    if (FAILED(CoCreateInstance(__uuidof(CPolicyConfigClient), nullptr, CLSCTX_ALL, __uuidof(IPolicyConfig), policy.put_void()))) return;
    for (ERole role : roles) policy->SetDefaultEndpoint(id.c_str(), role);
}

std::wstring micFile() {
    wchar_t base[MAX_PATH];
    DWORD got = GetEnvironmentVariableW(L"LOCALAPPDATA", base, MAX_PATH);
    if (got == 0 || got >= MAX_PATH) return L"";
    return std::wstring(base) + L"\\OpenGarden\\call-microphone.txt";
}

/** What a call changed: the microphones before it (console, communications), and theirs. Empty if nothing. */
std::vector<std::wstring> readMicFile() {
    std::vector<std::wstring> lines;
    std::wstring path = micFile();
    HANDLE file = path.empty() ? INVALID_HANDLE_VALUE : CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (file == INVALID_HANDLE_VALUE) return lines;
    std::wstring text(4096, L'\0');
    DWORD read = 0;
    ReadFile(file, text.data(), static_cast<DWORD>(text.size() * sizeof(wchar_t)), &read, nullptr);
    CloseHandle(file);
    text.resize(read / sizeof(wchar_t));
    size_t start = 0;
    while (start <= text.size()) {
        size_t end = text.find(L'\n', start);
        if (end == std::wstring::npos) end = text.size();
        lines.push_back(text.substr(start, end - start));
        start = end + 1;
    }
    return lines;
}

/**
 * The PC's own microphone, to go back to after a call when the one from before it was already
 * theirs (Windows makes their hands-free microphone the communications default by itself when it
 * comes up with the call): the first one up that isn't theirs, a microphone before anything else.
 */
std::wstring micToGoBackTo() {
    winrt::com_ptr<IMMDeviceCollection> captures;
    if (!sound || FAILED(sound->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, captures.put()))) return L"";
    UINT count = 0;
    captures->GetCount(&count);
    std::wstring any;
    for (UINT i = 0; i < count; i++) {
        winrt::com_ptr<IMMDevice> device;
        if (FAILED(captures->Item(i, device.put())) || belongsToThem(device.get())) continue;
        winrt::com_ptr<IPropertyStore> store;
        int form = 0;
        if (SUCCEEDED(device->OpenPropertyStore(STGM_READ, store.put()))) {
            PROPVARIANT value;
            PropVariantInit(&value);
            if (SUCCEEDED(store->GetValue(PKEY_AudioEndpoint_FormFactor, &value)) && value.vt == VT_UI4) form = static_cast<int>(value.ulVal);
            PropVariantClear(&value);
        }
        if (form == Microphone) return idOf(device.get());
        if (any.empty()) any = idOf(device.get());
    }
    return any;
}

void writeMicFile(std::wstring const& console, std::wstring const& communications, std::wstring const& theirs) {
    std::wstring path = micFile();
    if (path.empty()) return;
    HANDLE file = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
    if (file == INVALID_HANDLE_VALUE) return;
    std::wstring text = console + L"\n" + communications + L"\n" + theirs;
    DWORD written = 0;
    WriteFile(file, text.data(), static_cast<DWORD>(text.size() * sizeof(wchar_t)), &written, nullptr);
    CloseHandle(file);
}

/** Their microphone is the default for the call in progress (or was, when the app last stopped). */
bool micForCall = false;

/** Only watching (the test rig's copy, beside the app's): never changes the microphone. */
bool observing = false;

/** After a call: the microphones from before it come back, where theirs is still the default. */
void restoreMic() {
    micForCall = false;
    auto lines = readMicFile();
    std::wstring path = micFile();
    if (!path.empty()) DeleteFileW(path.c_str());
    if (lines.size() < 3) return;
    std::wstring const& theirs = lines[2];
    // A file from before this was fixed may have kept theirs as the one to go back to.
    std::wstring console = lines[0] == theirs ? micToGoBackTo() : lines[0];
    std::wstring communications = lines[1] == theirs ? micToGoBackTo() : lines[1];
    bool restored = false;
    if (!console.empty() && defaultInput(eConsole) == theirs) {
        makeDefaultFor(console, {eConsole, eMultimedia});
        restored = true;
    }
    if (!communications.empty() && defaultInput(eCommunications) == theirs) {
        makeDefaultFor(communications, {eCommunications});
        restored = true;
    }
    if (restored) note(L"the call ended: the microphone from before it is the default again");
}

/** Twice a second: a call with them here makes their microphone the default; its end puts the old one back. */
bool oneShot(IMMDevice* output, ULONG what);

/**
 * Their hands-free microphone while it isn't up (Windows lists it, unplugged, until their
 * hands-free link is): what the one-shot connect goes to, to bring it up for a call.
 */
winrt::com_ptr<IMMDevice> theirSleepingMic() {
    winrt::com_ptr<IMMDeviceCollection> captures;
    if (!sound || FAILED(sound->EnumAudioEndpoints(eCapture, DEVICE_STATE_UNPLUGGED, captures.put()))) return nullptr;
    UINT count = 0;
    captures->GetCount(&count);
    for (UINT i = 0; i < count; i++) {
        winrt::com_ptr<IMMDevice> device;
        if (SUCCEEDED(captures->Item(i, device.put())) && belongsToThem(device.get())) return device;
    }
    return nullptr;
}

/** Whether their hands-free microphone is up (their hands-free link is), as Windows says now. */
bool theirMicUp() {
    winrt::com_ptr<IMMDeviceCollection> captures;
    if (!sound || FAILED(sound->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, captures.put()))) return false;
    UINT count = 0;
    captures->GetCount(&count);
    for (UINT i = 0; i < count; i++) {
        winrt::com_ptr<IMMDevice> device;
        if (SUCCEEDED(captures->Item(i, device.put())) && belongsToThem(device.get())) return true;
    }
    return false;
}

/** Their output for a call: their hands-free one if it is up, else their stereo one; empty if neither. */
std::wstring theirCallOutput() {
    std::wstring stereo;
    for (auto const& output : theirOutputs) {
        if (stateOf(output.get()) != DEVICE_STATE_ACTIVE) continue;
        winrt::com_ptr<IPropertyStore> store;
        int form = 0;
        if (SUCCEEDED(output->OpenPropertyStore(STGM_READ, store.put()))) {
            PROPVARIANT value;
            PropVariantInit(&value);
            if (SUCCEEDED(store->GetValue(PKEY_AudioEndpoint_FormFactor, &value)) && value.vt == VT_UI4) form = static_cast<int>(value.ulVal);
            PropVariantClear(&value);
        }
        if (form == Headset) return idOf(output.get());
        if (stereo.empty()) stereo = idOf(output.get());
    }
    return stereo;
}

bool callOutputSet = false;          // this call's communications output is theirs (or was looked to)
int micShots = 0;                    // one-shots sent to bring their hands-free microphone up, this call
Clock::time_point lastMicShot{};

/**
 * A call here with them here: their output becomes the communications output (a take makes them
 * the default only for media and the console), and their hands-free microphone the default; if
 * that microphone isn't up (a take brings their stereo audio only, and on the rig, 2 Dec, a call
 * went on with the PC's own microphone throughout), the one-shot connect goes to it, every 6 s,
 * three times at most. When the call ends, the microphone from before comes back.
 */
void followCall(bool call, bool isHere) {
    if (call && isHere) {
        if (!callOutputSet) {
            std::wstring out = theirCallOutput();
            if (!out.empty()) {
                callOutputSet = true;
                if (defaultOutput(eCommunications) != out) {
                    makeDefaultFor(out, {eCommunications});
                    note(L"a call: their output is the communications output now");
                }
            }
        }
        if (!micForCall) {
            if (!theirMic && millisSince(lastMicShot) >= 1000) refreshOutputs();
            if (theirMic) {
                micForCall = true;
                std::wstring theirs = idOf(theirMic.get());
                std::wstring console = defaultInput(eConsole);
                std::wstring communications = defaultInput(eCommunications);
                // Already theirs (Windows switched it as their hands-free microphone came up with
                // the call, on the rig at 15:26 on 2 Dec): what goes back after is the PC's own.
                if (console == theirs) console = micToGoBackTo();
                if (communications == theirs) communications = micToGoBackTo();
                writeMicFile(console, communications, theirs);
                makeDefaultFor(theirs, {eConsole, eMultimedia, eCommunications});
                note(L"a call: their microphone is the default now");
                // Their hands-free output came up with it: the call's sound goes there.
                callOutputSet = false;
            } else if (micShots < 3 && (lastMicShot == Clock::time_point{} || millisSince(lastMicShot) >= 6000)) {
                lastMicShot = Clock::now();
                micShots++;
                auto sleeping = theirSleepingMic();
                bool sent = sleeping && oneShot(sleeping.get(), KSPROPERTY_ONESHOT_RECONNECT);
                note(sleeping ? (sent ? L"a call: asking for their hands-free microphone (one-shot " + std::to_wstring(micShots) + L")"
                                      : L"a call: their hands-free microphone didn't take the one-shot")
                              : L"a call: Windows lists no hands-free microphone of theirs");
            }
        }
    } else if (!call) {
        callOutputSet = false;
        micShots = 0;
        lastMicShot = {};
        if (micForCall) restoreMic();
    }
}

/** Whether the default output is theirs. Looked at twice a second. */
bool outputTheirs() {
    static Clock::time_point lookedAt{};
    static bool was = false;
    if (lookedAt != Clock::time_point{} && millisSince(lookedAt) < 500) return was;
    lookedAt = Clock::now();
    std::wstring out = defaultOutput();
    was = !out.empty() && isTheirs(out);
    return was;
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

/** The default output before hand-off made theirs the default (another device's, never theirs), to go back to when they leave. */
std::wstring outputBefore;

/**
 * The output to go back to when they leave: the one from before they came; failing that (the app
 * started with them already here, as on the rig at 12:51 on 2 Dec, when the output stayed theirs
 * 19 s after they left), another output that is up, speakers first.
 */
std::wstring outputToGoBackTo() {
    if (!sound) return L"";
    if (!outputBefore.empty()) {
        winrt::com_ptr<IMMDevice> before;
        if (SUCCEEDED(sound->GetDevice(outputBefore.c_str(), before.put())) && stateOf(before.get()) == DEVICE_STATE_ACTIVE) return outputBefore;
    }
    winrt::com_ptr<IMMDeviceCollection> all;
    if (FAILED(sound->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, all.put()))) return L"";
    UINT count = 0;
    all->GetCount(&count);
    std::wstring any;
    for (UINT i = 0; i < count; i++) {
        winrt::com_ptr<IMMDevice> device;
        if (FAILED(all->Item(i, device.put())) || belongsToThem(device.get())) continue;
        std::wstring id = idOf(device.get());
        winrt::com_ptr<IPropertyStore> store;
        int form = 0;
        if (SUCCEEDED(device->OpenPropertyStore(STGM_READ, store.put()))) {
            PROPVARIANT value;
            PropVariantInit(&value);
            if (SUCCEEDED(store->GetValue(PKEY_AudioEndpoint_FormFactor, &value)) && value.vt == VT_UI4) form = static_cast<int>(value.ulVal);
            PropVariantClear(&value);
        }
        if (form == Speakers) return id;
        if (any.empty()) any = id;
    }
    return any;
}

void makeDefault(std::wstring const& id) {
    std::wstring now = defaultOutput();
    if (!now.empty() && now != id && !isTheirs(now)) outputBefore = now;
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
// So on 14 to 17 Nov a take from a busy device took 11 to 13 s; the link can come late, though
// (10.9 s once, the phone playing to them), and the audio's wait after it still has to pass. A take
// that has its link goes on until LINKED_FOR after it, to TAKE_MOST at most (the core allows a PC
// 42 s); let go before that, and the AirPods are free and a Mac takes them (seen 7 s later, with
// OpenGarden not running on it). On 2 Dec 2026 two takes linked within a second still had no sound
// at 14 s (the health check's repair brought it at 33 and 36 s): see below for why.
//
// What the repair does that the take didn't (the test rig, 2 Dec 2026): a take whose 10 one-shots,
// 1.5 s apart, got nothing in 22 s, while the health check's one connect, 4 s later, brought the
// sound 6 s after it was sent. During the take Windows took their stereo output away ("notpresent",
// 11 s in) and made it again: a connect makes Windows rebuild their sound endpoints, and a one-shot
// sent at an endpoint that is gone, or through a handle from before it was rebuilt, never reaches
// the driver. The repair looks the endpoints up afresh, sends one, and leaves it time. So each
// one-shot now looks them up afresh first, goes only to their stereo output while it is there
// (waiting while Windows rebuilds it), and the next waits SHOT_EVERY: a single one took 5 to 7 s to
// land each time it worked. The take's story says how many never reached the driver.
//
// What really sets the time on this PC (the rig, 2 Dec 2026, blocks F, F2 and H): its AirPods sound
// goes through AMD's Bluetooth audio offload. 9 to 15 s after every link Windows takes their
// classic stereo endpoint away and makes an "AMD Bluetooth Render Audio Device" one for them (the
// same container), and it connected that one itself 20.0 to 20.9 s later, every time: with no
// one-shot at all, with one, or with one every 3 s to their stereo output. But once their
// hands-free link had been up with this PC (a call here first brought it up), Windows connected
// their stereo output at the swap, 0.1 to 0.4 s after it, and brought hands-free back with it on
// every connect after (sound 9 to 21 s into the take, 19 takes in a row); that lasted through their
// hands-free link alone being dropped and through the AirPods going into their case. A reboot is
// untested. So at the swap, if their hands-free microphone isn't up, the one-shot connect goes to
// it (HFP_AT_SWAP): the first take was 14.8 s with it, and their sound stayed stereo. Otherwise the
// take holds the link until the swap, then holds nothing and sends nothing, and waits; one backstop
// one-shot goes BACKSTOP after the swap if their output still isn't there. A PC without the
// offload has no swap: there, one-shots go from SHOT_FROM after the link, every SHOT_EVERY, as they
// did before (Sound settings' Connect is what reaches it). A take with its link goes on until
// LINKED_FOR after it, TAKE_MOST at most; the core allows a PC 42 s.
constexpr long long TAKE_FOR = 14000;
constexpr long long LINKED_FOR = 38000;
constexpr long long TAKE_MOST = 40000;
constexpr long long LINK_FOR = 4000;
constexpr long long HOLD_EVERY = 2000;
constexpr long long SHOT_FROM = 16000;
constexpr long long SHOT_EVERY = 6000;
constexpr long long BACKSTOP = 22000;
// Once their broadcast names this PC, Windows brings their sound up 25 to 35 s later, however late in
// the take that is: when they moved only 13 to 18 s in (a leftover link waiting out its 20 s, or a
// first link they dropped), the sound came 41 to 44 s in, just after the take gave up (rig, 2 Dec).
// So a take goes on until ARRIVED_FOR after they arrived, if that is later, TAKE_LONGEST at most.
constexpr long long ARRIVED_FOR = 38000;
constexpr long long TAKE_LONGEST = 60000;
long long swapAfter = -1;     // when Windows made their stereo output again, ms after the start of the take (-1: not yet)
std::vector<std::wstring> stereoAtLink; // their stereo outputs when the link came up (the set, sorted)
Clock::time_point lastLook{}; // when the take last looked for the swap
bool backstopSent = false;
Clock::time_point linkDownSince{}; // while a take's link is down after it was up
int relinks = 0;                   // times a take linked again after its link dropped
long long firstShotAt = 0; // ms after the start of the take
Clock::time_point lastHold{};

// For the test rig only: %LOCALAPPDATA%\OpenGarden\rig.json may set, for each take, how far apart
// its one-shots go ("shotEvery", ms; 0 or less: just one), how long after the link the first one
// goes ("shotFrom", ms), how often the link is held with a service query once it is up ("holdEvery",
// ms; 0: not at all once it is up; -1: every 2 s until the first one-shot, then not at all), the
// longest a take may go on ("takeMost", ms, up to 60 s; the core gives up on it at 26 s, but a late
// success still reaches it), and whether the take lets go of its own Bluetooth device object at
// the first one-shot, as a finished take does before the health check's connect ("release": true), and
// whether the take queries through the app's long-lived device rather than one of its own ("queryVia": "watch") and how long after the link the take goes on ("linkedFor", ms),
// so these can be compared without a new build. Nothing else is read from it.
long long shotEvery = SHOT_EVERY;
long long shotFrom = SHOT_FROM;
long long holdEvery = HOLD_EVERY;
bool holdUntilShot = false;
long long takeMost = TAKE_MOST;
bool releaseAtShot = false;
bool queryViaWatch = false; // the take queries through the app's long-lived device, not one of its own
// What brings their hands-free link up at the swap (see above): "shot", built in, the one-shot connect
// to their hands-free microphone if it isn't up; the rig's rig.json "hfpAtSwap" may set "off", or
// "call", a silent call (the communications output and microphone running) through the take, as
// the rig's call does.
std::wstring hfpAtSwap;
long long linkedFor = LINKED_FOR;
bool singleShot = false;
std::wstring rigNote; // what the rig set, at the start of the take's story

std::wstring secondsText(long long ms);
std::wstring dropLinkNow(uint64_t address);

void readRig() {
    shotEvery = SHOT_EVERY;
    shotFrom = SHOT_FROM;
    holdEvery = HOLD_EVERY;
    holdUntilShot = false;
    takeMost = TAKE_MOST;
    releaseAtShot = false;
    queryViaWatch = false;
    hfpAtSwap = L"shot";
    linkedFor = LINKED_FOR;
    singleShot = false;
    rigNote.clear();
    wchar_t base[MAX_PATH];
    DWORD got = GetEnvironmentVariableW(L"LOCALAPPDATA", base, MAX_PATH);
    if (got == 0 || got >= MAX_PATH) return;
    HANDLE file = CreateFileW((std::wstring(base) + L"\\OpenGarden\\rig.json").c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (file == INVALID_HANDLE_VALUE) return;
    std::string bytes(4096, '\0');
    DWORD read = 0;
    ReadFile(file, bytes.data(), static_cast<DWORD>(bytes.size()), &read, nullptr);
    CloseHandle(file);
    bytes.resize(read);
    JsonObject rig;
    if (!JsonObject::TryParse(winrt::to_hstring(bytes), rig) || !rig) return;
    bool set = false;
    if (rig.HasKey(L"takeMost")) {
        takeMost = std::clamp(static_cast<long long>(number(rig, L"takeMost")), TAKE_FOR, 60000LL);
        set = true;
    }
    if (rig.HasKey(L"queryVia")) {
        queryViaWatch = text(rig, L"queryVia") == L"watch";
        set = true;
    }
    if (rig.HasKey(L"hfpAtSwap")) {
        auto value = rig.GetNamedValue(L"hfpAtSwap");
        if (value.ValueType() == winrt::Windows::Data::Json::JsonValueType::String) hfpAtSwap = std::wstring(value.GetString());
        else if (value.ValueType() == winrt::Windows::Data::Json::JsonValueType::Boolean) hfpAtSwap = value.GetBoolean() ? L"shot" : L"off";
        if (hfpAtSwap != L"shot" && hfpAtSwap != L"call") hfpAtSwap = L"off";
        set = true;
    }
    if (rig.HasKey(L"release")) {
        releaseAtShot = flag(rig, L"release");
        set = true;
    }
    if (rig.HasKey(L"shotEvery")) {
        double every = number(rig, L"shotEvery");
        if (every <= 0) singleShot = true;
        else shotEvery = std::clamp(static_cast<long long>(every), 500LL, 20000LL);
        set = true;
    }
    if (rig.HasKey(L"linkedFor")) {
        linkedFor = std::clamp(static_cast<long long>(number(rig, L"linkedFor")), 5000LL, takeMost);
        set = true;
    }
    if (rig.HasKey(L"shotFrom")) {
        shotFrom = std::clamp(static_cast<long long>(number(rig, L"shotFrom")), 0LL, takeMost);
        set = true;
    }
    if (rig.HasKey(L"holdEvery")) {
        double every = number(rig, L"holdEvery");
        holdUntilShot = every < 0;
        holdEvery = every < 0 ? HOLD_EVERY : every == 0 ? 0 : std::clamp(static_cast<long long>(every), 500LL, 20000LL);
        set = true;
    }
    if (set) {
        rigNote = L"rig: " + (singleShot ? std::wstring(L"one one-shot") : L"a one-shot every " + secondsText(shotEvery)) + L" from " + secondsText(shotFrom) +
                  L", the link held " + (holdUntilShot ? std::wstring(L"until the first one-shot") : holdEvery > 0 ? L"every " + secondsText(holdEvery) : std::wstring(L"only until it is up")) + L", until " + secondsText(linkedFor) +
                  L" after the link (" + secondsText(takeMost) + L" at most)" + (releaseAtShot ? std::wstring(L", the take's own device let go at the first one-shot") : std::wstring()) +
                  (queryViaWatch ? std::wstring(L", queried through the app's long-lived device") : std::wstring()) +
                  (hfpAtSwap == L"shot" ? std::wstring() : L", hands-free at the swap: " + hfpAtSwap) + L"; ";
    }
}

std::wstring secondsText(long long ms) {
    wchar_t text[32];
    swprintf_s(text, L"%.1f s", ms / 1000.0);
    return text;
}

/** What happened, for the hand-off log: which stage the take got to, and how long each took. */
std::wstring takeStory() {
    std::wstring link = linkedAfter >= 0 ? L"linked in " + secondsText(linkedAfter) : L"no Bluetooth link to them";
    if (!linkHow.empty()) link += L" (" + linkHow + L")";
    if (relinks > 0) link += L", linked again " + std::to_wstring(relinks) + (relinks == 1 ? L" time" : L" times") + L" after it dropped";
    if (arrivedAfter >= 0) link += L", their broadcast named this PC at " + secondsText(arrivedAfter);
    if (swapAfter >= 0) link += L", Windows made their output again at " + secondsText(swapAfter);
    std::wstring story = rigNote + link + L", " + std::to_wstring(shots) + (shots == 1 ? L" one-shot" : L" one-shots");
    if (shotsLost > 0) story += L" (" + std::to_wstring(shotsLost) + L" didn't reach the driver)";
    if (shotsWaited > 0) story += L", waited " + secondsText(shotsWaited * 500LL) + L" for Windows to make their stereo output again";
    return story;
}

std::atomic<bool> fakeCallStop{false};
std::thread& fakeCall = *new std::thread(); // never destroyed: an exit during such a take ends the process cleanly

/**
 * For the rig only ("hfpAtSwap": "call"): the default communications output and microphone
 * running, as a call keeps them, on a thread of its own until stopped. The output plays silence;
 * what the microphone hears is thrown away at once (never kept or sent). This process's own
 * sessions aren't counted as a call here.
 */
void startFakeCall() {
    if (fakeCall.joinable()) return;
    fakeCallStop = false;
    fakeCall = std::thread([] {
        if (FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) return;
        {
            winrt::com_ptr<IMMDeviceEnumerator> devices;
            if (SUCCEEDED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), devices.put_void()))) {
                auto open = [&](EDataFlow flow) {
                    winrt::com_ptr<IAudioClient> client;
                    winrt::com_ptr<IMMDevice> device;
                    if (FAILED(devices->GetDefaultAudioEndpoint(flow, eCommunications, device.put()))) return client;
                    if (FAILED(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void()))) return client;
                    WAVEFORMATEX* format = nullptr;
                    if (FAILED(client->GetMixFormat(&format))) return winrt::com_ptr<IAudioClient>{};
                    HRESULT made = client->Initialize(AUDCLNT_SHAREMODE_SHARED, 0, 10000000, 0, format, nullptr);
                    CoTaskMemFree(format);
                    return SUCCEEDED(made) ? client : winrt::com_ptr<IAudioClient>{};
                };
                auto output = open(eRender);
                auto input = open(eCapture);
                winrt::com_ptr<IAudioRenderClient> render;
                winrt::com_ptr<IAudioCaptureClient> capture;
                UINT32 size = 0;
                if (output && SUCCEEDED(output->GetService(__uuidof(IAudioRenderClient), render.put_void()))) {
                    output->GetBufferSize(&size);
                    output->Start();
                }
                if (input && SUCCEEDED(input->GetService(__uuidof(IAudioCaptureClient), capture.put_void()))) input->Start();
                while (!fakeCallStop) {
                    if (render) {
                        UINT32 padding = 0;
                        output->GetCurrentPadding(&padding);
                        BYTE* data = nullptr;
                        if (size > padding && SUCCEEDED(render->GetBuffer(size - padding, &data))) render->ReleaseBuffer(size - padding, AUDCLNT_BUFFERFLAGS_SILENT);
                    }
                    if (capture) {
                        UINT32 packet = 0;
                        capture->GetNextPacketSize(&packet);
                        while (packet > 0) {
                            BYTE* data = nullptr;
                            UINT32 frames = 0;
                            DWORD flags = 0;
                            if (FAILED(capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr))) break;
                            capture->ReleaseBuffer(frames);
                            capture->GetNextPacketSize(&packet);
                        }
                    }
                    Sleep(50);
                }
                if (render) output->Stop();
                if (capture) input->Stop();
            }
        }
        CoUninitialize();
    });
}

void stopFakeCall() {
    if (!fakeCall.joinable()) return;
    fakeCallStop = true;
    fakeCall.join();
}

/** The take is over: [calledOff], it was called off before it began (not a failure: the sound it was for had stopped). */
void finishTake(bool ok, std::wstring const& why, bool calledOff = false) {
    taking = false;
    if (fakeCall.joinable()) {
        stopFakeCall();
        note(L"take: the silent call for hands-free ended (rig)");
    }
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
    if (calledOff) putFlag(o, L"calledOff", true);
    say(L"earbuds.took", o);
}

/**
 * One one-shot connect, at their stereo output as it is now: the endpoints are looked up afresh
 * first (Windows rebuilds them while it connects), and nothing is sent while there is none. Says
 * whether one went.
 */
bool shoot() {
    refreshOutputs();
    if (!stereoThere) {
        // Looked at again in half a second.
        shotsWaited++;
        lastShot = Clock::now() - std::chrono::milliseconds(std::max(0LL, shotEvery - 500));
        return false;
    }
    shots++;
    lastShot = Clock::now();
    if (!oneShot(theirOutputs.front().get(), KSPROPERTY_ONESHOT_RECONNECT)) shotsLost++;
    return true;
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
        firstShotAt = linkedAfter + shotFrom;
    }
    // A link that dropped before the sound came (seen on the rig: they came, then the link went 4 s
    // later with nothing holding it): linked again, held as at the start, and the swap waited for
    // anew. Only once it has been down a moment, as Windows may flicker it.
    if (linkedAfter >= 0 && linkState == 0 && !outputUp()) {
        if (linkDownSince == Clock::time_point{}) linkDownSince = Clock::now();
        if (millisSince(linkDownSince) >= 1000 && swapAfter != -2) {
            relinks++;
            swapAfter = -2; // waiting for the link again
            backstopSent = false;
            stereoAtLink.clear();
            lastHold = {};
        }
    } else {
        linkDownSince = {};
        if (swapAfter == -2 && linkState == 1) {
            swapAfter = -1;
            firstShotAt = millisSince(takeStarted) + shotFrom; // on a PC without the swap, one-shots from the new link
        }
    }
    // The swap: their stereo output made again (on this PC, moved to AMD's Bluetooth audio offload).
    if (linkedAfter >= 0 && swapAfter == -1 && millisSince(lastLook) >= 500) {
        lastLook = Clock::now();
        refreshOutputs();
        // One that was there at the link taken away (the classic one, on this PC; the new one may
        // already be listed, unplugged, from before). One coming back, as Windows does a while after
        // another device took them, isn't the swap (seen on the rig: a take that began 12 s after a
        // Mac took them).
        if (stereoAtLink.empty()) {
            stereoAtLink = stereoIds;
        } else if (std::any_of(stereoAtLink.begin(), stereoAtLink.end(),
                               [](std::wstring const& id) { return std::find(stereoIds.begin(), stereoIds.end(), id) == stereoIds.end(); })) {
            swapAfter = millisSince(takeStarted);
            // Their hands-free link brought up, so Windows connects their stereo output now, not 20 s on.
            if (hfpAtSwap == L"shot" && !theirMicUp()) {
                auto mic = theirSleepingMic();
                bool sent = mic && oneShot(mic.get(), KSPROPERTY_ONESHOT_RECONNECT);
                note(mic ? (sent ? L"take: the one-shot to their hands-free microphone at the swap" : L"take: their hands-free microphone didn't take the one-shot at the swap")
                         : L"take: no hands-free microphone of theirs listed at the swap");
            }
        }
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
            bool swapped = swapAfter >= 0;
            bool relinking = swapAfter == -2;
            long long since = millisSince(takeStarted);
            if (swapped) {
                // Windows connects them itself at the swap with their hands-free link up, else about 20 s
                // after it: one backstop, if it hasn't by then.
                if (!backstopSent && since >= swapAfter + BACKSTOP && millisSince(lastShot) >= 500) backstopSent = shoot();
            } else if (!relinking && since >= firstShotAt && millisSince(lastShot) >= shotEvery && !(singleShot && shots > 0)) {
                shoot();
            }
            // Held until the link is up, then as the rig says (the built-in value holds it all along).
            if (releaseAtShot && shots > 0 && linking) {
                try {
                    linking.ConnectionStatusChanged(linkWatch);
                } catch (...) {
                }
                linking = nullptr; // holds stop with it
            }
            // Held until the swap (after it they keep the link themselves), or as the rig says.
            bool holding = linkedAfter < 0 || relinking || (!swapped && (holdUntilShot ? shots == 0 : holdEvery > 0));
            if (holding && millisSince(lastHold) >= (holdEvery > 0 ? holdEvery : HOLD_EVERY)) holdLink();
        }
    }
    if (arrivedAfter < 0) {
        std::lock_guard<std::mutex> lock(advertLock);
        if (advert && advert->holder && ownTail && *advert->holder == *ownTail && advert->at >= takeStarted) arrivedAfter = millisSince(takeStarted);
    }
    long long deadline = linkedAfter < 0 ? TAKE_FOR : std::clamp(linkedAfter + linkedFor, TAKE_FOR, takeMost);
    if (arrivedAfter >= 0) deadline = std::max(deadline, std::min(arrivedAfter + ARRIVED_FOR, TAKE_LONGEST));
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
    // No one-shot before SHOT_FROM after the link (and none at all if Windows makes their output
    // again first, but a backstop BACKSTOP after that): until then, only hold it.
    firstShotAt = (linkedAfter >= 0 ? linkedAfter : millisSince(takeStarted)) + shotFrom;
    lastShot = {};
    lastHold = Clock::now();
    refreshOutputs();
    stereoAtLink = stereoIds;
    waitForOutput();
}

void take() {
    if (taking) return;
    readRig();
    // What was playing before they came, to go back to when they leave (Windows usually switches to them by itself).
    if (std::wstring now = defaultOutput(); !now.empty() && !isTheirs(now)) outputBefore = now;
    takeStarted = Clock::now();
    linkedAfter = -1;
    arrivedAfter = -1;
    linkSeenAt = -1;
    linkHow.clear();
    shots = 0;
    shotsLost = 0;
    shotsWaited = 0;
    swapAfter = -1;
    stereoAtLink.clear();
    lastLook = {};
    backstopSent = false;
    linkDownSince = {};
    relinks = 0;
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
    if (hfpAtSwap == L"call") {
        startFakeCall();
        note(L"take: a silent call for hands-free, through the take (rig)");
    }
    if (here()) {
        // Already connected here: only the output to choose.
        linkedAfter = 0;
        waitForOutput();
        return;
    }
    // A leftover link: Windows still has them linked, with their output up, after another device took
    // them. A take on it waits for them to move by themselves (8 and 13 s on the rig, 2 Dec, with or
    // without one-shots), and Windows connects their sound 35 s after that: too late. So it is
    // dropped first, and the take links afresh, as any other.
    bool leftover = linkState == 1 && outputUp() && elsewhere();
    uint64_t address = paired->address;
    // For the rig: the take may query through the app's long-lived device instead of one of its own.
    BluetoothDevice shared = queryViaWatch && linkAddress == address ? linkDevice : BluetoothDevice{nullptr};
    background([address, shared, leftover] {
        using winrt::Windows::Foundation::AsyncStatus;
        BluetoothDevice device{nullptr};
        winrt::event_token watch{};
        bool up = false;
        std::wstring how;
        std::wstring before; // what was done about a leftover link, for the story
        try {
            device = shared ? shared : BluetoothDevice::FromBluetoothAddressAsync(address).get();
            if (!device) {
                how = L"Windows doesn't know them";
            } else {
                if (leftover) {
                    auto start = Clock::now();
                    std::wstring wrong = dropLinkNow(address);
                    // Gone in about 0.2 s on the rig; the query waits for it, 2 s at most.
                    while (wrong.empty() && device.ConnectionStatus() == BluetoothConnectionStatus::Connected && millisSince(start) < 2000) Sleep(20);
                    before = wrong.empty() ? L"began on a leftover link: dropped it first (" + secondsText(millisSince(start)) + L")"
                                           : L"began on a leftover link, not dropped: " + wrong;
                }
                // Listening for the link, from before asking for it: it says the moment it is up,
                // and without a listener Windows may not keep ConnectionStatus current.
                watch = device.ConnectionStatusChanged([](BluetoothDevice const& changed, auto const&) {
                    if (changed.ConnectionStatus() != BluetoothConnectionStatus::Connected) return;
                    long long none = -1;
                    linkSeenAt.compare_exchange_strong(none, millisSince(takeStarted));
                });
                // A link Windows still shows may be a leftover while another device has them (seen on
                // the rig: 12 s after a Mac took them): the query runs anyway, as it is what brings them.
                bool already = device.ConnectionStatus() == BluetoothConnectionStatus::Connected;
                {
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
                    if (already) how = L"already linked, " + how;
                }
                if (!before.empty()) how = before + L"; " + how;
            }
        } catch (winrt::hresult_error const& e) {
            how = L"error " + std::wstring(e.message());
        } catch (...) {
            how = L"error";
        }
        post([device, watch, up, how] { afterLink(device, watch, up, how); });
    });
}

/** The one-shot disconnect at each of their outputs that is up, looked up afresh. */
void disconnectOutputs() {
    refreshOutputs();
    for (auto const& output : theirOutputs) {
        if (stateOf(output.get()) == DEVICE_STATE_ACTIVE) oneShot(output.get(), KSPROPERTY_ONESHOT_DISCONNECT);
    }
}

/**
 * Every default output that is theirs (for media, the console, and calls: Windows makes them the
 * communications output too, and that one was left on them after a send-away on the rig, 2 Dec)
 * goes back to the output from before them. Says whether one did.
 */
bool outputsBack() {
    std::vector<ERole> theirs;
    for (ERole role : {eConsole, eMultimedia, eCommunications}) {
        if (isTheirs(defaultOutput(role))) theirs.push_back(role);
    }
    if (theirs.empty()) return false;
    std::wstring back = outputToGoBackTo();
    if (back.empty()) return false;
    winrt::com_ptr<IPolicyConfig> policy;
    if (FAILED(CoCreateInstance(__uuidof(CPolicyConfigClient), nullptr, CLSCTX_ALL, __uuidof(IPolicyConfig), policy.put_void()))) return false;
    for (ERole role : theirs) policy->SetDefaultEndpoint(back.c_str(), role);
    return true;
}

/**
 * Drops the Bluetooth link to them, every profile with it, as Settings' Disconnect does. The
 * audio driver's one-shot disconnect alone left the link and their stereo audio up on this PC (a
 * send-away on the rig, 2 Dec: both still up 30 s later). On a background thread; says how it went.
 */
/** The drop itself, on the calling thread: empty if it went through, else what went wrong. */
std::wstring dropLinkNow(uint64_t address) {
    BLUETOOTH_FIND_RADIO_PARAMS params{sizeof(BLUETOOTH_FIND_RADIO_PARAMS)};
    HANDLE radio = nullptr;
    HBLUETOOTH_RADIO_FIND find = BluetoothFindFirstRadio(&params, &radio);
    if (!find) return L"no Bluetooth radio to drop it with";
    BluetoothFindRadioClose(find);
    BTH_ADDR target = address;
    DWORD returned = 0;
    std::wstring wrong;
    if (!DeviceIoControl(radio, IOCTL_BTH_DISCONNECT_DEVICE, &target, sizeof(target), nullptr, 0, &returned, nullptr)) {
        DWORD error = GetLastError();
        if (error == ERROR_DEVICE_NOT_CONNECTED) linkDead = true;
        wrong = L"Windows refused (error " + std::to_wstring(error) + L")";
    }
    CloseHandle(radio);
    return wrong;
}

void dropLink(uint64_t address, std::wstring const& why) {
    background([address, why] {
        std::wstring wrong = dropLinkNow(address);
        std::wstring how = why + (wrong.empty() ? L"their Bluetooth link dropped" : L"their Bluetooth link not dropped: " + wrong);
        post([how] { note(how); });
    });
}

/**
 * Lets them go: the one-shot disconnect at each of their outputs that is up, looked up afresh (a
 * connect a moment ago makes new endpoints, and one sent through an old handle never reached them:
 * on the rig the PC kept the link and the output 18 s after letting go). Then every default output
 * that is still theirs goes back to the one from before they came, as on a Mac, so nothing plays
 * into an output that is leaving; and 1.5 s later, if the link is still up, it is dropped.
 */
void release() {
    disconnectOutputs();
    if (outputsBack()) note(L"let go: the output from before them is the default again");
    // The link, once the audio has had a moment to go by itself.
    if (paired) {
        uint64_t address = paired->address;
        after(1500, [address] {
            if (!taking && linkState == 1 && paired && paired->address == address) dropLink(address, L"let go: ");
        });
    }
}

// ---- Their link, and putting right ----

/** Main thread. Keeps one Bluetooth device for the paired AirPods, listening for their link to come and go. */
void watchLink() {
    uint64_t address = paired ? paired->address : 0;
    if (address == linkAddress && (linkDevice || linkPending || !address)) return;
    if (linkDevice) {
        try {
            linkDevice.ConnectionStatusChanged(linkToken);
        } catch (...) {
        }
        linkDevice = nullptr;
    }
    linkAddress = address;
    linkState = -1;
    if (!address) return;
    linkPending = true;
    background([address] {
        BluetoothDevice device{nullptr};
        winrt::event_token token{};
        try {
            device = BluetoothDevice::FromBluetoothAddressAsync(address).get();
            if (device) {
                token = device.ConnectionStatusChanged([address](BluetoothDevice const& changed, auto const&) {
                    if (linkAddress == address) {
                        linkState = changed.ConnectionStatus() == BluetoothConnectionStatus::Connected ? 1 : 0;
                        linkDead = false;
                    }
                });
                if (linkAddress == address) linkState = device.ConnectionStatus() == BluetoothConnectionStatus::Connected ? 1 : 0;
            }
        } catch (...) {
        }
        post([device, token, address] {
            linkPending = false;
            if (!device) return; // tried again with the next look for them
            if (linkAddress != address) {
                try {
                    device.ConnectionStatusChanged(token);
                } catch (...) {
                }
                return;
            }
            linkDevice = device;
            linkToken = token;
        });
    });
}

/** Brings their link up, or keeps it up: an uncached service query, answered or not. */
void raiseLink() {
    if (!linkDevice) return;
    try {
        linkDevice.GetRfcommServicesAsync(BluetoothCacheMode::Uncached);
    } catch (...) {
    }
}

/** What hand-off's health check asks for, once a gap has lasted a few seconds (see the header). */
void repair(std::wstring const& what) {
    if (taking || !paired) return;
    refreshOutputs();
    if (theirOutputs.empty()) return;
    auto const& front = theirOutputs.front();
    bool active = stateOf(front.get()) == DEVICE_STATE_ACTIVE;
    if (what == L"audio" && !active) {
        // Windows ignores the connect for a while after a fresh link; the check asks again later.
        bool linked = linkState == 1;
        if (!linked) raiseLink();
        shoot();
        log(std::wstring(L"hand-off's check: connecting their sound") + (linked ? L"" : L", bringing the link up first"));
    } else if (what == L"route" && active) {
        std::wstring id = idOf(front.get());
        if (defaultOutput() != id) {
            makeDefault(id);
            log(L"hand-off's check: making them the sound output");
        }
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
            watchLink();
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

// ---- Presses ----

// When the person last pressed something on this PC (GetTickCount64; 0: not since starting): a
// click of any mouse button, a key, a media key. Moving the pointer and scrolling aren't presses:
// a video that plays when the pointer rests on it (YouTube's previews) isn't the person pressing
// play, and mustn't take the earbuds from a device that is playing (a Mac did, 3 Dec).
std::atomic<ULONGLONG> pressedAt{0};
// Windows lets this window see presses made anywhere (raw input, "input sink"): no hook, no permission.
bool pressesWatched = false;

void watchPresses() {
    if (pressesWatched) return;
    RAWINPUTDEVICE devices[3] = {
        {0x01, 0x02, RIDEV_INPUTSINK, window()}, // mice
        {0x01, 0x06, RIDEV_INPUTSINK, window()}, // keyboards
        {0x0C, 0x01, RIDEV_INPUTSINK, window()}, // media keys (consumer controls)
    };
    if (!RegisterRawInputDevices(devices, 3, sizeof(RAWINPUTDEVICE))) {
        log(L"earbuds: can't see presses (" + std::to_wstring(GetLastError()) + L"); any input counts");
        return;
    }
    pressesWatched = true;
    onMessage(WM_INPUT, [](WPARAM, LPARAM l) {
        UINT size = 0;
        auto handle = reinterpret_cast<HRAWINPUT>(l);
        if (GetRawInputData(handle, RID_INPUT, nullptr, &size, sizeof(RAWINPUTHEADER)) != 0 || size == 0) return;
        std::vector<BYTE> buffer(size);
        if (GetRawInputData(handle, RID_INPUT, buffer.data(), &size, sizeof(RAWINPUTHEADER)) == static_cast<UINT>(-1)) return;
        auto const* input = reinterpret_cast<RAWINPUT const*>(buffer.data());
        constexpr USHORT downs = RI_MOUSE_LEFT_BUTTON_DOWN | RI_MOUSE_RIGHT_BUTTON_DOWN | RI_MOUSE_MIDDLE_BUTTON_DOWN |
            RI_MOUSE_BUTTON_4_DOWN | RI_MOUSE_BUTTON_5_DOWN;
        bool press = false;
        if (input->header.dwType == RIM_TYPEMOUSE) press = (input->data.mouse.usButtonFlags & downs) != 0;
        else if (input->header.dwType == RIM_TYPEKEYBOARD) press = (input->data.keyboard.Flags & RI_KEY_BREAK) == 0;
        else if (input->header.dwType == RIM_TYPEHID) press = true; // a media key's report (pressed or let go)
        if (press) pressedAt = GetTickCount64();
    });
}

// ---- Reporting ----

void report() {
    JsonObject seen;
    bool isHere = false;
    putFlag(seen, L"found", paired.has_value());
    int state = radio.load();
    putText(seen, L"bluetooth", state == 0 ? L"starting" : state == 1 ? L"on" : state == 2 ? L"Bluetooth is off" : L"unsupported");
    if (paired) {
        putText(seen, L"name", paired->name.empty() ? L"AirPods" : paired->name);
        putText(seen, L"address", addressText(paired->address));
        isHere = here();
        putFlag(seen, L"here", isHere);
        // Gone while their output is still the default: the output from before they came is the
        // default again at once, so nothing plays into an output that has left. Windows keeps their
        // output for up to 20 s after another device took them, and the default with it (the
        // broadcast says they've gone at once); and with their sound already down it kept them the
        // default for about 20 s too (on the rig, 2 Dec, as a phone took them). Sound down counts
        // once it has been down a second; looked at until Windows would have moved it itself.
        // Their hands-free link coming and going (on a call, or the rig's hands-free at the swap):
        // how long they sit in hands-free, and when their stereo audio has it again.
        static Clock::time_point micLook{};
        static int micWasUp = -1;
        static Clock::time_point micUpAt{};
        if (micLook == Clock::time_point{} || millisSince(micLook) >= 1000) {
            micLook = Clock::now();
            bool up = theirMicUp();
            if (micWasUp >= 0 && up != (micWasUp == 1)) {
                if (up) {
                    micUpAt = Clock::now();
                    note(L"their hands-free microphone is up");
                } else {
                    note(L"their hands-free microphone went down" + (micUpAt == Clock::time_point{} ? std::wstring() : L" (up " + secondsText(millisSince(micUpAt)) + L")"));
                }
            }
            micWasUp = up ? 1 : 0;
        }
        static bool wasHere = false;
        static Clock::time_point leftAt{};
        static Clock::time_point dropFor{}; // since they left, while the link they left behind may still go
        if (isHere) {
            leftAt = {};
            dropFor = {};
        } else if (wasHere) {
            leftAt = Clock::now();
            dropFor = leftAt;
        }
        // The link they left behind goes too, once their broadcast has named another device twice
        // in a row: Windows kept it up, with their stereo audio, after a Mac took them, and the PC's
        // next take began on it and waited for them to move (13 s on the rig, 14:30 on 2 Dec).
        if (dropFor != Clock::time_point{} && !taking && linkState == 1 && elsewhere() && paired) {
            dropLink(paired->address, L"they went: ");
            dropFor = {};
        }
        if (dropFor != Clock::time_point{} && millisSince(dropFor) > 30000) dropFor = {};
        bool anyTheirs = isTheirs(defaultOutput()) || isTheirs(defaultOutput(eConsole)) || isTheirs(defaultOutput(eCommunications));
        if (leftAt != Clock::time_point{} && !taking && anyTheirs && (outputUp() || millisSince(leftAt) >= 1000)) {
            if (outputsBack()) note(L"they went: the output from before them is the default again");
            leftAt = {};
        }
        if (leftAt != Clock::time_point{} && millisSince(leftAt) > 30000) leftAt = {};
        wasHere = isHere;
        // For the health checks.
        int link = linkState.load();
        if (link >= 0) putFlag(seen, L"link", link == 1 && !linkDead);
        putFlag(seen, L"audio", outputUp());
        putFlag(seen, L"output", outputTheirs());
    }
    putFlag(seen, L"quieted", !quieted.empty());
    {
        std::lock_guard<std::mutex> lock(advertLock);
        long long age = advert ? millisSince(advert->at) : -1;
        putNumber(seen, L"heardAgo", advert && age < 3'600'000 ? static_cast<double>(age) : -1);
        if (advert) {
            putFlag(seen, L"worn", advert->worn);
            putNumber(seen, L"state", advert->state);
            putNumber(seen, L"flags", advert->flags);
            putNumber(seen, L"lid", advert->lid);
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
    bool call = calling();
    putFlag(seen, L"call", call);
    if (call && !caller.empty()) putText(seen, L"caller", caller);
    if (!observing) followCall(call, isHere);
    // Since the last key press, click or move of the pointer on this PC.
    LASTINPUTINFO input{sizeof(LASTINPUTINFO)};
    double idle = GetLastInputInfo(&input) ? static_cast<double>(GetTickCount() - input.dwTime) : 0;
    putNumber(seen, L"sinceInput", idle);
    // Since the last click or key (not a move of the pointer): only when Windows lets this see them.
    if (pressesWatched) {
        ULONGLONG at = pressedAt.load();
        putNumber(seen, L"sincePress", at ? static_cast<double>(GetTickCount64() - at) : 86400000.0);
    }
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
            observing = flag(ask, L"observe");
            refreshOutputs();
            // A call's microphone left as the default when the app last stopped: put back once no call is on.
            micForCall = !observing && !readMicFile().empty();
            watchRadio();
            startWatching();
            watchPresses();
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
    on(L"earbuds.take", [](JsonObject const& ask, Answer const& answer) {
        // A take for a sound here, decided on a reading that may be a moment old: not if it has stopped
        // since. A call goes on whether anyone is talking or not, so one counts as sound (a silent call
        // on the rig had core asking again every 100 ms for 45 s, 2 Dec).
        if (flag(ask, L"forSound") && !taking && !calling() && (lastSound == Clock::time_point{} || millisSince(lastSound) > 700)) {
            takeStarted = Clock::now();
            finishTake(false, L"the sound here had stopped before the take began", true);
        } else {
            take();
        }
        answer(JsonObject());
    });
    on(L"earbuds.release", [](JsonObject const&, Answer const& answer) {
        release();
        answer(JsonObject());
    });
    on(L"earbuds.repair", [](JsonObject const& ask, Answer const& answer) {
        repair(text(ask, L"what"));
        answer(JsonObject());
    });
    on(L"media.pause", [](JsonObject const&, Answer const& answer) {
        background([answer] {
            bool paused = false;
            std::vector<std::wstring> apps;
            try {
                auto media = GlobalSystemMediaTransportControlsSessionManager::RequestAsync().get();
                for (auto const& session : media.GetSessions()) {
                    if (session.GetPlaybackInfo().PlaybackStatus() == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing) {
                        if (session.TryPauseAsync().get()) {
                            paused = true;
                            apps.push_back(std::wstring(session.SourceAppUserModelId()));
                        }
                    }
                }
            } catch (...) {
            }
            // A second pause that finds nothing playing keeps what the first one paused.
            if (paused) {
                std::lock_guard<std::mutex> lock(pausedLock);
                pausedApps = apps;
            }
            JsonObject o;
            putFlag(o, L"ok", paused);
            answer(o);
        });
    });
    on(L"media.play", [](JsonObject const&, Answer const& answer) {
        background([answer] {
            std::vector<std::wstring> apps;
            {
                std::lock_guard<std::mutex> lock(pausedLock);
                apps.swap(pausedApps);
            }
            bool played = false;
            try {
                if (!apps.empty()) {
                    auto media = GlobalSystemMediaTransportControlsSessionManager::RequestAsync().get();
                    for (auto const& session : media.GetSessions()) {
                        std::wstring app(session.SourceAppUserModelId());
                        if (std::find(apps.begin(), apps.end(), app) == apps.end()) continue;
                        // Only what is still paused: the person may have played or closed it since.
                        if (session.GetPlaybackInfo().PlaybackStatus() != GlobalSystemMediaTransportControlsSessionPlaybackStatus::Paused) continue;
                        played = session.TryPlayAsync().get() || played;
                    }
                }
            } catch (...) {
            }
            JsonObject o;
            putFlag(o, L"ok", played);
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
        // Nothing this did may outlast the app: the speakers sound again, the microphone from before
        // a call comes back, and the beacon stops.
        quiet(false);
        if (micForCall) restoreMic();
        stopSaying();
        if (watcher) {
            try {
                watcher.Stop();
            } catch (...) {
            }
        }
    });
}
