// Displays, the picker, and where a capture is: see screens.h.

#include "screens.h"

#include <dwmapi.h>
#include <shobjidl.h>

#include <chrono>
#include <map>
#include <mutex>
#include <vector>
#include <set>
#include <thread>

#include <winrt/Windows.Foundation.h>

namespace live {

namespace {

/** Windows' friendly name for each display, and whether it is the laptop's own, by device name. */
std::map<std::wstring, std::pair<std::wstring, bool>> friendlyNames() {
    std::map<std::wstring, std::pair<std::wstring, bool>> out;
    UINT32 paths = 0, modes = 0;
    if (GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &paths, &modes) != ERROR_SUCCESS) return out;
    std::vector<DISPLAYCONFIG_PATH_INFO> pathInfo(paths);
    std::vector<DISPLAYCONFIG_MODE_INFO> modeInfo(modes);
    if (QueryDisplayConfig(QDC_ONLY_ACTIVE_PATHS, &paths, pathInfo.data(), &modes, modeInfo.data(), nullptr) != ERROR_SUCCESS) return out;
    for (UINT32 i = 0; i < paths; i++) {
        DISPLAYCONFIG_SOURCE_DEVICE_NAME source{};
        source.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME;
        source.header.size = sizeof(source);
        source.header.adapterId = pathInfo[i].sourceInfo.adapterId;
        source.header.id = pathInfo[i].sourceInfo.id;
        DISPLAYCONFIG_TARGET_DEVICE_NAME target{};
        target.header.type = DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME;
        target.header.size = sizeof(target);
        target.header.adapterId = pathInfo[i].targetInfo.adapterId;
        target.header.id = pathInfo[i].targetInfo.id;
        if (DisplayConfigGetDeviceInfo(&source.header) != ERROR_SUCCESS || DisplayConfigGetDeviceInfo(&target.header) != ERROR_SUCCESS) continue;
        auto technology = target.outputTechnology;
        bool inside = technology == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_INTERNAL || technology == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_DISPLAYPORT_EMBEDDED ||
                      technology == DISPLAYCONFIG_OUTPUT_TECHNOLOGY_UDI_EMBEDDED;
        out[source.viewGdiDeviceName] = {target.monitorFriendlyDeviceName, inside};
    }
    return out;
}

struct Kept {
    GraphicsCaptureItem item{nullptr};
    std::chrono::steady_clock::time_point at;
};
std::mutex keptLock;
std::map<std::wstring, Kept> kept;

/** A window of no size for the picker to belong to (it wants one), on the picker's own thread. */
HWND pickerOwner() {
    HMONITOR primary = MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY);
    MONITORINFO info{sizeof(info)};
    GetMonitorInfoW(primary, &info);
    int x = (info.rcWork.left + info.rcWork.right) / 2, y = (info.rcWork.top + info.rcWork.bottom) / 3;
    HWND owner = CreateWindowExW(WS_EX_TOOLWINDOW | WS_EX_LAYERED | WS_EX_TOPMOST, L"STATIC", L"OpenGarden", WS_POPUP, x, y, 1, 1, nullptr, nullptr,
                                 GetModuleHandleW(nullptr), nullptr);
    if (owner) SetLayeredWindowAttributes(owner, 0, 0, LWA_ALPHA);
    return owner;
}

} // namespace

std::vector<DisplayInfo> displays() {
    auto names = friendlyNames();
    struct Gathered {
        std::vector<DisplayInfo> list;
        std::map<std::wstring, std::pair<std::wstring, bool>>* names;
    } gathered{{}, &names};
    EnumDisplayMonitors(nullptr, nullptr, [](HMONITOR monitor, HDC, LPRECT, LPARAM data) -> BOOL {
        auto* into = reinterpret_cast<Gathered*>(data);
        MONITORINFOEXW info{};
        info.cbSize = sizeof(info);
        if (!GetMonitorInfoW(monitor, &info)) return TRUE;
        DisplayInfo d;
        std::wstring device = info.szDevice;
        d.id = device.rfind(L"\\\\.\\", 0) == 0 ? device.substr(4) : device;
        d.rect = info.rcMonitor;
        d.primary = info.dwFlags & MONITORINFOF_PRIMARY;
        d.monitor = monitor;
        auto found = into->names->find(device);
        if (found != into->names->end() && found->second.second) d.name = L"Built-in display";
        else if (found != into->names->end() && !found->second.first.empty()) d.name = found->second.first;
        else d.name = L"Display";
        into->list.push_back(d);
        return TRUE;
    }, reinterpret_cast<LPARAM>(&gathered));
    // The main display first, as a phone lists them.
    std::stable_sort(gathered.list.begin(), gathered.list.end(), [](auto const& a, auto const& b) { return a.primary && !b.primary; });
    return gathered.list;
}

std::optional<DisplayInfo> display(std::wstring const& id) {
    for (auto const& d : displays()) {
        if ((id == L"main" && d.primary) || d.id == id) return d;
    }
    return std::nullopt;
}

bridge::JsonArray displaysJson() {
    bridge::JsonArray out;
    for (auto const& d : displays()) {
        bridge::JsonObject o;
        bridge::putText(o, L"id", d.id);
        bridge::putText(o, L"name", d.name);
        bridge::putNumber(o, L"width", d.rect.right - d.rect.left);
        bridge::putNumber(o, L"height", d.rect.bottom - d.rect.top);
        out.Append(o);
    }
    return out;
}

namespace {

/** The pickers open now, to close them unanswered; and those closed before they opened. */
std::mutex pickersLock;
std::map<int, winrt::Windows::Foundation::IAsyncOperation<GraphicsCaptureItem>> pickersOpen;
std::set<int> pickersClosed;
int pickersMade = 0;

/**
 * Closes the picker's window. Cancelling what asked for it doesn't: the picker is Windows' own
 * (Explorer shows it, "Capture with OpenGarden", after its owner window's title), so its window is
 * told to close, as its close box would, and it answers that nothing was chosen.
 */
void closePickerWindows() {
    EnumWindows(
        [](HWND window, LPARAM) -> BOOL {
            wchar_t title[64];
            if (IsWindowVisible(window) && GetWindowTextW(window, title, 64) > 0 && std::wstring(title) == L"Capture with OpenGarden") {
                PostMessageW(window, WM_CLOSE, 0, 0);
            }
            return TRUE;
        },
        0);
}

void closePicker(int id) {
    bool open;
    {
        std::lock_guard<std::mutex> held(pickersLock);
        auto found = pickersOpen.find(id);
        open = found != pickersOpen.end();
        if (open) {
            try {
                found->second.Cancel();
            } catch (...) {
            }
        } else {
            pickersClosed.insert(id);
        }
    }
    if (open) closePickerWindows();
}

} // namespace

void closePickers() {
    std::vector<int> ids;
    {
        std::lock_guard<std::mutex> held(pickersLock);
        for (auto const& [id, open] : pickersOpen) ids.push_back(id);
    }
    for (int id : ids) closePicker(id);
}

std::function<void()> pick(std::function<void(GraphicsCaptureItem const&, std::wstring const&)> done) {
    int id;
    {
        std::lock_guard<std::mutex> held(pickersLock);
        id = ++pickersMade;
    }
    // The picker wants a single-threaded apartment with a message loop: a thread of its own, so the
    // session's capture and encoder stay in the multithreaded one.
    std::thread([done, id] {
        winrt::init_apartment(winrt::apartment_type::single_threaded);
        GraphicsCaptureItem item{nullptr};
        std::wstring why = L"failed";
        HWND window = pickerOwner();
        if (!window) bridge::log(L"the picker has no window to belong to");
        if (window) {
            try {
                ShowWindow(window, SW_SHOWNA);
                SetForegroundWindow(window);
                winrt::Windows::Graphics::Capture::GraphicsCapturePicker picker;
                picker.as<IInitializeWithWindow>()->Initialize(window);
                DWORD thread = GetCurrentThreadId();
                auto asked = picker.PickSingleItemAsync();
                bool closedAlready;
                {
                    std::lock_guard<std::mutex> held(pickersLock);
                    pickersOpen[id] = asked;
                    closedAlready = pickersClosed.erase(id) > 0;
                }
                if (closedAlready) asked.Cancel();
                asked.Completed([&item, &why, thread](auto const& operation, winrt::Windows::Foundation::AsyncStatus status) {
                    if (status == winrt::Windows::Foundation::AsyncStatus::Completed) {
                        try {
                            item = operation.GetResults();
                        } catch (...) {
                        }
                        why = item ? L"" : L"cancelled";
                    }
                    PostThreadMessageW(thread, WM_QUIT, 0, 0);
                });
                MSG message;
                while (GetMessageW(&message, nullptr, 0, 0) > 0) {
                    TranslateMessage(&message);
                    DispatchMessageW(&message);
                }
            } catch (winrt::hresult_error const& e) {
                bridge::log(L"the picker failed: " + std::wstring(e.message()));
            } catch (...) {
                bridge::log(L"the picker failed");
            }
            DestroyWindow(window);
        }
        {
            std::lock_guard<std::mutex> held(pickersLock);
            pickersOpen.erase(id);
        }
        bridge::post([done, item, why] { done(item, why); });
    }).detach();
    return [id] { closePicker(id); };
}

std::wstring keep(GraphicsCaptureItem const& item) {
    std::lock_guard<std::mutex> held(keptLock);
    auto now = std::chrono::steady_clock::now();
    for (auto it = kept.begin(); it != kept.end();) {
        it = now - it->second.at > std::chrono::minutes(10) ? kept.erase(it) : std::next(it);
    }
    GUID guid{};
    CoCreateGuid(&guid);
    wchar_t text[64];
    StringFromGUID2(guid, text, 64);
    kept[text] = {item, now};
    return text;
}

GraphicsCaptureItem take(std::wstring const& choice) {
    std::lock_guard<std::mutex> held(keptLock);
    auto found = kept.find(choice);
    if (found == kept.end()) return nullptr;
    auto item = found->second.item;
    kept.erase(found);
    return item;
}

void bringForward(HWND window) {
    if (!window || !IsWindow(window)) return;
    HWND front = GetForegroundWindow();
    if (front == window || GetAncestor(front, GA_ROOTOWNER) == window) return;
    if (IsIconic(window)) ShowWindow(window, SW_RESTORE);
    // Windows lets the program the person is using choose what comes forward; joined to its input
    // for a moment, this one may too. (The thread needs a message queue for that: one is made.)
    MSG none;
    PeekMessageW(&none, nullptr, 0, 0, PM_NOREMOVE);
    DWORD frontThread = front ? GetWindowThreadProcessId(front, nullptr) : 0;
    DWORD self = GetCurrentThreadId();
    bool joined = frontThread && frontThread != self && AttachThreadInput(self, frontThread, TRUE);
    SetForegroundWindow(window);
    BringWindowToTop(window);
    if (joined) AttachThreadInput(self, frontThread, FALSE);
}

Located locate(GraphicsCaptureItem const& item) {
    auto size = item.Size();
    std::wstring name(item.DisplayName());
    // A window of that name and size: followed wherever it moves.
    struct Search {
        std::wstring name;
        winrt::Windows::Graphics::SizeInt32 size;
        HWND found = nullptr;
    } search{name, size};
    EnumWindows([](HWND window, LPARAM data) -> BOOL {
        auto* s = reinterpret_cast<Search*>(data);
        if (!IsWindowVisible(window)) return TRUE;
        wchar_t title[512];
        GetWindowTextW(window, title, 512);
        if (s->name != title) return TRUE;
        RECT bounds{};
        if (FAILED(DwmGetWindowAttribute(window, DWMWA_EXTENDED_FRAME_BOUNDS, &bounds, sizeof(bounds)))) GetWindowRect(window, &bounds);
        if (std::abs((bounds.right - bounds.left) - s->size.Width) <= 16 && std::abs((bounds.bottom - bounds.top) - s->size.Height) <= 16) {
            s->found = window;
            return FALSE;
        }
        return TRUE;
    }, reinterpret_cast<LPARAM>(&search));
    if (HWND window = search.found) {
        return {[window] {
                    RECT bounds{};
                    if (FAILED(DwmGetWindowAttribute(window, DWMWA_EXTENDED_FRAME_BOUNDS, &bounds, sizeof(bounds)))) GetWindowRect(window, &bounds);
                    return bounds;
                },
                window};
    }
    // A display: the one of that size (the main one if several are).
    auto all = displays();
    for (auto const& d : all) {
        if (d.rect.right - d.rect.left == size.Width && d.rect.bottom - d.rect.top == size.Height) {
            RECT rect = d.rect;
            return {[rect] { return rect; }, nullptr};
        }
    }
    RECT rect = all.empty() ? RECT{0, 0, size.Width, size.Height} : all.front().rect;
    return {[rect] { return rect; }, nullptr};
}

} // namespace live
