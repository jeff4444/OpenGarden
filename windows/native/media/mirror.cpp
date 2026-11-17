// The window a watched session shows in: see mirror.h.

#include "mirror.h"
#include "inject.h"

#include <dwmapi.h>
#include <shellapi.h>
#include <windowsx.h>

#include <algorithm>
#include <cmath>

namespace live {

namespace {

constexpr UINT FORMATTED = WM_APP + 1;
constexpr UINT CLOSE = WM_APP + 2;
constexpr UINT REDRAW = WM_APP + 3;
constexpr UINT_PTR CLOSE_TIMER = 1;
constexpr UINT_PTR PINCH_TIMER = 2;
/** A pinch's fingers start this far either side of the pointer, as a fraction of the picture's width (as on a Mac). */
constexpr double PINCH_HALF = 0.08;
/** A pinch ends when no more of it has come for this long: a touchpad says no end of its own. */
constexpr UINT PINCH_END_MS = 300;

// The layout, in device-independent pixels, as on a Mac: a band above the picture with the bar in
// it, a band below with the help, the picture between with a margin either side.
constexpr float TOP = 46;
constexpr float BOTTOM = 34;
constexpr float SIDE = 16;
constexpr float BAR_Y = 8;
constexpr float BUTTON = 30;
constexpr float GAP = 6;

D2D1_COLOR_F rgb(uint32_t value, float alpha = 1.0f) {
    return D2D1::ColorF(((value >> 16) & 0xFF) / 255.0f, ((value >> 8) & 0xFF) / 255.0f, (value & 0xFF) / 255.0f, alpha);
}

auto const BACKGROUND = rgb(0x1C1C1E);
auto const FILL = rgb(0x2C2C2E);
auto const HOVER = rgb(0x3A3A3C);
auto const SELECTED = rgb(0x545458);
auto const ACCENT = rgb(0x0A84FF);
auto const TEXT = rgb(0xF2F2F7);
auto const SECONDARY = rgb(0x8E8E93);
auto const DISABLED = rgb(0x5A5A5E);

bool contains(D2D1_RECT_F const& rect, float x, float y) { return x >= rect.left && x < rect.right && y >= rect.top && y < rect.bottom; }

/** OpenGarden's own icon, from the app beside which Media is installed (app\resources\..\..). */
HICON appIcon(bool large) {
    wchar_t path[MAX_PATH];
    if (!GetModuleFileNameW(nullptr, path, MAX_PATH)) return nullptr;
    std::wstring here = path;
    for (int up = 0; up < 3; up++) {
        auto slash = here.find_last_of(L"\\/");
        if (slash == std::wstring::npos) return nullptr;
        here = here.substr(0, slash);
    }
    std::wstring app = here + L"\\OpenGarden.exe";
    HICON big = nullptr, little = nullptr;
    if (ExtractIconExW(app.c_str(), 0, &big, &little, 1) == 0) return nullptr;
    if (large) {
        if (little) DestroyIcon(little);
        return big;
    }
    if (big) DestroyIcon(big);
    return little;
}

} // namespace

Mirror::Mirror(std::shared_ptr<Gpu> gpu, Setup setup, Events events) : gpu(std::move(gpu)), setup(std::move(setup)), events(std::move(events)) {
    hint = !this->setup.control                ? L"Watching only"
           : this->setup.kind == L"computer"   ? L"The mouse and keyboard work as on that computer"
           : this->setup.kind == L"camera"     ? L""
                                               : L"Click to tap, drag to swipe, right-click for Back";
    thread = std::thread([this] { run(); });
}

Mirror::~Mirror() {
    close(std::nullopt);
    if (thread.joinable()) {
        if (std::this_thread::get_id() == thread.get_id()) thread.detach();
        else thread.join();
    }
}

void Mirror::format(int width, int height, int rotation, bool mirrored) {
    {
        std::lock_guard<std::recursive_mutex> held(drawing);
        bool changed = !formatted || width != pictureWidth || height != pictureHeight || rotation != this->rotation;
        bool first = !formatted;
        pictureWidth = width;
        pictureHeight = height;
        this->rotation = ((rotation % 360) + 360) % 360;
        this->mirrored = mirrored;
        formatted = true;
        // A switch's words go when the picture it asked for is described.
        if (words != L"Connecting…") words.clear();
        if (!changed) return;
        if (HWND w = window.load()) PostMessageW(w, FORMATTED, first ? 1 : 0, 0);
    }
}

void Mirror::show(VideoDecoder::Picture const& picture) {
    std::lock_guard<std::recursive_mutex> held(drawing);
    if (closing) return;
    D3D11_TEXTURE2D_DESC from{};
    picture.texture->GetDesc(&from);
    D3D11_TEXTURE2D_DESC kept{};
    if (last) last->GetDesc(&kept);
    if (!last || kept.Width != from.Width || kept.Height != from.Height) {
        kept = {};
        kept.Width = from.Width;
        kept.Height = from.Height;
        kept.MipLevels = 1;
        kept.ArraySize = 1;
        kept.Format = DXGI_FORMAT_NV12;
        kept.SampleDesc.Count = 1;
        kept.Usage = D3D11_USAGE_DEFAULT;
        // As the decoder made its own (for the decoder, usually), which the video processor takes as input.
        kept.BindFlags = from.BindFlags & (D3D11_BIND_DECODER | D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET);
        if (!kept.BindFlags) kept.BindFlags = D3D11_BIND_DECODER;
        last = nullptr;
        inputView = nullptr;
        if (FAILED(gpu->device->CreateTexture2D(&kept, nullptr, last.put()))) return;
    }
    // Kept, to draw again when the window changes and no new picture comes.
    gpu->context->CopySubresourceRegion(last.get(), 0, 0, 0, 0, picture.texture, picture.subresource, nullptr);
    lastWidth = picture.width;
    lastHeight = picture.height;
    hasPicture = true;
    if (words == L"Connecting…") words.clear();
    draw();
}

void Mirror::say(std::wstring const& words) {
    std::lock_guard<std::recursive_mutex> held(drawing);
    this->words = words;
    if (HWND w = window.load()) PostMessageW(w, REDRAW, 0, 0);
}

void Mirror::close(std::optional<std::wstring> const& why) {
    if (closing.exchange(true)) return;
    if (why && !why->empty() && !closedByPerson) say(*why);
    if (HWND w = window.load()) PostMessageW(w, CLOSE, why && !why->empty() && !closedByPerson ? 1500 : 0, 0);
}

// ---- The window's thread -------------------------------------------------------------------------

void Mirror::run() {
    winrt::init_apartment(winrt::apartment_type::single_threaded);
    static ATOM registered = [] {
        WNDCLASSEXW kind{sizeof(kind)};
        kind.lpfnWndProc = &Mirror::proc;
        kind.hInstance = GetModuleHandleW(nullptr);
        kind.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        kind.lpszClassName = L"OpenGardenMirror";
        kind.hIcon = appIcon(true);
        kind.hIconSm = appIcon(false);
        return RegisterClassExW(&kind);
    }();
    if (!registered) return;
    HWND made = CreateWindowExW(setup.hidden ? WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE : 0, L"OpenGardenMirror", setup.title.c_str(), WS_OVERLAPPEDWINDOW, CW_USEDEFAULT, CW_USEDEFAULT, 400, 800, nullptr, nullptr,
                                GetModuleHandleW(nullptr), this);
    if (!made) return;
    BOOL dark = TRUE;
    DwmSetWindowAttribute(made, 20 /* DWMWA_USE_IMMERSIVE_DARK_MODE */, &dark, sizeof(dark));
    COLORREF caption = RGB(0x1C, 0x1C, 0x1E);
    DwmSetWindowAttribute(made, 35 /* DWMWA_CAPTION_COLOR */, &caption, sizeof(caption));
    {
        std::lock_guard<std::recursive_mutex> held(drawing);
        prepare();
    }
    sizeWindow(true);
    window = made;
    if (closing) {
        DestroyWindow(made);
    } else {
        if (setup.hidden) {
            SetWindowPos(made, HWND_BOTTOM, -20000, -20000, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE);
            ShowWindow(made, SW_SHOWNOACTIVATE);
        } else {
            ShowWindow(made, SW_SHOWNORMAL);
            SetForegroundWindow(made);
        }
        // Nobody watching a phone wants the screen to go dark under it.
        SetThreadExecutionState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED);
    }
    MSG message;
    while (GetMessageW(&message, nullptr, 0, 0) > 0) {
        // Keys that go as keys aren't made into characters too: a key goes once.
        bool asKey = (message.message == WM_KEYDOWN || message.message == WM_SYSKEYDOWN) && message.hwnd == made && keyGoesAsKey(message);
        if (!asKey) TranslateMessage(&message);
        DispatchMessageW(&message);
    }
    SetThreadExecutionState(ES_CONTINUOUS);
    std::lock_guard<std::recursive_mutex> held(drawing);
    window = nullptr;
    releaseTargets();
    swapChain = nullptr;
    d2dContext = nullptr;
}

LRESULT CALLBACK Mirror::proc(HWND window, UINT message, WPARAM w, LPARAM l) {
    if (message == WM_NCCREATE) {
        auto* create = reinterpret_cast<CREATESTRUCTW*>(l);
        SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(create->lpCreateParams));
        reinterpret_cast<Mirror*>(create->lpCreateParams)->window = window;
    }
    auto* self = reinterpret_cast<Mirror*>(GetWindowLongPtrW(window, GWLP_USERDATA));
    if (!self) return DefWindowProcW(window, message, w, l);
    return self->handle(message, w, l);
}

LRESULT Mirror::handle(UINT message, WPARAM w, LPARAM l) {
    HWND hwnd = window.load();
    switch (message) {
    case WM_ERASEBKGND:
        return 1;
    case WM_PAINT: {
        PAINTSTRUCT paint;
        BeginPaint(hwnd, &paint);
        EndPaint(hwnd, &paint);
        std::lock_guard<std::recursive_mutex> held(drawing);
        draw();
        return 0;
    }
    case WM_SIZE:
    case REDRAW: {
        std::lock_guard<std::recursive_mutex> held(drawing);
        draw();
        return 0;
    }
    case FORMATTED:
        sizeWindow(w != 0);
        return 0;
    case WM_DPICHANGED: {
        auto* suggested = reinterpret_cast<RECT*>(l);
        SetWindowPos(hwnd, nullptr, suggested->left, suggested->top, suggested->right - suggested->left, suggested->bottom - suggested->top,
                     SWP_NOZORDER | SWP_NOACTIVATE);
        return 0;
    }
    case WM_SIZING:
        sizing(w, reinterpret_cast<RECT*>(l));
        return TRUE;
    case WM_GETMINMAXINFO: {
        auto* info = reinterpret_cast<MINMAXINFO*>(l);
        float s = scale();
        auto [uw, uh] = upright();
        RECT frame{0, 0, static_cast<LONG>((std::max(200.0f, uw / s / 4) + SIDE * 2) * s), static_cast<LONG>((std::max(200.0f, uh / s / 4) + TOP + BOTTOM) * s)};
        AdjustWindowRectExForDpi(&frame, WS_OVERLAPPEDWINDOW, FALSE, 0, GetDpiForWindow(hwnd));
        info->ptMinTrackSize = {frame.right - frame.left, frame.bottom - frame.top};
        return 0;
    }
    case WM_CLOSE:
        // The close box, Alt+F4 or Stop: the session ends, and then the window.
        if (closing) {
            DestroyWindow(hwnd);
        } else {
            closedByPerson = true;
            ShowWindow(hwnd, SW_HIDE);
            letGo();
            if (events.closed) events.closed();
        }
        return 0;
    case CLOSE:
        if (w > 0) SetTimer(hwnd, CLOSE_TIMER, static_cast<UINT>(w), nullptr);
        else DestroyWindow(hwnd);
        return 0;
    case WM_TIMER:
        if (w == CLOSE_TIMER) DestroyWindow(hwnd);
        if (w == PINCH_TIMER) endPinch();
        return 0;
    case WM_DESTROY:
        letGo();
        PostQuitMessage(0);
        return 0;
    case WM_ACTIVATE:
        if (LOWORD(w) == WA_INACTIVE) letGo();
        break;
    case WM_KILLFOCUS:
        letGo();
        break;
    case WM_MOUSEACTIVATE: {
        // A first click on the picture only brings the window forward, as anywhere else.
        POINT at;
        GetCursorPos(&at);
        ScreenToClient(hwnd, &at);
        float s = scale();
        if (contains(pictureArea(), at.x / s, at.y / s)) return MA_ACTIVATEANDEAT;
        break;
    }
    case WM_MOUSEMOVE: {
        float s = scale();
        float x = GET_X_LPARAM(l) / s, y = GET_Y_LPARAM(l) / s;
        std::wstring over;
        {
            std::lock_guard<std::recursive_mutex> held(drawing);
            for (auto const& button : buttons) {
                if (button.visible && button.enabled && contains(button.rect, x, y)) over = button.id;
            }
            if (over != hovered) {
                hovered = over;
                draw();
            }
        }
        TRACKMOUSEEVENT track{sizeof(track), TME_LEAVE, hwnd, 0};
        TrackMouseEvent(&track);
        if (!setup.control) return 0;
        if (setup.kind == L"computer") {
            if (auto at = where(l, GetCapture() == hwnd)) {
                bridge::JsonObject fields;
                bridge::putText(fields, L"a", L"move");
                bridge::putNumber(fields, L"x", at->first);
                bridge::putNumber(fields, L"y", at->second);
                sendInput(L"mouse", fields);
            }
        } else if (touching) {
            auto at = where(l, true);
            bridge::JsonObject fields;
            bridge::putText(fields, L"a", L"move");
            bridge::putNumber(fields, L"id", 0);
            bridge::putNumber(fields, L"x", at->first);
            bridge::putNumber(fields, L"y", at->second);
            sendInput(L"touch", fields);
        }
        return 0;
    }
    case WM_MOUSELEAVE: {
        std::lock_guard<std::recursive_mutex> held(drawing);
        if (!hovered.empty()) {
            hovered.clear();
            draw();
        }
        return 0;
    }
    case WM_LBUTTONDOWN:
    case WM_RBUTTONDOWN:
    case WM_MBUTTONDOWN:
    case WM_XBUTTONDOWN: {
        SetFocus(hwnd);
        float s = scale();
        float x = GET_X_LPARAM(l) / s, y = GET_Y_LPARAM(l) / s;
        if (message == WM_LBUTTONDOWN) {
            std::lock_guard<std::recursive_mutex> held(drawing);
            for (auto const& button : buttons) {
                if (button.visible && button.enabled && contains(button.rect, x, y)) {
                    buttonsDown.insert(L"chrome:" + button.id);
                    SetCapture(hwnd);
                    return 0;
                }
            }
        }
        if (!setup.control) return 0;
        auto at = where(l, false);
        if (setup.kind == L"computer") {
            if (!at) return 0;
            std::wstring which = message == WM_LBUTTONDOWN ? L"left" : message == WM_RBUTTONDOWN ? L"right" : message == WM_MBUTTONDOWN ? L"middle" : L"";
            if (which.empty()) return 0;
            bridge::JsonObject fields;
            bridge::putText(fields, L"a", L"down");
            bridge::putText(fields, L"b", which);
            bridge::putNumber(fields, L"x", at->first);
            bridge::putNumber(fields, L"y", at->second);
            sendInput(L"mouse", fields);
            buttonsDown.insert(which);
            SetCapture(hwnd);
            return 0;
        }
        // A phone: the left button is a finger; the others are its own keys.
        if (message == WM_LBUTTONDOWN) {
            if (!at) return 0;
            if (pinch) endPinch();
            if (!fingers.empty()) return 0; // the touchscreen has the phone's fingers
            bridge::JsonObject fields;
            bridge::putText(fields, L"a", L"down");
            bridge::putNumber(fields, L"id", 0);
            bridge::putNumber(fields, L"x", at->first);
            bridge::putNumber(fields, L"y", at->second);
            sendInput(L"touch", fields);
            touching = true;
            SetCapture(hwnd);
            return 0;
        }
        std::wstring key = message == WM_RBUTTONDOWN ? L"back" : message == WM_MBUTTONDOWN ? L"home" : GET_XBUTTON_WPARAM(w) == XBUTTON1 ? L"back" : L"recents";
        bridge::JsonObject fields;
        bridge::putText(fields, L"k", key);
        sendInput(L"nav", fields);
        return message == WM_XBUTTONDOWN ? TRUE : 0;
    }
    case WM_LBUTTONUP:
    case WM_RBUTTONUP:
    case WM_MBUTTONUP: {
        float s = scale();
        float x = GET_X_LPARAM(l) / s, y = GET_Y_LPARAM(l) / s;
        if (message == WM_LBUTTONUP) {
            std::wstring pressed;
            {
                std::lock_guard<std::recursive_mutex> held(drawing);
                for (auto const& button : buttons) {
                    if (buttonsDown.erase(L"chrome:" + button.id)) {
                        if (contains(button.rect, x, y)) pressed = button.id;
                        if (GetCapture() == hwnd) ReleaseCapture();
                    }
                }
            }
            if (!pressed.empty()) {
                press(pressed);
                return 0;
            }
        }
        if (setup.kind == L"computer") {
            std::wstring which = message == WM_LBUTTONUP ? L"left" : message == WM_RBUTTONUP ? L"right" : L"middle";
            if (buttonsDown.erase(which)) {
                auto at = where(l, true);
                bridge::JsonObject fields;
                bridge::putText(fields, L"a", L"up");
                bridge::putText(fields, L"b", which);
                bridge::putNumber(fields, L"x", at->first);
                bridge::putNumber(fields, L"y", at->second);
                sendInput(L"mouse", fields);
            }
            if (buttonsDown.empty() && GetCapture() == hwnd) ReleaseCapture();
            return 0;
        }
        if (message == WM_LBUTTONUP && touching) {
            touching = false;
            auto at = where(l, true);
            bridge::JsonObject fields;
            bridge::putText(fields, L"a", L"up");
            bridge::putNumber(fields, L"id", 0);
            bridge::putNumber(fields, L"x", at->first);
            bridge::putNumber(fields, L"y", at->second);
            sendInput(L"touch", fields);
            if (GetCapture() == hwnd) ReleaseCapture();
        }
        return 0;
    }
    case WM_MOUSEWHEEL:
    case WM_MOUSEHWHEEL: {
        if (!setup.control) return 0;
        POINT point{GET_X_LPARAM(l), GET_Y_LPARAM(l)};
        ScreenToClient(hwnd, &point);
        // Over a phone, a precision touchpad's pinch (which Windows gives as Ctrl with the wheel),
        // or Ctrl with the wheel itself, is two fingers pinched around the pointer, as on the
        // phone's own screen (a map, a photo): each notch a tenth closer or further apart.
        if (message == WM_MOUSEWHEEL && (GET_KEYSTATE_WPARAM(w) & MK_CONTROL) && phone()) {
            if (!pinch) {
                auto at = where(MAKELPARAM(point.x, point.y), false);
                if (!at || touching || !fingers.empty()) return 0;
                pinch = Pinch{at->first, at->second, 1};
                pinchFingers(L"down");
            }
            double notches = GET_WHEEL_DELTA_WPARAM(w) / static_cast<double>(WHEEL_DELTA);
            pinch->scale = std::clamp(pinch->scale * std::max(0.1, 1 + notches * 0.1), 0.15, 6.0);
            pinchFingers(L"move");
            SetTimer(hwnd, PINCH_TIMER, PINCH_END_MS, nullptr);
            return 0;
        }
        if (pinch) endPinch();
        auto at = where(MAKELPARAM(point.x, point.y), false);
        if (!at) return 0;
        // In lines, as a web page's wheel counts them: down and right are more than nothing.
        double lines = GET_WHEEL_DELTA_WPARAM(w) / static_cast<double>(WHEEL_DELTA);
        if (lines == 0) return 0;
        bridge::JsonObject fields;
        bridge::putNumber(fields, L"x", at->first);
        bridge::putNumber(fields, L"y", at->second);
        bridge::putNumber(fields, L"dx", message == WM_MOUSEHWHEEL ? lines : 0.0);
        bridge::putNumber(fields, L"dy", message == WM_MOUSEWHEEL ? -lines : 0.0);
        sendInput(L"scroll", fields);
        return 0;
    }
    case WM_POINTERDOWN:
    case WM_POINTERUPDATE:
    case WM_POINTERUP:
    case WM_POINTERCAPTURECHANGED:
        if (pointer(message, w, l)) return 0;
        break;
    case WM_KEYDOWN:
    case WM_SYSKEYDOWN: {
        MSG asked{hwnd, message, w, l};
        if (keyGoesAsKey(asked)) {
            unsigned scan = (static_cast<unsigned>(l) >> 16) & 0xFF;
            bool extended = (l & (1 << 24)) != 0;
            std::wstring code = keyCode(scan, extended, static_cast<unsigned short>(w));
            sendKey(code, true);
            keysDown.insert(code);
            return 0;
        }
        break;
    }
    case WM_KEYUP:
    case WM_SYSKEYUP: {
        unsigned scan = (static_cast<unsigned>(l) >> 16) & 0xFF;
        bool extended = (l & (1 << 24)) != 0;
        std::wstring code = keyCode(scan, extended, static_cast<unsigned short>(w));
        if (!code.empty() && keysDown.erase(code)) {
            sendKey(code, false);
            return 0;
        }
        // Alt let go alone would open the window's menu, and take the keys after it.
        if (message == WM_SYSKEYUP && setup.control) return 0;
        break;
    }
    case WM_SYSCHAR:
        if (setup.control && w != VK_SPACE) return 0;
        break;
    case WM_CHAR: {
        if (!setup.control) return 0;
        auto c = static_cast<wchar_t>(w);
        if (c >= 0xD800 && c <= 0xDBFF) {
            highSurrogate = c;
            return 0;
        }
        std::wstring typed;
        if (c >= 0xDC00 && c <= 0xDFFF) {
            if (!highSurrogate) return 0;
            typed = {highSurrogate, c};
        } else if (c >= 0x20 && c != 0x7F) {
            typed = std::wstring(1, c);
        }
        highSurrogate = 0;
        if (typed.empty()) return 0;
        bridge::JsonObject fields;
        bridge::putText(fields, L"s", typed);
        sendInput(L"text", fields);
        return 0;
    }
    }
    return DefWindowProcW(hwnd, message, w, l);
}

/**
 * Whether a key goes to the device as a key (else Windows makes it a character, which goes as
 * text). A computer has its keys as they are, Alt+F4 aside. A phone gets the keys that type
 * nothing (Enter, arrows, Escape, F keys) and shortcuts as keys, and what a key types as text,
 * so the PC's keyboard layout, dead keys and input methods decide what is typed.
 */
bool Mirror::keyGoesAsKey(MSG const& message) {
    if (!setup.control || setup.kind == L"camera") return false;
    auto vk = static_cast<UINT>(message.wParam);
    unsigned scan = (static_cast<unsigned>(message.lParam) >> 16) & 0xFF;
    bool extended = (message.lParam & (1 << 24)) != 0;
    if (keyCode(scan, extended, static_cast<unsigned short>(vk)).empty()) return false;
    bool alt = GetKeyState(VK_MENU) < 0;
    bool ctrl = GetKeyState(VK_CONTROL) < 0;
    bool win = GetKeyState(VK_LWIN) < 0 || GetKeyState(VK_RWIN) < 0;
    if (vk == VK_F4 && alt) return false; // closes the window, here
    if (setup.kind == L"computer") return true;
    if (vk == VK_SHIFT || vk == VK_CONTROL || vk == VK_MENU || vk == VK_LWIN || vk == VK_RWIN || vk == VK_CAPITAL || vk == VK_LSHIFT ||
        vk == VK_RSHIFT || vk == VK_LCONTROL || vk == VK_RCONTROL || vk == VK_LMENU || vk == VK_RMENU) {
        return false; // a phone has them as `mods`
    }
    bool altGr = ctrl && alt; // AltGr types characters on many layouts
    if ((ctrl || alt || win) && !altGr) return true;
    UINT typed = MapVirtualKeyW(vk, MAPVK_VK_TO_CHAR) & 0x7FFFFFFF;
    return typed < 0x20;
}

bridge::JsonArray Mirror::mods() const {
    bridge::JsonArray out;
    if (GetKeyState(VK_SHIFT) < 0) out.Append(bridge::JsonValue::CreateStringValue(L"shift"));
    if (GetKeyState(VK_CONTROL) < 0) out.Append(bridge::JsonValue::CreateStringValue(L"ctrl"));
    if (GetKeyState(VK_MENU) < 0) out.Append(bridge::JsonValue::CreateStringValue(L"alt"));
    if (GetKeyState(VK_LWIN) < 0 || GetKeyState(VK_RWIN) < 0) out.Append(bridge::JsonValue::CreateStringValue(L"meta"));
    return out;
}

void Mirror::sendKey(std::wstring const& code, bool down) {
    bridge::JsonObject fields;
    bridge::putText(fields, L"a", down ? L"down" : L"up");
    bridge::putText(fields, L"code", code);
    auto held = mods();
    if (held.Size() > 0) fields.SetNamedValue(L"mods", held);
    sendInput(L"key", fields);
}

void Mirror::sendInput(std::wstring const& name, bridge::JsonObject const& fields) {
    if (setup.control && events.input) events.input(name, fields);
}

/**
 * A finger of this PC's touchscreen over a phone's picture, as a finger of the phone's own: two
 * pinch and three swipe there as they would on it. Whether it was one; a finger that starts on
 * the window's buttons or its edges, or over a computer, Windows makes the mouse.
 */
bool Mirror::pointer(UINT message, WPARAM w, LPARAM l) {
    HWND hwnd = window.load();
    UINT32 id = GET_POINTERID_WPARAM(w);
    auto found = fingers.find(id);
    POINT point{GET_X_LPARAM(l), GET_Y_LPARAM(l)};
    ScreenToClient(hwnd, &point);
    if (message == WM_POINTERDOWN && found == fingers.end()) {
        POINTER_INPUT_TYPE type = PT_POINTER;
        if (!setup.control || !phone() || !GetPointerType(id, &type) || type != PT_TOUCH) return false;
        auto at = where(MAKELPARAM(point.x, point.y), false);
        if (!at) return false;
        if (pinch) endPinch();
        // The lowest touch id free: the mouse's finger, when it is down, is 0.
        int finger = 0;
        for (; finger < 10; finger++) {
            bool taken = (touching && finger == 0) ||
                         std::any_of(fingers.begin(), fingers.end(), [&](auto const& f) { return f.second == finger; });
            if (!taken) break;
        }
        if (finger >= 10) return true;
        fingers[id] = finger;
        bridge::JsonObject fields;
        bridge::putText(fields, L"a", L"down");
        bridge::putNumber(fields, L"id", finger);
        bridge::putNumber(fields, L"x", at->first);
        bridge::putNumber(fields, L"y", at->second);
        sendInput(L"touch", fields);
        return true;
    }
    if (found == fingers.end()) return false;
    int finger = found->second;
    bridge::JsonObject fields;
    bridge::putNumber(fields, L"id", finger);
    if (message == WM_POINTERCAPTURECHANGED) {
        bridge::putText(fields, L"a", L"cancel");
        bridge::putNumber(fields, L"x", 0);
        bridge::putNumber(fields, L"y", 0);
    } else {
        auto at = where(MAKELPARAM(point.x, point.y), true);
        bridge::putText(fields, L"a", message == WM_POINTERUP ? L"up" : L"move");
        bridge::putNumber(fields, L"x", at->first);
        bridge::putNumber(fields, L"y", at->second);
    }
    sendInput(L"touch", fields);
    if (message == WM_POINTERUP || message == WM_POINTERCAPTURECHANGED) fingers.erase(found);
    return true;
}

/** Both fingers of a pinch: side by side across the picture, kept inside it. */
void Mirror::pinchFingers(wchar_t const* action) {
    if (!pinch) return;
    double half = PINCH_HALF * pinch->scale;
    for (auto [finger, x] : {std::pair{0, pinch->x - half}, std::pair{1, pinch->x + half}}) {
        bridge::JsonObject fields;
        bridge::putText(fields, L"a", action);
        bridge::putNumber(fields, L"id", finger);
        bridge::putNumber(fields, L"x", std::clamp(x, 0.0, 1.0));
        bridge::putNumber(fields, L"y", pinch->y);
        sendInput(L"touch", fields);
    }
}

void Mirror::endPinch() {
    if (HWND hwnd = window.load()) KillTimer(hwnd, PINCH_TIMER);
    if (!pinch) return;
    pinchFingers(L"up");
    pinch.reset();
}

/** The window went to the back, or away: nothing stays held on the device. */
void Mirror::letGo() {
    endPinch();
    for (auto const& [id, finger] : fingers) {
        bridge::JsonObject fields;
        bridge::putText(fields, L"a", L"cancel");
        bridge::putNumber(fields, L"id", finger);
        bridge::putNumber(fields, L"x", 0);
        bridge::putNumber(fields, L"y", 0);
        sendInput(L"touch", fields);
    }
    fingers.clear();
    if (touching) {
        touching = false;
        bridge::JsonObject fields;
        bridge::putText(fields, L"a", L"cancel");
        bridge::putNumber(fields, L"id", 0);
        bridge::putNumber(fields, L"x", 0);
        bridge::putNumber(fields, L"y", 0);
        sendInput(L"touch", fields);
    }
    for (auto const& which : std::set<std::wstring>(buttonsDown)) {
        if (which.rfind(L"chrome:", 0) == 0) continue;
        bridge::JsonObject fields;
        bridge::putText(fields, L"a", L"up");
        bridge::putText(fields, L"b", which);
        sendInput(L"mouse", fields);
    }
    buttonsDown.clear();
    for (auto const& code : std::set<std::wstring>(keysDown)) sendKey(code, false);
    keysDown.clear();
}

void Mirror::press(std::wstring const& id) {
    if (id == L"back" || id == L"home" || id == L"recents") {
        bridge::JsonObject fields;
        bridge::putText(fields, L"k", id);
        sendInput(L"nav", fields);
    } else if (id == L"stop") {
        PostMessageW(window.load(), WM_CLOSE, 0, 0);
    } else if (id == L"sound") {
        bool on;
        {
            std::lock_guard<std::recursive_mutex> held(drawing);
            auto found = std::find_if(buttons.begin(), buttons.end(), [](Button const& b) { return b.id == L"sound"; });
            if (found == buttons.end()) return;
            found->on = !found->on;
            on = found->on;
            setup.divert = on;
            draw();
        }
        if (events.soundHere) events.soundHere(on);
        bridge::JsonObject fields;
        bridge::putFlag(fields, L"on", on);
        if (events.control) events.control(L"divert", fields);
    } else if (id == L"tab-screen" || id == L"tab-apps") {
        bool apps = id == L"tab-apps";
        {
            std::lock_guard<std::recursive_mutex> held(drawing);
            auto found = std::find_if(buttons.begin(), buttons.end(), [&](Button const& b) { return b.id == id; });
            if (found == buttons.end() || found->on) return;
            for (auto& button : buttons) {
                if (button.id == L"tab-screen") button.on = !apps;
                if (button.id == L"tab-apps") button.on = apps;
            }
            words = apps ? L"Starting apps on this PC…" : L"Showing the phone's screen…";
            draw();
        }
        bridge::JsonObject fields;
        bridge::putText(fields, L"display", apps ? L"new" : L"main");
        if (events.control) events.control(L"switch", fields);
    }
}

// ---- Where things are ----------------------------------------------------------------------------

float Mirror::scale() const {
    HWND w = window.load();
    UINT dpi = w ? GetDpiForWindow(w) : 96;
    return dpi / 96.0f;
}

/** The picture's size turned upright, in its own pixels. */
std::pair<int, int> Mirror::upright() const {
    int w = formatted ? pictureWidth : (hasPicture ? lastWidth : 1080);
    int h = formatted ? pictureHeight : (hasPicture ? lastHeight : 2400);
    if (rotation == 90 || rotation == 270) std::swap(w, h);
    return {std::max(w, 1), std::max(h, 1)};
}

/** Where the picture may be, in DIPs: between the bands, inside the margins. */
D2D1_RECT_F Mirror::pictureArea() const {
    float s = scale();
    float w = width / s, h = height / s;
    return D2D1::RectF(SIDE, TOP, std::max(SIDE, w - SIDE), std::max(TOP, h - BOTTOM));
}

/** The picture itself, in DIPs: fitted to the area, keeping its shape. */
D2D1_RECT_F Mirror::pictureRect() const {
    auto area = pictureArea();
    auto [uw, uh] = upright();
    float aw = area.right - area.left, ah = area.bottom - area.top;
    float fit = std::min(aw / uw, ah / uh);
    float w = uw * fit, h = uh * fit;
    float x = area.left + (aw - w) / 2, y = area.top + (ah - h) / 2;
    return D2D1::RectF(x, y, x + w, y + h);
}

/**
 * A point in the window as a place in the picture as the device sends it: fractions of its width
 * and height from the top left, mirrored and turned back. Nothing outside the picture, unless
 * [clamp], when it is held to the edge.
 */
std::optional<std::pair<double, double>> Mirror::where(LPARAM l, bool clamp) const {
    float s = scale();
    double x = GET_X_LPARAM(l) / s, y = GET_Y_LPARAM(l) / s;
    D2D1_RECT_F rect;
    {
        std::lock_guard<std::recursive_mutex> held(const_cast<std::recursive_mutex&>(drawing));
        rect = formatted || hasPicture ? pictureRect() : pictureArea();
    }
    double u = (x - rect.left) / std::max(1.0f, rect.right - rect.left);
    double v = (y - rect.top) / std::max(1.0f, rect.bottom - rect.top);
    if (!clamp && (u < 0 || u > 1 || v < 0 || v > 1)) return std::nullopt;
    u = std::clamp(u, 0.0, 1.0);
    v = std::clamp(v, 0.0, 1.0);
    if (mirrored) u = 1 - u;
    switch (rotation) {
    case 90: return std::make_pair(v, 1 - u);
    case 180: return std::make_pair(1 - u, 1 - v);
    case 270: return std::make_pair(1 - v, u);
    default: return std::make_pair(u, v);
    }
}

/**
 * The window's size for the picture: pixel for pixel the first time (as far as the screen allows),
 * then about the same area when the picture turns; at most 85% of the screen's height and 90% of
 * its width, around where it was.
 */
void Mirror::sizeWindow(bool first) {
    HWND hwnd = window.load();
    if (!hwnd || IsZoomed(hwnd)) return;
    bool offScreen = setup.hidden && IsWindowVisible(hwnd);
    float s = scale();
    UINT dpi = GetDpiForWindow(hwnd);
    MONITORINFO monitor{sizeof(monitor)};
    GetMonitorInfoW(MonitorFromWindow(hwnd, first ? MONITOR_DEFAULTTOPRIMARY : MONITOR_DEFAULTTONEAREST), &monitor);
    RECT work = monitor.rcWork;
    float workW = (work.right - work.left) / s, workH = (work.bottom - work.top) / s;
    float pictureW, pictureH;
    {
        std::lock_guard<std::recursive_mutex> held(drawing);
        auto [uw, uh] = upright();
        float ratio = static_cast<float>(uw) / uh;
        if (first) {
            pictureH = uh / s;
        } else {
            auto area = pictureArea();
            float had = (area.right - area.left) * (area.bottom - area.top);
            pictureH = std::sqrt(had / ratio);
        }
        pictureH = std::min(pictureH, workH * 0.85f - (TOP + BOTTOM));
        pictureW = pictureH * ratio;
        if (pictureW > workW * 0.9f - SIDE * 2) {
            pictureW = workW * 0.9f - SIDE * 2;
            pictureH = pictureW / ratio;
        }
    }
    RECT frame{0, 0, static_cast<LONG>(std::lround((pictureW + SIDE * 2) * s)), static_cast<LONG>(std::lround((pictureH + TOP + BOTTOM) * s))};
    AdjustWindowRectExForDpi(&frame, WS_OVERLAPPEDWINDOW, FALSE, 0, dpi);
    int w = frame.right - frame.left, h = frame.bottom - frame.top;
    RECT now;
    GetWindowRect(hwnd, &now);
    int cx = first ? (work.left + work.right) / 2 : (now.left + now.right) / 2;
    int cy = first ? (work.top + work.bottom) / 2 : (now.top + now.bottom) / 2;
    int x = std::clamp(cx - w / 2, static_cast<int>(work.left), std::max(static_cast<int>(work.left), static_cast<int>(work.right) - w));
    int y = std::clamp(cy - h / 2, static_cast<int>(work.top), std::max(static_cast<int>(work.top), static_cast<int>(work.bottom) - h));
    if (offScreen) {
        x = -20000;
        y = -20000;
    }
    SetWindowPos(hwnd, nullptr, x, y, w, h, SWP_NOZORDER | SWP_NOACTIVATE);
}

/** Resizing by hand keeps the picture's shape: the side dragged leads, the other follows. */
void Mirror::sizing(WPARAM edge, RECT* rect) {
    HWND hwnd = window.load();
    float s = scale();
    RECT frame{0, 0, 0, 0};
    AdjustWindowRectExForDpi(&frame, WS_OVERLAPPEDWINDOW, FALSE, 0, GetDpiForWindow(hwnd));
    float extraW = (frame.right - frame.left) + SIDE * 2 * s;
    float extraH = (frame.bottom - frame.top) + (TOP + BOTTOM) * s;
    float ratio;
    {
        std::lock_guard<std::recursive_mutex> held(drawing);
        auto [uw, uh] = upright();
        ratio = static_cast<float>(uw) / uh;
    }
    float pictureW = std::max(1.0f, (rect->right - rect->left) - extraW);
    float pictureH = std::max(1.0f, (rect->bottom - rect->top) - extraH);
    bool widthLeads;
    if (edge == WMSZ_LEFT || edge == WMSZ_RIGHT) {
        widthLeads = true;
    } else if (edge == WMSZ_TOP || edge == WMSZ_BOTTOM) {
        widthLeads = false;
    } else {
        RECT now;
        GetWindowRect(hwnd, &now);
        widthLeads = std::abs((rect->right - rect->left) - (now.right - now.left)) >= std::abs((rect->bottom - rect->top) - (now.bottom - now.top));
    }
    if (widthLeads) {
        LONG h = static_cast<LONG>(std::lround(pictureW / ratio + extraH));
        if (edge == WMSZ_TOP || edge == WMSZ_TOPLEFT || edge == WMSZ_TOPRIGHT) rect->top = rect->bottom - h;
        else rect->bottom = rect->top + h;
    } else {
        LONG w = static_cast<LONG>(std::lround(pictureH * ratio + extraW));
        if (edge == WMSZ_LEFT || edge == WMSZ_TOPLEFT || edge == WMSZ_BOTTOMLEFT) rect->left = rect->right - w;
        else rect->right = rect->left + w;
    }
}

// ---- Drawing ---------------------------------------------------------------------------------

bool Mirror::prepare() {
    HWND hwnd = window.load();
    auto dxgiDevice = gpu->device.as<IDXGIDevice>();
    winrt::com_ptr<IDXGIAdapter> adapter;
    winrt::check_hresult(dxgiDevice->GetAdapter(adapter.put()));
    winrt::com_ptr<IDXGIFactory2> factory;
    winrt::check_hresult(adapter->GetParent(IID_PPV_ARGS(factory.put())));
    DXGI_SWAP_CHAIN_DESC1 desc{};
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.SampleDesc.Count = 1;
    desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    desc.BufferCount = 2;
    desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    desc.Scaling = DXGI_SCALING_STRETCH;
    desc.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
    winrt::check_hresult(factory->CreateSwapChainForHwnd(gpu->device.get(), hwnd, &desc, nullptr, nullptr, swapChain.put()));
    factory->MakeWindowAssociation(hwnd, DXGI_MWA_NO_ALT_ENTER);
    videoDevice = gpu->device.as<ID3D11VideoDevice>();
    videoContext = gpu->context.as<ID3D11VideoContext>();
    D2D1_FACTORY_OPTIONS options{};
    winrt::check_hresult(D2D1CreateFactory(D2D1_FACTORY_TYPE_MULTI_THREADED, __uuidof(ID2D1Factory1), &options, d2d.put_void()));
    winrt::check_hresult(d2d->CreateDevice(dxgiDevice.get(), d2dDevice.put()));
    winrt::check_hresult(d2dDevice->CreateDeviceContext(D2D1_DEVICE_CONTEXT_OPTIONS_NONE, d2dContext.put()));
    winrt::check_hresult(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory), reinterpret_cast<IUnknown**>(writer.put())));
    writer->CreateTextFormat(L"Segoe UI", nullptr, DWRITE_FONT_WEIGHT_SEMI_BOLD, DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, 13, L"", textFormat.put());
    writer->CreateTextFormat(L"Segoe UI", nullptr, DWRITE_FONT_WEIGHT_NORMAL, DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, 12, L"", smallFormat.put());
    writer->CreateTextFormat(L"Segoe UI", nullptr, DWRITE_FONT_WEIGHT_MEDIUM, DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, 15, L"", wordsFormat.put());
    for (auto* format : {textFormat.get(), wordsFormat.get()}) {
        format->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
        format->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
        format->SetWordWrapping(DWRITE_WORD_WRAPPING_WRAP);
    }
    smallFormat->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
    smallFormat->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);

    // The bar's buttons, placed by layout().
    if (setup.kind == L"screen") {
        buttons.push_back({L"tab-screen", {}, L"The phone's screen", false, true, true, true});
        buttons.push_back({L"tab-apps", {}, L"Apps on this PC", false, false, setup.separate, true});
    }
    if (setup.sound) buttons.push_back({L"sound", {}, L"Sound here", false, setup.divert, true, true});
    if (setup.control && (setup.kind == L"screen" || setup.kind == L"app")) {
        buttons.push_back({L"back", {}, L"Back", true});
        buttons.push_back({L"home", {}, L"Home", true});
        buttons.push_back({L"recents", {}, L"Recent apps", true});
    }
    buttons.push_back({L"stop", {}, L"Stop"});
    return true;
}

void Mirror::releaseTargets() {
    if (d2dContext) d2dContext->SetTarget(nullptr);
    target = nullptr;
    outputView = nullptr;
}

/** Where the bar's buttons go for the window's width. */
void Mirror::layout() {
    float s = scale();
    float w = width / s;
    auto measure = [&](std::wstring const& text) {
        winrt::com_ptr<IDWriteTextLayout> laid;
        if (FAILED(writer->CreateTextLayout(text.c_str(), static_cast<UINT32>(text.size()), textFormat.get(), 1000, 100, laid.put()))) return 80.0f;
        DWRITE_TEXT_METRICS metrics{};
        laid->GetMetrics(&metrics);
        return metrics.widthIncludingTrailingWhitespace;
    };
    float right = w - SIDE;
    for (auto it = buttons.rbegin(); it != buttons.rend(); ++it) {
        auto& button = *it;
        if (button.id.rfind(L"tab-", 0) == 0) continue;
        float bw = button.round ? BUTTON : measure(button.label) + 28;
        button.rect = D2D1::RectF(right - bw, BAR_Y, right, BAR_Y + BUTTON);
        right -= bw + GAP;
        if (button.id == L"stop" || button.id == L"sound") right -= GAP;
    }
    // The tabs, from the left, while there is room for them.
    float left = SIDE;
    for (auto& button : buttons) {
        if (button.id.rfind(L"tab-", 0) != 0) continue;
        float bw = measure(button.label) + 24;
        button.rect = D2D1::RectF(left, BAR_Y, left + bw, BAR_Y + BUTTON);
        left += bw;
    }
    for (auto& button : buttons) {
        if (button.id.rfind(L"tab-", 0) == 0) button.visible = left + GAP * 2 <= right;
    }
}

void Mirror::draw() {
    HWND hwnd = window.load();
    if (!hwnd || !swapChain) return;
    RECT client;
    GetClientRect(hwnd, &client);
    UINT w = static_cast<UINT>(client.right - client.left), h = static_cast<UINT>(client.bottom - client.top);
    if (w == 0 || h == 0) return;
    if (w != width || h != height) {
        releaseTargets();
        if (FAILED(swapChain->ResizeBuffers(0, w, h, DXGI_FORMAT_UNKNOWN, 0))) return;
        width = w;
        height = h;
    }
    float dpi = scale() * 96.0f;
    if (!target) {
        winrt::com_ptr<IDXGISurface> surface;
        if (FAILED(swapChain->GetBuffer(0, IID_PPV_ARGS(surface.put())))) return;
        auto props = D2D1::BitmapProperties1(D2D1_BITMAP_OPTIONS_TARGET | D2D1_BITMAP_OPTIONS_CANNOT_DRAW,
                                             D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_IGNORE), dpi, dpi);
        if (FAILED(d2dContext->CreateBitmapFromDxgiSurface(surface.get(), &props, target.put()))) return;
    }
    d2dContext->SetTarget(target.get());
    d2dContext->SetDpi(dpi, dpi);
    layout();

    d2dContext->BeginDraw();
    drawChrome();
    d2dContext->EndDraw();

    // The picture, straight from NV12 into the window's pixels, by the graphics card.
    if (hasPicture && last) {
        bool remade = false;
        if (!processor || processorIn[0] != lastWidth || processorIn[1] != lastHeight || processorOut[0] != static_cast<int>(w) ||
            processorOut[1] != static_cast<int>(h)) {
            D3D11_TEXTURE2D_DESC kept{};
            last->GetDesc(&kept);
            D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
            content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
            content.InputWidth = kept.Width;
            content.InputHeight = kept.Height;
            content.OutputWidth = w;
            content.OutputHeight = h;
            content.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
            enumerator = nullptr;
            processor = nullptr;
            if (SUCCEEDED(videoDevice->CreateVideoProcessorEnumerator(&content, enumerator.put())) &&
                SUCCEEDED(videoDevice->CreateVideoProcessor(enumerator.get(), 0, processor.put()))) {
                processorIn[0] = lastWidth;
                processorIn[1] = lastHeight;
                processorOut[0] = static_cast<int>(w);
                processorOut[1] = static_cast<int>(h);
                D3D11_VIDEO_PROCESSOR_COLOR_SPACE in{};
                in.YCbCr_Matrix = 1; // BT.709
                in.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
                videoContext->VideoProcessorSetStreamColorSpace(processor.get(), 0, &in);
                D3D11_VIDEO_PROCESSOR_COLOR_SPACE out{};
                out.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
                videoContext->VideoProcessorSetOutputColorSpace(processor.get(), &out);
                videoContext->VideoProcessorSetStreamFrameFormat(processor.get(), 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
                videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.get(), 0, FALSE);
            } else {
                note(L"no video processor for the window", E_FAIL);
            }
            remade = true;
        }
        if (processor && (remade || !inputView)) {
            inputView = nullptr;
            D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC view{};
            view.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
            videoDevice->CreateVideoProcessorInputView(last.get(), enumerator.get(), &view, inputView.put());
        }
        if (processor && (remade || !outputView)) {
            outputView = nullptr;
            winrt::com_ptr<ID3D11Texture2D> back;
            if (SUCCEEDED(swapChain->GetBuffer(0, IID_PPV_ARGS(back.put())))) {
                D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC view{};
                view.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
                videoDevice->CreateVideoProcessorOutputView(back.get(), enumerator.get(), &view, outputView.put());
            }
        }
        if (processor && inputView && outputView) {
            auto rect = pictureRect();
            float s = scale();
            RECT dest{static_cast<LONG>(std::lround(rect.left * s)), static_cast<LONG>(std::lround(rect.top * s)), static_cast<LONG>(std::lround(rect.right * s)),
                      static_cast<LONG>(std::lround(rect.bottom * s))};
            RECT source{0, 0, lastWidth, lastHeight};
            videoContext->VideoProcessorSetStreamSourceRect(processor.get(), 0, TRUE, &source);
            videoContext->VideoProcessorSetStreamDestRect(processor.get(), 0, TRUE, &dest);
            videoContext->VideoProcessorSetOutputTargetRect(processor.get(), TRUE, &dest);
            videoContext->VideoProcessorSetStreamRotation(processor.get(), 0, rotation != 0,
                                                          static_cast<D3D11_VIDEO_PROCESSOR_ROTATION>(rotation / 90));
            if (auto mirroring = videoContext.try_as<ID3D11VideoContext1>()) mirroring->VideoProcessorSetStreamMirror(processor.get(), 0, mirrored, TRUE, FALSE);
            D3D11_VIDEO_PROCESSOR_STREAM stream{};
            stream.Enable = TRUE;
            stream.pInputSurface = inputView.get();
            HRESULT drawn = videoContext->VideoProcessorBlt(processor.get(), outputView.get(), 0, 1, &stream);
            if (FAILED(drawn)) note(L"the picture didn't draw", drawn);
        } else if (processor) {
            note(inputView ? L"no view of the window" : L"no view of the picture", E_FAIL);
        }
    }

    // Words over the picture: connecting, switching, or why it ended.
    if (!words.empty()) {
        d2dContext->BeginDraw();
        auto area = pictureArea();
        winrt::com_ptr<ID2D1SolidColorBrush> brush;
        winrt::com_ptr<IDWriteTextLayout> laid;
        float maxWidth = std::max(80.0f, (area.right - area.left) - 48);
        if (SUCCEEDED(writer->CreateTextLayout(words.c_str(), static_cast<UINT32>(words.size()), wordsFormat.get(), maxWidth, 400, laid.put()))) {
            DWRITE_TEXT_METRICS metrics{};
            laid->GetMetrics(&metrics);
            float cx = (area.left + area.right) / 2, cy = (area.top + area.bottom) / 2;
            float bw = metrics.width + 32, bh = metrics.height + 20;
            d2dContext->CreateSolidColorBrush(rgb(0x000000, hasPicture ? 0.7f : 0.0f), brush.put());
            d2dContext->FillRoundedRectangle(D2D1::RoundedRect(D2D1::RectF(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2), 10, 10), brush.get());
            brush = nullptr;
            d2dContext->CreateSolidColorBrush(TEXT, brush.put());
            d2dContext->DrawTextLayout(D2D1::Point2F(cx - maxWidth / 2, cy - 200), laid.get(), brush.get());
        }
        d2dContext->EndDraw();
    }
    HRESULT shown = swapChain->Present(0, 0);
    if (FAILED(shown)) note(L"the window didn't show", shown);
}

void Mirror::note(std::wstring const& what, HRESULT hr) {
    if (!noted.insert(what).second) return;
    wchar_t code[16];
    swprintf_s(code, L"%08X", static_cast<unsigned>(hr));
    bridge::log(L"mirror: " + what + L" (" + code + L")");
}

void Mirror::drawChrome() {
    auto& dc = *d2dContext;
    dc.Clear(BACKGROUND);
    winrt::com_ptr<ID2D1SolidColorBrush> brush;
    dc.CreateSolidColorBrush(FILL, brush.put());
    auto paint = [&](D2D1_COLOR_F color) { brush->SetColor(color); return brush.get(); };

    // The picture's ground: black, round-cornered as the device is.
    auto area = pictureArea();
    float radius = setup.kind == L"screen" ? 18.0f : 6.0f;
    dc.FillRoundedRectangle(D2D1::RoundedRect(area, radius, radius), paint(rgb(0x000000)));

    // The tabs: one pill, the chosen half lit.
    D2D1_RECT_F tabs{};
    bool anyTab = false;
    for (auto const& button : buttons) {
        if (button.id.rfind(L"tab-", 0) != 0 || !button.visible) continue;
        tabs = anyTab ? D2D1::RectF(tabs.left, tabs.top, button.rect.right, button.rect.bottom) : button.rect;
        anyTab = true;
    }
    if (anyTab) dc.FillRoundedRectangle(D2D1::RoundedRect(tabs, 8, 8), paint(FILL));

    for (auto const& button : buttons) {
        if (!button.visible) continue;
        bool tab = button.id.rfind(L"tab-", 0) == 0;
        bool hover = button.id == hovered && button.enabled;
        auto fill = tab ? (button.on ? SELECTED : hover ? HOVER : rgb(0, 0.0f))
                        : (button.id == L"sound" && button.on ? ACCENT : hover ? HOVER : FILL);
        auto inner = tab ? D2D1::RectF(button.rect.left + 2, button.rect.top + 2, button.rect.right - 2, button.rect.bottom - 2) : button.rect;
        float r = button.round ? BUTTON / 2 : tab ? 6.0f : 8.0f;
        if (fill.a > 0) dc.FillRoundedRectangle(D2D1::RoundedRect(inner, r, r), paint(fill));
        auto color = button.enabled ? TEXT : DISABLED;
        if (button.round) {
            drawIcon(button, color);
        } else {
            std::wstring label = button.id == L"sound" ? (button.on ? L"✓  " : L"") + button.label : button.label;
            dc.DrawTextW(label.c_str(), static_cast<UINT32>(label.size()), textFormat.get(), button.rect, paint(color));
        }
    }

    // The help, under the picture; and whatever it came through, on the right.
    float s = scale();
    float w = width / s, h = height / s;
    auto line = D2D1::RectF(SIDE + 2, h - BOTTOM, w - SIDE, h);
    smallFormat->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
    dc.DrawTextW(hint.c_str(), static_cast<UINT32>(hint.size()), smallFormat.get(), line, paint(SECONDARY));
    if (!setup.via.empty()) {
        smallFormat->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_TRAILING);
        dc.DrawTextW(setup.via.c_str(), static_cast<UINT32>(setup.via.size()), smallFormat.get(), line, paint(SECONDARY));
    }
}

/** A phone's own keys, as it draws them: Back a triangle, Home a circle, Recent apps a square. */
void Mirror::drawIcon(Button const& button, D2D1_COLOR_F color) {
    auto& dc = *d2dContext;
    winrt::com_ptr<ID2D1SolidColorBrush> brush;
    dc.CreateSolidColorBrush(color, brush.put());
    float cx = (button.rect.left + button.rect.right) / 2, cy = (button.rect.top + button.rect.bottom) / 2;
    float stroke = 1.6f;
    if (button.id == L"home") {
        dc.DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx, cy), 6, 6), brush.get(), stroke);
    } else if (button.id == L"recents") {
        dc.DrawRoundedRectangle(D2D1::RoundedRect(D2D1::RectF(cx - 5.5f, cy - 5.5f, cx + 5.5f, cy + 5.5f), 2, 2), brush.get(), stroke);
    } else {
        winrt::com_ptr<ID2D1PathGeometry> path;
        if (FAILED(d2d->CreatePathGeometry(path.put()))) return;
        winrt::com_ptr<ID2D1GeometrySink> sink;
        path->Open(sink.put());
        sink->BeginFigure(D2D1::Point2F(cx - 6, cy), D2D1_FIGURE_BEGIN_HOLLOW);
        sink->AddLine(D2D1::Point2F(cx + 5, cy - 6.5f));
        sink->AddLine(D2D1::Point2F(cx + 5, cy + 6.5f));
        sink->EndFigure(D2D1_FIGURE_END_CLOSED);
        sink->Close();
        dc.DrawGeometry(path.get(), brush.get(), stroke);
    }
}

} // namespace live
