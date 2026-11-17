// What other devices are doing with this PC, told to its person as Windows' own notifications
// (core/src/main/kotlin/dev/opengarden/core/activity says what is told, and when).
//
// The app isn't packaged, and its installer's Start menu shortcut carries no app ID, so OpenGarden
// registers one of its own for the person (HKCU\Software\Classes\AppUserModelId), which Windows
// shows notifications under with OpenGarden's name and icon. The buttons are links
// (activationType "protocol"): opengarden://stop/<key> and opengarden://open/, which Windows hands
// to OpenGarden.exe and so to the copy that runs (WindowsHost.claim), and a file: link for the
// folder something was put in. No COM activator: nothing has to be running for a click to work.
//
//   notify.setup {icon?, app?}     the app ID (and its icon, a PNG); with [app] (OpenGarden.exe),
//                                  the opengarden: links too. Answers whether notifications are on.
//   notify.show {key, title, text, quiet?, stoppable?, folder?}
//                                  one notification, replacing any of the same key
//   notify.remove {key}            takes it away, from the notification centre too
//   on notify.cleared {key}        the person dismissed one, or cleared it from the centre
//
// Uninstalling OpenGarden leaves these keys behind (docs/WINDOWS.md says so).

#include "bridge.h"

#include <winrt/Windows.Data.Xml.Dom.h>
#include <winrt/Windows.UI.Notifications.h>

#include <chrono>
#include <map>
#include <mutex>
#include <set>

using namespace bridge;
namespace toasts = winrt::Windows::UI::Notifications;

namespace {

constexpr wchar_t APP_ID[] = L"dev.opengarden.OpenGarden";
constexpr wchar_t GROUP[] = L"opengarden";
constexpr wchar_t SCHEME[] = L"opengarden";

/** Whether the opengarden: links are registered, so the buttons that use them may be offered. */
bool linked = false;
bool registered = false;

struct Shown {
    toasts::ToastNotification toast{nullptr};
    std::chrono::steady_clock::time_point at;
};
std::mutex lock;
/** What is shown now, by key. */
std::map<std::wstring, Shown> shown;

bool setValue(std::wstring const& key, wchar_t const* name, std::wstring const& value) {
    return RegSetKeyValueW(HKEY_CURRENT_USER, key.c_str(), name, REG_SZ, value.c_str(), static_cast<DWORD>((value.size() + 1) * sizeof(wchar_t))) == ERROR_SUCCESS;
}

/** The app ID Windows shows OpenGarden's notifications under, with its name and icon. */
bool registerApp(std::wstring const& icon) {
    std::wstring key = std::wstring(L"Software\\Classes\\AppUserModelId\\") + APP_ID;
    bool ok = setValue(key, L"DisplayName", L"OpenGarden");
    if (!icon.empty()) ok = setValue(key, L"IconUri", icon) && ok;
    registered = ok;
    return ok;
}

/** opengarden: links, opened by OpenGarden.exe ([app]) with the link as its argument. */
bool registerLinks(std::wstring const& app) {
    std::wstring key = std::wstring(L"Software\\Classes\\") + SCHEME;
    bool ok = setValue(key, nullptr, L"URL:OpenGarden");
    ok = setValue(key, L"URL Protocol", L"") && ok;
    ok = setValue(key + L"\\DefaultIcon", nullptr, L"\"" + app + L"\",0") && ok;
    ok = setValue(key + L"\\shell\\open\\command", nullptr, L"\"" + app + L"\" \"%1\"") && ok;
    linked = ok;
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

/** [text] for a link, its UTF-8 bytes %-encoded but for what links carry as they are (and [keep]). */
std::wstring linkPart(std::wstring const& text, std::wstring const& keep = L"") {
    static char const hex[] = "0123456789ABCDEF";
    std::wstring out;
    for (unsigned char c : utf8(text)) {
        bool plain = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~' ||
                     (c < 0x80 && keep.find(static_cast<wchar_t>(c)) != std::wstring::npos);
        if (plain) {
            out += static_cast<wchar_t>(c);
        } else {
            out += L'%';
            out += static_cast<wchar_t>(hex[c >> 4]);
            out += static_cast<wchar_t>(hex[c & 15]);
        }
    }
    return out;
}

/** A folder as a file: link, which opens it in Explorer. */
std::wstring folderLink(std::wstring folder) {
    for (auto& c : folder) {
        if (c == L'\\') c = L'/';
    }
    if (folder.rfind(L"//", 0) == 0) return L"file:" + linkPart(folder, L"/:"); // a network share
    return L"file:///" + linkPart(folder, L"/:");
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

void look();

void show(JsonObject const& ask, Answer const& answer) {
    std::wstring key = text(ask, L"key");
    if (key.empty()) return answer(failed(L"no key"));
    if (!registered) registerApp(L"");
    // From the first one on, the centre is looked at now and then (on the bridge's own timer, which
    // runs once the bridge does).
    static bool looking = false;
    if (!looking) {
        looking = true;
        every(3000, look);
    }
    std::wstring folder = text(ask, L"folder");
    std::wstring body = L"<toast";
    // A click on it opens OpenGarden.
    if (linked) body += L" launch=\"opengarden://open/\" activationType=\"protocol\"";
    body += L"><visual><binding template=\"ToastGeneric\"><text>" + xml(text(ask, L"title")) + L"</text>";
    if (std::wstring words = text(ask, L"text"); !words.empty()) body += L"<text>" + xml(words) + L"</text>";
    body += L"</binding></visual>";
    std::wstring actions;
    if (linked && flag(ask, L"stoppable")) {
        actions += L"<action content=\"Stop\" activationType=\"protocol\" arguments=\"" + xml(L"opengarden://stop/" + linkPart(key)) + L"\"/>";
    }
    if (!folder.empty()) actions += L"<action content=\"Show in Explorer\" activationType=\"protocol\" arguments=\"" + xml(folderLink(folder)) + L"\"/>";
    if (!actions.empty()) body += L"<actions>" + actions + L"</actions>";
    if (flag(ask, L"quiet")) body += L"<audio silent=\"true\"/>";
    body += L"</toast>";
    try {
        winrt::Windows::Data::Xml::Dom::XmlDocument document;
        document.LoadXml(body);
        toasts::ToastNotification toast(document);
        toast.Tag(tagOf(key));
        toast.Group(GROUP);
        // Closed by the person (not timed out into the centre, nor taken away by the app).
        toast.Dismissed([key](toasts::ToastNotification const& which, toasts::ToastDismissedEventArgs const& why) {
            if (why.Reason() != toasts::ToastDismissalReason::UserCanceled) return;
            {
                std::lock_guard<std::mutex> held(lock);
                auto found = shown.find(key);
                if (found == shown.end() || found->second.toast != which) return;
                shown.erase(found);
            }
            cleared(key);
        });
        {
            std::lock_guard<std::mutex> held(lock);
            shown[key] = {toast, std::chrono::steady_clock::now()};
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
        bool ok = registerApp(text(ask, L"icon"));
        if (std::wstring app = text(ask, L"app"); !app.empty()) ok = registerLinks(app) && ok;
        JsonObject o;
        putFlag(o, L"ok", ok);
        putFlag(o, L"links", linked);
        putFlag(o, L"enabled", enabled());
        answer(o);
    });
    on(L"notify.show", show);
    on(L"notify.remove", [](JsonObject const& ask, Answer const& answer) {
        remove(text(ask, L"key"));
        answer(JsonObject());
    });
}
