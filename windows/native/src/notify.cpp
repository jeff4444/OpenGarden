// What other devices are doing with this PC, told to its person as Windows' own notifications
// (core/src/main/kotlin/dev/opengarden/core/activity says what is told, and when).
//
// The app isn't packaged, so it gives itself an app ID, dev.opengarden.OpenGarden, which Windows
// shows its notifications under, with OpenGarden's name and icon (HKCU\Software\Classes\
// AppUserModelId). A press on one (a button, or the notification itself) comes back through a COM
// class this process registers while it runs, which it does whenever OpenGarden does; when
// OpenGarden isn't running, Windows starts OpenGarden.exe ([app], the class's LocalServer32),
// which hears it once its notifications are set up. Windows shows an unpackaged app's
// notifications that have such presses only when a Start menu shortcut carries the app ID and
// the class (on this PC, with the registry alone, they were delivered and never shown), so the
// installer's shortcut is given both, or one is made when there is none. (Links to OpenGarden.exe,
// activationType "protocol", were tried first: Windows won't open a scheme registered for the
// person from an unpackaged app's notification, it offers to find an app in the Store instead.)
//
//   notify.setup {icon?, app?}     the app ID, with its icon (a PNG), the class Windows calls back
//                                  and the shortcut. Answers whether notifications are on.
//   notify.show {key, title, text, quiet?, silent?, stoppable?, stopLabel?, file?}
//                                  one notification, replacing any of the same key; quiet goes
//                                  straight into the centre, with no banner or sound, silent
//                                  just makes no sound (shown again, in its place); Stop (or
//                                  stopLabel: Remove, for a device that joined) when stoppable,
//                                  Show in Explorer for a [file] sent here (shown from here, in
//                                  its folder: see Activator)
//   notify.remove {key}            takes it away, from the notification centre too
//   on notify.answered {key, action}  stop, open (a click on it), shown (Explorer has the file)
//   on notify.cleared {key}        the person dismissed one, or cleared it from the centre
//
// Uninstalling OpenGarden leaves these keys behind (docs/WINDOWS.md says so).

// C++/WinRT implements a classic COM interface here (the activator), so it must know IUnknown first.
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <unknwn.h>

#include "bridge.h"

#include <NotificationActivationCallback.h>
#include <propvarutil.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <winrt/Windows.Data.Xml.Dom.h>
#include <winrt/Windows.UI.Notifications.h>

#include <chrono>
#include <thread>
#include <map>
#include <mutex>
#include <set>

using namespace bridge;
namespace toasts = winrt::Windows::UI::Notifications;

namespace {

constexpr wchar_t APP_ID[] = L"dev.opengarden.OpenGarden";
constexpr wchar_t GROUP[] = L"opengarden";
/** The class Windows calls back with a notification's buttons and clicks. */
constexpr wchar_t ACTIVATOR[] = L"{6ADC0E97-07FA-4B23-B8E4-249AD6162D8A}";
constexpr GUID ACTIVATOR_ID = {0x6adc0e97, 0x07fa, 0x4b23, {0xb8, 0xe4, 0x24, 0x9a, 0xd6, 0x16, 0x2d, 0x8a}};

bool registered = false;

struct Shown {
    toasts::ToastNotification toast{nullptr};
    std::chrono::steady_clock::time_point at;
    /** A file sent here, for Show in Explorer. */
    std::wstring file;
};
std::mutex lock;
/** What is shown now, by key. */
std::map<std::wstring, Shown> shown;

bool setValue(std::wstring const& key, wchar_t const* name, std::wstring const& value) {
    return RegSetKeyValueW(HKEY_CURRENT_USER, key.c_str(), name, REG_SZ, value.c_str(), static_cast<DWORD>((value.size() + 1) * sizeof(wchar_t))) == ERROR_SUCCESS;
}

// The shortcut's app ID and notification activator (propkey.h's PKEY_AppUserModel_ID and
// PKEY_AppUserModel_ToastActivatorCLSID).
constexpr PROPERTYKEY SHORTCUT_APP_ID = {{0x9f4c2855, 0x9f79, 0x4b39, {0xa8, 0xd0, 0xe1, 0xd4, 0x2d, 0xe1, 0xd5, 0xf3}}, 5};
constexpr PROPERTYKEY SHORTCUT_ACTIVATOR = {{0x9f4c2855, 0x9f79, 0x4b39, {0xa8, 0xd0, 0xe1, 0xd4, 0x2d, 0xe1, 0xd5, 0xf3}}, 26};

bool exists(std::wstring const& path) { return GetFileAttributesW(path.c_str()) != INVALID_FILE_ATTRIBUTES; }

/**
 * OpenGarden's Start menu shortcut, carrying the app ID and the activator: the installer's
 * (Programs\OpenGarden\OpenGarden.lnk, wherever it points), or, with none, one made for [app].
 * Written only when it doesn't carry them already.
 */
bool markShortcut(std::wstring const& app) {
    PWSTR found = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_Programs, 0, nullptr, &found))) return false;
    std::wstring programs = found;
    CoTaskMemFree(found);
    std::wstring path = programs + L"\\OpenGarden\\OpenGarden.lnk";
    if (!exists(path)) path = programs + L"\\OpenGarden.lnk";
    bool made = !exists(path);
    if (made && app.empty()) return false;
    try {
        auto link = winrt::create_instance<IShellLinkW>(CLSID_ShellLink);
        auto file = link.as<IPersistFile>();
        if (made) winrt::check_hresult(link->SetPath(app.c_str()));
        else winrt::check_hresult(file->Load(path.c_str(), STGM_READWRITE));
        auto store = link.as<IPropertyStore>();
        PROPVARIANT value;
        bool marked = false;
        if (SUCCEEDED(store->GetValue(SHORTCUT_APP_ID, &value))) {
            marked = value.vt == VT_LPWSTR && value.pwszVal && std::wstring(value.pwszVal) == APP_ID;
            PropVariantClear(&value);
        }
        if (marked && SUCCEEDED(store->GetValue(SHORTCUT_ACTIVATOR, &value))) {
            marked = value.vt == VT_CLSID && value.puuid && IsEqualGUID(*value.puuid, ACTIVATOR_ID);
            PropVariantClear(&value);
        }
        if (marked) return true;
        winrt::check_hresult(InitPropVariantFromString(APP_ID, &value));
        HRESULT set = store->SetValue(SHORTCUT_APP_ID, value);
        PropVariantClear(&value);
        winrt::check_hresult(set);
        winrt::check_hresult(InitPropVariantFromCLSID(ACTIVATOR_ID, &value));
        set = store->SetValue(SHORTCUT_ACTIVATOR, value);
        PropVariantClear(&value);
        winrt::check_hresult(set);
        winrt::check_hresult(store->Commit());
        winrt::check_hresult(file->Save(path.c_str(), TRUE));
        return true;
    } catch (winrt::hresult_error const& e) {
        log(L"notifications: the Start menu shortcut couldn't be marked (" + std::wstring(e.message()) + L")");
        return false;
    }
}

/** This program's own path, for Windows to start when OpenGarden.exe isn't known. */
std::wstring ownPath() {
    wchar_t path[MAX_PATH * 2];
    DWORD length = GetModuleFileNameW(nullptr, path, static_cast<DWORD>(std::size(path)));
    return std::wstring(path, length);
}

/**
 * The app ID Windows shows OpenGarden's notifications under, with its name and icon, and the class
 * it calls back: started as [app] (OpenGarden.exe) when nothing has it.
 */
bool registerApp(std::wstring const& icon, std::wstring const& app) {
    std::wstring key = std::wstring(L"Software\\Classes\\AppUserModelId\\") + APP_ID;
    bool ok = setValue(key, L"DisplayName", L"OpenGarden");
    if (!icon.empty()) ok = setValue(key, L"IconUri", icon) && ok;
    ok = setValue(key, L"CustomActivator", ACTIVATOR) && ok;
    std::wstring server = std::wstring(L"Software\\Classes\\CLSID\\") + ACTIVATOR;
    ok = setValue(server, nullptr, L"OpenGarden notifications") && ok;
    ok = setValue(server + L"\\LocalServer32", nullptr, L"\"" + (app.empty() ? ownPath() : app) + L"\"") && ok;
    registered = ok;
    return ok;
}

std::wstring xml(std::wstring const& text) {
    std::wstring out;
    for (wchar_t c : text) {
        switch (c) {
        case L'&': out += L"&amp;"; break;
        case L'<': out += L"&lt;"; break;
        case L'>': out += L"&gt;"; break;
        case L'"': out += L"&quot;"; break;
        case L'\'': out += L"&apos;"; break;
        default:
            // Characters XML can't carry at all are left out.
            if (c >= 0x20 || c == L'\t' || c == L'\n' || c == L'\r') out += c;
        }
    }
    return out;
}

/**
 * The notification's tag: the key, which Windows keeps up to 63 characters of (it takes one of 64
 * and keeps it empty, so it can no longer be found). A longer key is cut, with a hash of the whole
 * of it after, so two keys never share a tag.
 */
std::wstring tagOf(std::wstring const& key) {
    constexpr size_t most = 63;
    if (key.size() <= most) return key;
    unsigned long long hash = 1469598103934665603ULL;
    for (wchar_t c : key) {
        hash ^= static_cast<unsigned long long>(c);
        hash *= 1099511628211ULL;
    }
    wchar_t tail[20];
    swprintf_s(tail, L"~%016llx", hash);
    return key.substr(0, most - 17) + tail;
}

toasts::ToastNotifier notifier() { return toasts::ToastNotificationManager::CreateToastNotifier(APP_ID); }

bool enabled() {
    try {
        return notifier().Setting() == toasts::NotificationSetting::Enabled;
    } catch (...) {
        return false;
    }
}

void cleared(std::wstring const& key) {
    JsonObject o;
    putText(o, L"key", key);
    say(L"notify.cleared", o);
}

void answered(std::wstring const& key, std::wstring const& action) {
    JsonObject o;
    putText(o, L"key", key);
    putText(o, L"action", action);
    say(L"notify.answered", o);
}

/** [which] is the one shown for [key] now (not one it replaced): it is no longer, and true. */
bool taken(std::wstring const& key, toasts::ToastNotification const& which) {
    std::lock_guard<std::mutex> held(lock);
    auto found = shown.find(key);
    if (found == shown.end() || found->second.toast != which) return false;
    shown.erase(found);
    return true;
}

/**
 * What Windows calls with a press: [args] is "<action> <key>", as the notification said it. The
 * notification leaves the centre as it is pressed, which isn't its being cleared.
 */
struct Activator : winrt::implements<Activator, INotificationActivationCallback> {
    HRESULT __stdcall Activate(LPCWSTR, LPCWSTR args, NOTIFICATION_USER_INPUT_DATA const*, ULONG) noexcept override {
        std::wstring said = args ? args : L"";
        size_t space = said.find(L' ');
        std::wstring action = said.substr(0, space);
        std::wstring key = space == std::wstring::npos ? L"" : said.substr(space + 1);
        if (action.empty()) return S_OK;
        std::wstring file;
        {
            std::lock_guard<std::mutex> held(lock);
            if (auto found = shown.find(key); found != shown.end()) {
                file = found->second.file;
                shown.erase(found);
            }
        }
        // Windows lets this process, which the person just pressed, bring a window to the front,
        // for a moment: so may what answers it (OpenGarden's panel), or it opens behind everything.
        AllowSetForegroundWindow(ASFW_ANY);
        // Show in Explorer is done from here, at once, while that moment lasts: by the time the app
        // had asked Explorer, it would be over.
        if (action == L"show" && !file.empty()) {
            std::thread([file] {
                winrt::init_apartment(winrt::apartment_type::single_threaded);
                PIDLIST_ABSOLUTE item = nullptr;
                if (SUCCEEDED(SHParseDisplayName(file.c_str(), nullptr, &item, 0, nullptr))) {
                    SHOpenFolderAndSelectItems(item, 0, nullptr, 0);
                    CoTaskMemFree(item);
                }
                winrt::uninit_apartment();
            }).detach();
            action = L"shown";
        }
        answered(key, action);
        return S_OK;
    }
};

struct Activators : winrt::implements<Activators, IClassFactory> {
    HRESULT __stdcall CreateInstance(IUnknown* outer, REFIID which, void** made) noexcept override {
        *made = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        return winrt::make_self<Activator>()->QueryInterface(which, made);
    }
    HRESULT __stdcall LockServer(BOOL) noexcept override { return S_OK; }
};

/** Makes this process the one Windows calls back, for as long as it runs. */
void answerPresses() {
    static bool answering = false;
    if (answering) return;
    static winrt::com_ptr<Activators> factory = winrt::make_self<Activators>();
    DWORD cookie = 0;
    HRESULT hr = CoRegisterClassObject(ACTIVATOR_ID, factory.get(), CLSCTX_LOCAL_SERVER, REGCLS_MULTIPLEUSE, &cookie);
    if (SUCCEEDED(hr)) answering = true;
    else log(L"notifications: presses can't be heard (" + std::to_wstring(static_cast<unsigned long>(hr)) + L")");
}

void look();

void show(JsonObject const& ask, Answer const& answer) {
    std::wstring key = text(ask, L"key");
    if (key.empty()) return answer(failed(L"no key"));
    if (!registered) registerApp(L"", L"");
    answerPresses();
    // From the first one on, the centre is looked at now and then (on the bridge's own timer, which
    // runs once the bridge does).
    static bool looking = false;
    if (!looking) {
        looking = true;
        every(3000, look);
    }
    // A click on it opens OpenGarden's panel, with what is happening at its top. Each press says
    // what it is and which notification.
    std::wstring body = L"<toast launch=\"" + xml(L"open " + key) + L"\">";
    body += L"<visual><binding template=\"ToastGeneric\"><text>" + xml(text(ask, L"title")) + L"</text>";
    if (std::wstring words = text(ask, L"text"); !words.empty()) body += L"<text>" + xml(words) + L"</text>";
    body += L"</binding></visual>";
    std::wstring actions;
    std::wstring stopLabel = text(ask, L"stopLabel");
    if (stopLabel.empty()) stopLabel = L"Stop";
    if (flag(ask, L"stoppable")) actions += L"<action content=\"" + xml(stopLabel) + L"\" arguments=\"" + xml(L"stop " + key) + L"\"/>";
    // Files sent here: their folder opens, with one of them chosen.
    std::wstring file = text(ask, L"file");
    if (!file.empty()) actions += L"<action content=\"Show in Explorer\" arguments=\"" + xml(L"show " + key) + L"\"/>";
    if (!actions.empty()) body += L"<actions>" + actions + L"</actions>";
    bool quiet = flag(ask, L"quiet");
    if (quiet || flag(ask, L"silent")) body += L"<audio silent=\"true\"/>";
    body += L"</toast>";
    try {
        winrt::Windows::Data::Xml::Dom::XmlDocument document;
        document.LoadXml(body);
        toasts::ToastNotification toast(document);
        toast.Tag(tagOf(key));
        toast.Group(GROUP);
        // Low priority (something looked at): into the centre, not over what the person is doing.
        toast.SuppressPopup(quiet);
        // Closed by the person (not timed out into the centre, nor taken away by the app).
        toast.Dismissed([key](toasts::ToastNotification const& which, toasts::ToastDismissedEventArgs const& why) {
            if (why.Reason() == toasts::ToastDismissalReason::UserCanceled && taken(key, which)) cleared(key);
        });
        {
            std::lock_guard<std::mutex> held(lock);
            shown[key] = {toast, std::chrono::steady_clock::now(), file};
        }
        notifier().Show(toast);
        JsonObject o;
        putFlag(o, L"ok", true);
        putFlag(o, L"enabled", enabled());
        answer(o);
    } catch (winrt::hresult_error const& e) {
        {
            std::lock_guard<std::mutex> held(lock);
            shown.erase(key);
        }
        answer(failed(L"Windows didn't show it: " + std::wstring(e.message())));
    }
}

void remove(std::wstring const& key) {
    toasts::ToastNotification toast{nullptr};
    {
        std::lock_guard<std::mutex> held(lock);
        if (auto found = shown.find(key); found != shown.end()) {
            toast = found->second.toast;
            shown.erase(found);
        }
    }
    try {
        if (toast) notifier().Hide(toast);
    } catch (...) {
        // No longer on the screen: the centre's copy goes below.
    }
    try {
        toasts::ToastNotificationManager::History().Remove(tagOf(key), GROUP, APP_ID);
    } catch (...) {
    }
}

/**
 * What the person cleared from the notification centre: Windows says nothing of that, so what is
 * shown is compared now and then with what the centre still holds. (Only those shown a while ago:
 * one just shown may not be there yet.)
 */
void look() {
    std::vector<std::wstring> keys;
    {
        std::lock_guard<std::mutex> held(lock);
        if (shown.empty()) return;
    }
    std::set<std::wstring> held;
    try {
        for (auto const& toast : toasts::ToastNotificationManager::History().GetHistory(APP_ID)) held.insert(std::wstring(toast.Tag()));
    } catch (...) {
        return;
    }
    auto now = std::chrono::steady_clock::now();
    {
        std::lock_guard<std::mutex> guard(lock);
        for (auto it = shown.begin(); it != shown.end();) {
            if (now - it->second.at > std::chrono::seconds(5) && !held.count(tagOf(it->first))) {
                keys.push_back(it->first);
                it = shown.erase(it);
            } else {
                ++it;
            }
        }
    }
    for (auto const& key : keys) cleared(key);
}

} // namespace

void registerNotify() {
    on(L"notify.setup", [](JsonObject const& ask, Answer const& answer) {
        bool ok = registerApp(text(ask, L"icon"), text(ask, L"app"));
        bool shortcut = markShortcut(text(ask, L"app"));
        answerPresses();
        JsonObject o;
        putFlag(o, L"ok", ok);
        putFlag(o, L"shortcut", shortcut);
        putFlag(o, L"enabled", enabled());
        answer(o);
    });
    on(L"notify.show", show);
    on(L"notify.remove", [](JsonObject const& ask, Answer const& answer) {
        remove(text(ask, L"key"));
        answer(JsonObject());
    });
}
