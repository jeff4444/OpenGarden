// The phone's input as the PC's own: see inject.h.

#include "inject.h"

#include <cmath>
#include <map>

namespace live {

namespace {

struct Scan {
    unsigned short code;
    bool extended;
};

/** W3C KeyboardEvent codes to set 1 scancodes, by where keys are on the keyboard. */
std::map<std::wstring, Scan> const& scans() {
    static std::map<std::wstring, Scan> table = {
        {L"KeyA", {0x1E, false}}, {L"KeyB", {0x30, false}}, {L"KeyC", {0x2E, false}}, {L"KeyD", {0x20, false}}, {L"KeyE", {0x12, false}},
        {L"KeyF", {0x21, false}}, {L"KeyG", {0x22, false}}, {L"KeyH", {0x23, false}}, {L"KeyI", {0x17, false}}, {L"KeyJ", {0x24, false}},
        {L"KeyK", {0x25, false}}, {L"KeyL", {0x26, false}}, {L"KeyM", {0x32, false}}, {L"KeyN", {0x31, false}}, {L"KeyO", {0x18, false}},
        {L"KeyP", {0x19, false}}, {L"KeyQ", {0x10, false}}, {L"KeyR", {0x13, false}}, {L"KeyS", {0x1F, false}}, {L"KeyT", {0x14, false}},
        {L"KeyU", {0x16, false}}, {L"KeyV", {0x2F, false}}, {L"KeyW", {0x11, false}}, {L"KeyX", {0x2D, false}}, {L"KeyY", {0x15, false}},
        {L"KeyZ", {0x2C, false}},
        {L"Digit1", {0x02, false}}, {L"Digit2", {0x03, false}}, {L"Digit3", {0x04, false}}, {L"Digit4", {0x05, false}}, {L"Digit5", {0x06, false}},
        {L"Digit6", {0x07, false}}, {L"Digit7", {0x08, false}}, {L"Digit8", {0x09, false}}, {L"Digit9", {0x0A, false}}, {L"Digit0", {0x0B, false}},
        {L"Enter", {0x1C, false}}, {L"Escape", {0x01, false}}, {L"Backspace", {0x0E, false}}, {L"Tab", {0x0F, false}}, {L"Space", {0x39, false}},
        {L"Minus", {0x0C, false}}, {L"Equal", {0x0D, false}}, {L"BracketLeft", {0x1A, false}}, {L"BracketRight", {0x1B, false}},
        {L"Backslash", {0x2B, false}}, {L"Semicolon", {0x27, false}}, {L"Quote", {0x28, false}}, {L"Backquote", {0x29, false}},
        {L"Comma", {0x33, false}}, {L"Period", {0x34, false}}, {L"Slash", {0x35, false}}, {L"CapsLock", {0x3A, false}},
        {L"IntlBackslash", {0x56, false}}, {L"IntlRo", {0x73, false}}, {L"IntlYen", {0x7D, false}},
        {L"F1", {0x3B, false}}, {L"F2", {0x3C, false}}, {L"F3", {0x3D, false}}, {L"F4", {0x3E, false}}, {L"F5", {0x3F, false}},
        {L"F6", {0x40, false}}, {L"F7", {0x41, false}}, {L"F8", {0x42, false}}, {L"F9", {0x43, false}}, {L"F10", {0x44, false}},
        {L"F11", {0x57, false}}, {L"F12", {0x58, false}}, {L"F13", {0x64, false}}, {L"F14", {0x65, false}}, {L"F15", {0x66, false}},
        {L"F16", {0x67, false}}, {L"F17", {0x68, false}}, {L"F18", {0x69, false}}, {L"F19", {0x6A, false}}, {L"F20", {0x6B, false}},
        {L"PrintScreen", {0x37, true}}, {L"ScrollLock", {0x46, false}},
        {L"Insert", {0x52, true}}, {L"Home", {0x47, true}}, {L"PageUp", {0x49, true}}, {L"Delete", {0x53, true}}, {L"End", {0x4F, true}},
        {L"PageDown", {0x51, true}}, {L"ArrowRight", {0x4D, true}}, {L"ArrowLeft", {0x4B, true}}, {L"ArrowDown", {0x50, true}},
        {L"ArrowUp", {0x48, true}},
        {L"NumLock", {0x45, false}}, {L"NumpadDivide", {0x35, true}}, {L"NumpadMultiply", {0x37, false}}, {L"NumpadSubtract", {0x4A, false}},
        {L"NumpadAdd", {0x4E, false}}, {L"NumpadEnter", {0x1C, true}}, {L"NumpadDecimal", {0x53, false}}, {L"NumpadEqual", {0x59, false}},
        {L"Numpad0", {0x52, false}}, {L"Numpad1", {0x4F, false}}, {L"Numpad2", {0x50, false}}, {L"Numpad3", {0x51, false}},
        {L"Numpad4", {0x4B, false}}, {L"Numpad5", {0x4C, false}}, {L"Numpad6", {0x4D, false}}, {L"Numpad7", {0x47, false}},
        {L"Numpad8", {0x48, false}}, {L"Numpad9", {0x49, false}},
        {L"ShiftLeft", {0x2A, false}}, {L"ShiftRight", {0x36, false}}, {L"ControlLeft", {0x1D, false}}, {L"ControlRight", {0x1D, true}},
        {L"AltLeft", {0x38, false}}, {L"AltRight", {0x38, true}}, {L"MetaLeft", {0x5B, true}}, {L"MetaRight", {0x5C, true}},
        {L"ContextMenu", {0x5D, true}},
    };
    return table;
}

/** Keys Windows knows by meaning rather than place. */
std::map<std::wstring, unsigned short> const& virtuals() {
    static std::map<std::wstring, unsigned short> table = {
        {L"AudioVolumeUp", VK_VOLUME_UP}, {L"AudioVolumeDown", VK_VOLUME_DOWN}, {L"AudioVolumeMute", VK_VOLUME_MUTE},
        {L"MediaPlayPause", VK_MEDIA_PLAY_PAUSE}, {L"MediaTrackNext", VK_MEDIA_NEXT_TRACK}, {L"MediaTrackPrevious", VK_MEDIA_PREV_TRACK},
        {L"BrowserBack", VK_BROWSER_BACK}, {L"BrowserForward", VK_BROWSER_FORWARD},
    };
    return table;
}

/** A modifier the input track names, as the key that makes it. */
std::map<std::wstring, std::wstring> const& modifiers() {
    static std::map<std::wstring, std::wstring> table = {
        {L"shift", L"ShiftLeft"}, {L"ctrl", L"ControlLeft"}, {L"alt", L"AltLeft"}, {L"meta", L"MetaLeft"},
    };
    return table;
}

bool has(bridge::JsonObject const& o, wchar_t const* name) { return o.HasKey(name); }

std::mutex sinkLock;
std::function<void(std::vector<INPUT> const&)> sink;

void send(INPUT* inputs, UINT count) {
    {
        std::lock_guard<std::mutex> held(sinkLock);
        if (sink) {
            sink(std::vector<INPUT>(inputs, inputs + count));
            return;
        }
    }
    SendInput(count, inputs, sizeof(INPUT));
}

} // namespace

void Injector::sendTo(std::function<void(std::vector<INPUT> const&)> to) {
    std::lock_guard<std::mutex> held(sinkLock);
    sink = std::move(to);
}

void Injector::handle(bridge::JsonObject const& message) {
    std::lock_guard<std::mutex> held(lock);
    if (released) return;
    std::wstring t = bridge::text(message, L"t");
    // A window, not a whole display, is shared: what presses or types goes to it, so it comes in
    // front first, as it would if the person at the PC clicked it.
    std::wstring a = bridge::text(message, L"a");
    bool presses = ((t == L"mouse" || t == L"touch") && a == L"down") || (t == L"key" && a == L"down") || t == L"text";
    if (presses && forward) forward();
    if (t == L"mouse") mouse(message);
    else if (t == L"touch") touch(message);
    else if (t == L"scroll") scroll(message);
    else if (t == L"key") key(message);
    else if (t == L"text") text(bridge::text(message, L"s"));
    else if (t == L"nav") nav(bridge::text(message, L"k"));
}

/** Moves the pointer to the message's x and y, if it has them. */
bool Injector::moveTo(bridge::JsonObject const& message) {
    if (!has(message, L"x") || !has(message, L"y")) return false;
    RECT r = area();
    double x = std::clamp(bridge::number(message, L"x"), 0.0, 1.0);
    double y = std::clamp(bridge::number(message, L"y"), 0.0, 1.0);
    pointAt(r.left + x * std::max<LONG>(1, r.right - r.left - 1), r.top + y * std::max<LONG>(1, r.bottom - r.top - 1));
    return true;
}

/** The pointer to (x, y), in the virtual desktop's pixels. */
void Injector::pointAt(double px, double py) {
    // MOUSEEVENTF_VIRTUALDESK: 0 to 65535 across every display together.
    int vx = GetSystemMetrics(SM_XVIRTUALSCREEN), vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    int vw = std::max(2, GetSystemMetrics(SM_CXVIRTUALSCREEN)), vh = std::max(2, GetSystemMetrics(SM_CYVIRTUALSCREEN));
    INPUT input{};
    input.type = INPUT_MOUSE;
    input.mi.dx = static_cast<LONG>(std::lround((px - vx) * 65535.0 / (vw - 1)));
    input.mi.dy = static_cast<LONG>(std::lround((py - vy) * 65535.0 / (vh - 1)));
    input.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    send(&input, 1);
}

/**
 * The pointer into what the phone sees, if it is elsewhere: a press or a wheel without a place
 * goes where the pointer is, and that must be the shared window (or display), not whatever is
 * beside it on this PC's screen, which the phone doesn't show.
 */
void Injector::keepInside() {
    RECT r = area();
    if (r.right <= r.left || r.bottom <= r.top) return;
    POINT at = cursor();
    if (at.x >= r.left && at.x < r.right && at.y >= r.top && at.y < r.bottom) return;
    pointAt(std::clamp<LONG>(at.x, r.left, r.right - 1), std::clamp<LONG>(at.y, r.top, r.bottom - 1));
}

void Injector::button(std::wstring const& which, bool down) {
    INPUT input{};
    input.type = INPUT_MOUSE;
    std::wstring named = which == L"right" || which == L"middle" ? which : L"left";
    if (named == L"right") input.mi.dwFlags = down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;
    else if (named == L"middle") input.mi.dwFlags = down ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
    else input.mi.dwFlags = down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
    send(&input, 1);
    if (down) buttonsDown.insert(named);
    else buttonsDown.erase(named);
}

void Injector::mouse(bridge::JsonObject const& message) {
    if (moveTo(message)) {
        // Placed: inside what the phone sees already.
    } else if (has(message, L"dx") && has(message, L"dy")) {
        // Moved by so much (a phone's trackpad): from where the pointer is, and kept inside what
        // the phone sees, a picked window or a display; never out over the rest of this PC's
        // screen, where a press would land on something the phone doesn't show. Put there exactly,
        // so Windows' pointer speed doesn't change how far the phone's finger moves it.
        RECT r = area();
        POINT at = cursor();
        double x = at.x + bridge::number(message, L"dx"), y = at.y + bridge::number(message, L"dy");
        if (r.right > r.left && r.bottom > r.top) {
            x = std::clamp<double>(x, r.left, r.right - 1);
            y = std::clamp<double>(y, r.top, r.bottom - 1);
        }
        pointAt(x, y);
    } else {
        keepInside();
    }
    std::wstring a = bridge::text(message, L"a");
    if (a == L"down") button(bridge::text(message, L"b", L"left"), true);
    else if (a == L"up") button(bridge::text(message, L"b", L"left"), false);
}

/** A finger is the left button: down, dragged, up. */
void Injector::touch(bridge::JsonObject const& message) {
    moveTo(message);
    std::wstring a = bridge::text(message, L"a");
    if (a == L"down") button(L"left", true);
    else if (a == L"up" || a == L"cancel") button(L"left", false);
}

/** Lines, fractions kept until they make a whole step of the wheel; dy > 0 scrolls down. */
void Injector::scroll(bridge::JsonObject const& message) {
    if (!moveTo(message)) keepInside();
    scrollY += bridge::number(message, L"dy") * WHEEL_DELTA;
    scrollX += bridge::number(message, L"dx") * WHEEL_DELTA;
    int y = static_cast<int>(scrollY);
    int x = static_cast<int>(scrollX);
    scrollY -= y;
    scrollX -= x;
    if (y != 0) {
        INPUT input{};
        input.type = INPUT_MOUSE;
        input.mi.dwFlags = MOUSEEVENTF_WHEEL;
        // Windows' wheel counts up as positive.
        input.mi.mouseData = static_cast<DWORD>(-y);
        send(&input, 1);
    }
    if (x != 0) {
        INPUT input{};
        input.type = INPUT_MOUSE;
        input.mi.dwFlags = MOUSEEVENTF_HWHEEL;
        input.mi.mouseData = static_cast<DWORD>(x);
        send(&input, 1);
    }
}

void Injector::press(unsigned short scan, bool extended, bool down) {
    INPUT input{};
    input.type = INPUT_KEYBOARD;
    input.ki.wScan = scan;
    input.ki.dwFlags = KEYEVENTF_SCANCODE | (extended ? KEYEVENTF_EXTENDEDKEY : 0) | (down ? 0 : KEYEVENTF_KEYUP);
    send(&input, 1);
}

void Injector::key(bridge::JsonObject const& message) {
    std::wstring code = bridge::text(message, L"code");
    bool down = bridge::text(message, L"a") != L"up";
    if (auto found = virtuals().find(code); found != virtuals().end()) {
        INPUT input{};
        input.type = INPUT_KEYBOARD;
        input.ki.wVk = found->second;
        input.ki.dwFlags = down ? 0 : KEYEVENTF_KEYUP;
        send(&input, 1);
        if (down) virtualsDown.insert(found->second);
        else virtualsDown.erase(found->second);
        return;
    }
    auto found = scans().find(code);
    if (found == scans().end()) return;
    // Modifiers the key says are held, pressed here around it when they aren't already.
    if (down) {
        for (auto const& mod : bridge::texts(message, L"mods")) {
            auto key = modifiers().find(mod);
            if (key == modifiers().end() || key->second == code) continue;
            SHORT state = 0;
            if (mod == L"shift") state = GetAsyncKeyState(VK_SHIFT);
            else if (mod == L"ctrl") state = GetAsyncKeyState(VK_CONTROL);
            else if (mod == L"alt") state = GetAsyncKeyState(VK_MENU);
            else if (mod == L"meta") state = static_cast<SHORT>(GetAsyncKeyState(VK_LWIN) | GetAsyncKeyState(VK_RWIN));
            if (state & 0x8000) continue;
            auto scan = scans().at(key->second);
            press(scan.code, scan.extended, true);
            pressedForKey.insert(key->second);
        }
    }
    press(found->second.code, found->second.extended, down);
    if (down) keysDown.insert(code);
    else keysDown.erase(code);
    if (!down) {
        for (auto const& name : pressedForKey) {
            auto scan = scans().at(name);
            press(scan.code, scan.extended, false);
        }
        pressedForKey.clear();
    }
}

int Injector::releaseAll() {
    std::lock_guard<std::mutex> held(lock);
    released = true;
    int count = 0;
    // The keys first, then the modifiers pressed for them, as a person lets go of a shortcut.
    for (auto const& code : keysDown) {
        auto scan = scans().at(code);
        press(scan.code, scan.extended, false);
        count++;
    }
    keysDown.clear();
    for (auto const& name : pressedForKey) {
        auto scan = scans().at(name);
        press(scan.code, scan.extended, false);
        count++;
    }
    pressedForKey.clear();
    for (auto key : virtualsDown) {
        INPUT input{};
        input.type = INPUT_KEYBOARD;
        input.ki.wVk = key;
        input.ki.dwFlags = KEYEVENTF_KEYUP;
        send(&input, 1);
        count++;
    }
    virtualsDown.clear();
    for (auto const& which : std::set<std::wstring>(buttonsDown)) {
        button(which, false);
        count++;
    }
    buttonsDown.clear();
    return count;
}

/** Typed text, as one piece, whatever the PC's keyboard layout. */
void Injector::text(std::wstring const& text) {
    std::vector<INPUT> inputs;
    for (wchar_t unit : text) {
        for (bool down : {true, false}) {
            INPUT input{};
            input.type = INPUT_KEYBOARD;
            input.ki.wScan = unit;
            input.ki.dwFlags = KEYEVENTF_UNICODE | (down ? 0 : KEYEVENTF_KEYUP);
            inputs.push_back(input);
        }
    }
    if (!inputs.empty()) send(inputs.data(), static_cast<UINT>(inputs.size()));
}

void Injector::chord(std::initializer_list<unsigned short> keys) {
    std::vector<INPUT> inputs;
    for (auto key : keys) {
        INPUT input{};
        input.type = INPUT_KEYBOARD;
        input.ki.wVk = key;
        inputs.push_back(input);
    }
    for (auto it = std::rbegin(keys); it != std::rend(keys); ++it) {
        INPUT input{};
        input.type = INPUT_KEYBOARD;
        input.ki.wVk = *it;
        input.ki.dwFlags = KEYEVENTF_KEYUP;
        inputs.push_back(input);
    }
    send(inputs.data(), static_cast<UINT>(inputs.size()));
}

/** A phone's own keys, on a PC: Back is a browser's and Explorer's back. */
void Injector::nav(std::wstring const& key) {
    if (key == L"back") chord({VK_BROWSER_BACK});
    else if (key == L"home") chord({VK_LWIN, 'D'});
    else if (key == L"recents") chord({VK_LWIN, VK_TAB});
    else if (key == L"notifications") chord({VK_LWIN, 'N'});
    else if (key == L"volume_up") chord({VK_VOLUME_UP});
    else if (key == L"volume_down") chord({VK_VOLUME_DOWN});
}

std::wstring keyCode(unsigned scan, bool extended, unsigned short virtualKey) {
    for (auto const& [code, made] : virtuals()) {
        if (made == virtualKey) return code;
    }
    for (auto const& [code, made] : scans()) {
        if (made.code == scan && made.extended == extended) return code;
    }
    return L"";
}

} // namespace live
