// OpenGarden Media for Windows: the program that sends and shows live sessions (docs/PROTOCOL.md,
// "Live sessions (channel 17)"). This PC's screen to a phone, and later a phone's screen here. It
// is its own process, as on a Mac (mac/media), so an encoder's or a decoder's trouble never stalls
// the clipboard, the AirPods or the device pages; the app starts it when a session needs it. It
// makes no decisions: the app says what to send and show over the same bridge as the native layer
// (one JSON object a line), and the picture, sound and input go over each session's own
// connection, never through the app.

#include "capture.h"
#include "channel.h"
#include "convert.h"
#include "decoder.h"
#include "encoder.h"
#include "inject.h"
#include "mirror.h"
#include "opus.h"
#include "preview.h"
#include "screens.h"
#include "selftest.h"
#include "send.h"
#include "watch.h"
#include "webcam.h"

#include <mfapi.h>
#include <mfreadwrite.h>
#include <wincodec.h>
#include <wincrypt.h>
#include <timeapi.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <map>

namespace {

void print(std::string const& line) {
    std::string out = line + "\n";
    DWORD written = 0;
    HANDLE handle = GetStdHandle(STD_OUTPUT_HANDLE);
    if (handle && handle != INVALID_HANDLE_VALUE) WriteFile(handle, out.data(), static_cast<DWORD>(out.size()), &written, nullptr);
}

/**
 * `--test-encode <seconds> <file.h264>`: the main display captured and encoded as a session would
 * be (at most 1920 a side, 30 a second), into an Annex-B file, and what came out counted.
 */
int testEncode(int seconds, std::wstring const& path) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        auto gpu = live::Gpu::make();
        auto item = live::displayItem(MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY));
        auto size = item.Size();
        double scale = std::min(1.0, 1920.0 / std::max(size.Width, size.Height));
        int width = static_cast<int>(size.Width * scale) & ~1;
        int height = static_cast<int>(size.Height * scale) & ~1;
        print("display " + std::to_string(size.Width) + "x" + std::to_string(size.Height) + " on " + bridge::utf8(gpu->adapterName) +
              ", encoding " + std::to_string(width) + "x" + std::to_string(height));
        std::ofstream file(path, std::ios::binary);
        std::mutex counting;
        int pictures = 0, units = 0, keys = 0, configs = 0, keysWithConfig = 0;
        size_t bytes = 0;
        live::Converter converter(gpu, width, height);
        live::VideoEncoder encoder(gpu, width, height, 30, 8'000'000, [&](live::VideoEncoder::Unit&& unit) {
            std::lock_guard<std::mutex> held(counting);
            if (!unit.config.empty()) {
                configs++;
                file.write(reinterpret_cast<char const*>(unit.config.data()), static_cast<std::streamsize>(unit.config.size()));
            }
            file.write(reinterpret_cast<char const*>(unit.data.data()), static_cast<std::streamsize>(unit.data.size()));
            units++;
            bytes += unit.data.size();
            if (unit.key) {
                keys++;
                if (!unit.config.empty()) keysWithConfig++;
            }
        });
        print("encoder: " + bridge::utf8(encoder.name));
        live::Capture capture(gpu, item, [&](live::Picture const& picture) {
            {
                std::lock_guard<std::mutex> held(counting);
                pictures++;
            }
            encoder.encode(converter.convert(picture.texture, picture.width, picture.height), picture.pts);
        }, nullptr);
        capture.start();
        for (int s = 0; s < seconds * 10; s++) {
            Sleep(100);
            if (s == seconds * 5) encoder.keyFrame();
        }
        capture.stop();
        encoder.close();
        std::lock_guard<std::mutex> held(counting);
        print("captured " + std::to_string(pictures) + " pictures; encoded " + std::to_string(units) + " units, " + std::to_string(keys) +
              " key frames (" + std::to_string(keysWithConfig) + " with SPS/PPS), " + std::to_string(bytes / 1024) + " KB");
        return units > 0 && keys > 0 && keysWithConfig == keys ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/** `--test-forward <title>`: the window of that title brought in front from this background program, as for a phone's press; whether it came. */
int testForward(std::wstring const& title) {
    HWND window = FindWindowW(nullptr, title.c_str());
    if (!window) {
        print("no window of that title");
        return 2;
    }
    HWND before = GetForegroundWindow();
    live::bringForward(window);
    Sleep(200);
    HWND after = GetForegroundWindow();
    print(std::string("in front before: ") + (before == window ? "it" : "another") + "; after: " + (after == window ? "it" : "another"));
    return after == window ? 0 : 1;
}

/**
 * `--test-confine`: a phone's trackpad (moves by so much, presses without a place) on a window
 * shared from this PC: where the pointer is sent. Nothing reaches the PC's own input; what would is
 * recorded, and the pointer is a made-up one, starting well outside the window.
 */
int testConfine() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    std::vector<INPUT> sent;
    live::Injector::sendTo([&](std::vector<INPUT> const& inputs) { sent.insert(sent.end(), inputs.begin(), inputs.end()); });
    int vx = GetSystemMetrics(SM_XVIRTUALSCREEN), vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    int vw = std::max(2, GetSystemMetrics(SM_CXVIRTUALSCREEN)), vh = std::max(2, GetSystemMetrics(SM_CYVIRTUALSCREEN));
    // The window: a quarter of the main display, somewhere in its middle.
    RECT window{vx + vw / 4, vy + vh / 4, vx + vw / 2, vy + vh / 2};
    POINT pointer{vx + 5, vy + 5};
    live::Injector injector([&] { return window; }, nullptr, [&] { return pointer; });
    // What the pointer is sent to, in pixels, from the last absolute move; it is then there.
    auto landed = [&]() -> std::optional<POINT> {
        for (auto it = sent.rbegin(); it != sent.rend(); ++it) {
            if (it->type != INPUT_MOUSE || !(it->mi.dwFlags & MOUSEEVENTF_ABSOLUTE)) continue;
            POINT at{static_cast<LONG>(std::lround(vx + it->mi.dx * (vw - 1) / 65535.0)), static_cast<LONG>(std::lround(vy + it->mi.dy * (vh - 1) / 65535.0))};
            return at;
        }
        return std::nullopt;
    };
    auto inside = [&](POINT at) { return at.x >= window.left - 1 && at.x <= window.right && at.y >= window.top - 1 && at.y <= window.bottom; };
    auto feed = [&](wchar_t const* json) {
        bridge::JsonObject message;
        bridge::JsonObject::TryParse(json, message);
        injector.handle(message);
        if (auto at = landed()) pointer = *at;
    };
    bool good = true;
    // A small move with the pointer far outside: it comes to the window's edge, not 10 px on.
    feed(LR"({"t":"mouse","a":"move","dx":10,"dy":10})");
    auto first = landed();
    bool relativeLeft = std::none_of(sent.begin(), sent.end(), [](INPUT const& i) { return i.type == INPUT_MOUSE && (i.mi.dwFlags & MOUSEEVENTF_MOVE) && !(i.mi.dwFlags & MOUSEEVENTF_ABSOLUTE); });
    print(std::string("a move from outside: ") + (first && inside(*first) ? "into the window" : "NOT into the window") + (relativeLeft ? "" : ", and a relative move was sent"));
    good = good && first && inside(*first) && relativeLeft;
    // Moves inside go where they say; a long one stops at the far edge.
    POINT before = pointer;
    feed(LR"({"t":"mouse","a":"move","dx":40,"dy":30})");
    auto second = landed();
    bool exact = second && second->x == before.x + 40 && second->y == before.y + 30;
    feed(LR"({"t":"mouse","a":"move","dx":100000,"dy":100000})");
    auto third = landed();
    print(std::string("a move inside: ") + (exact ? "exactly as far" : "NOT exactly as far") + "; a very long one: " + (third && inside(*third) ? "stops at the edge" : "LEAVES the window"));
    good = good && exact && third && inside(*third);
    // The person moves the PC's own pointer away; then a press without a place: brought back first.
    pointer = POINT{vx + 3, vy + vh - 3};
    size_t mark = sent.size();
    feed(LR"({"t":"mouse","a":"down","b":"left"})");
    feed(LR"({"t":"mouse","a":"up","b":"left"})");
    bool movedFirst = sent.size() > mark && sent[mark].type == INPUT_MOUSE && (sent[mark].mi.dwFlags & MOUSEEVENTF_ABSOLUTE);
    auto pressedAt = landed();
    print(std::string("a press with the pointer away: ") + (movedFirst && pressedAt && inside(*pressedAt) ? "the pointer is brought into the window first" : "NOT brought in first"));
    good = good && movedFirst && pressedAt && inside(*pressedAt);
    live::Injector::sendTo(nullptr);
    return good ? 0 : 1;
}

/**
 * `--test-release`: a phone's input cut off mid-shortcut and mid-drag, then the session ended:
 * what the injector lets go of. Nothing reaches the PC's own input; what would is recorded.
 */
int testRelease() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    std::vector<INPUT> sent;
    live::Injector::sendTo([&](std::vector<INPUT> const& inputs) { sent.insert(sent.end(), inputs.begin(), inputs.end()); });
    bool good = true;
    {
        live::Injector injector([] { return RECT{0, 0, 1920, 1080}; });
        auto feed = [&](wchar_t const* json) {
            bridge::JsonObject message;
            bridge::JsonObject::TryParse(json, message);
            injector.handle(message);
        };
        // A key pressed and let go, then a shortcut (Alt+Tab) that never lets go, a drag, a key and a volume key held.
        feed(LR"({"t":"key","a":"down","code":"KeyB"})");
        feed(LR"({"t":"key","a":"up","code":"KeyB"})");
        bool altHeld = (GetAsyncKeyState(VK_MENU) & 0x8000) != 0;
        feed(LR"({"t":"key","a":"down","code":"Tab","mods":["alt"]})");
        feed(LR"({"t":"mouse","a":"down","b":"left"})");
        feed(LR"({"t":"key","a":"down","code":"KeyA"})");
        feed(LR"({"t":"key","a":"down","code":"AudioVolumeUp"})");
        size_t before = sent.size();
        int let = injector.releaseAll();
        std::vector<INPUT> released(sent.begin() + before, sent.end());
        int expected = altHeld ? 4 : 5;
        auto keyUp = [&](unsigned short scan) {
            return std::any_of(released.begin(), released.end(), [&](INPUT const& i) {
                return i.type == INPUT_KEYBOARD && i.ki.wScan == scan && (i.ki.dwFlags & KEYEVENTF_KEYUP) && (i.ki.dwFlags & KEYEVENTF_SCANCODE);
            });
        };
        bool tab = keyUp(0x0F), a = keyUp(0x1E), alt = altHeld || keyUp(0x38), b = !keyUp(0x30);
        bool volume = std::any_of(released.begin(), released.end(), [](INPUT const& i) {
            return i.type == INPUT_KEYBOARD && i.ki.wVk == VK_VOLUME_UP && (i.ki.dwFlags & KEYEVENTF_KEYUP);
        });
        bool left = std::any_of(released.begin(), released.end(), [](INPUT const& i) { return i.type == INPUT_MOUSE && (i.mi.dwFlags & MOUSEEVENTF_LEFTUP); });
        print("let go of " + std::to_string(let) + " (" + std::to_string(released.size()) + " inputs): Tab " + (tab ? "up" : "held") + ", KeyA " +
              (a ? "up" : "held") + ", Alt " + (alt ? "up" : "held") + ", volume " + (volume ? "up" : "held") + ", left button " + (left ? "up" : "held") +
              ", KeyB " + (b ? "not again" : "again"));
        good = let == expected && tab && a && alt && volume && left && b;
        // After the end, nothing more goes in, and nothing is let go twice.
        size_t after = sent.size();
        feed(LR"({"t":"key","a":"down","code":"KeyC"})");
        feed(LR"({"t":"mouse","a":"down","b":"right"})");
        int again = injector.releaseAll();
        print("after the end: " + std::to_string(sent.size() - after) + " inputs, " + std::to_string(again) + " let go again");
        good = good && sent.size() == after && again == 0;
    }
    live::Injector::sendTo(nullptr);
    return good ? 0 : 1;
}

/**
 * `--test-pinch`: a phone's window, off the screen, given Ctrl with the wheel as a touchpad's pinch
 * gives it: the two fingers it sends the phone, how far apart, and that they are let go.
 */
int testPinch() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    struct Touch {
        std::wstring name, a;
        int id;
        double x;
    };
    std::mutex lock;
    std::vector<Touch> got;
    live::Mirror::Setup setup;
    setup.title = L"OpenGarden pinch test";
    setup.kind = L"screen";
    setup.control = true;
    setup.hidden = true;
    live::Mirror::Events events;
    events.input = [&](std::wstring const& name, bridge::JsonObject const& fields) {
        std::lock_guard<std::mutex> held(lock);
        got.push_back({name, bridge::text(fields, L"a"), static_cast<int>(bridge::number(fields, L"id", -1)), bridge::number(fields, L"x", -1)});
    };
    auto mirror = std::make_unique<live::Mirror>(live::Gpu::make(), setup, events);
    mirror->format(1080, 2400, 0, false);
    HWND window = nullptr;
    for (int i = 0; i < 50 && !window; i++) {
        Sleep(100);
        window = FindWindowW(L"OpenGardenMirror", setup.title.c_str());
    }
    if (!window) {
        print("no window");
        return 1;
    }
    Sleep(300);
    RECT client;
    GetClientRect(window, &client);
    POINT middle{(client.left + client.right) / 2, (client.top + client.bottom) / 2};
    ClientToScreen(window, &middle);
    auto wheel = [&](int delta, bool ctrl) {
        PostMessageW(window, WM_MOUSEWHEEL, MAKEWPARAM(ctrl ? MK_CONTROL : 0, static_cast<WORD>(static_cast<short>(delta))), MAKELPARAM(middle.x, middle.y));
        Sleep(40);
    };
    auto take = [&] {
        std::lock_guard<std::mutex> held(lock);
        auto out = std::move(got);
        got.clear();
        return out;
    };
    auto describe = [](std::vector<Touch> const& touches) {
        std::map<std::string, int> counted;
        for (auto const& t : touches) counted[bridge::utf8(t.name) + (t.a.empty() ? "" : " " + bridge::utf8(t.a))]++;
        std::string out;
        for (auto const& [what, n] : counted) out += (out.empty() ? "" : ", ") + std::to_string(n) + " " + what;
        return out.empty() ? std::string("nothing") : out;
    };
    auto spread = [](std::vector<Touch> const& touches, std::wstring const& a) {
        double zero = -1, one = -1;
        for (auto const& t : touches) {
            if (t.name != L"touch" || t.a != a) continue;
            if (t.id == 0) zero = t.x;
            if (t.id == 1) one = t.x;
        }
        return zero < 0 || one < 0 ? -1.0 : one - zero;
    };
    bool good = true;
    // Apart three notches, together two, then let be: the fingers lift after a moment.
    for (int delta : {120, 120, 120, -120, -120}) wheel(delta, true);
    auto during = take();
    Sleep(500);
    auto after = take();
    double widest = 0;
    {
        // The widest the two fingers were, move by move.
        double zero = -1;
        for (auto const& t : during) {
            if (t.name != L"touch") continue;
            if (t.id == 0) zero = t.x;
            if (t.id == 1 && zero >= 0) widest = std::max(widest, t.x - zero);
        }
    }
    double start = spread(during, L"down"), end = spread(after, L"up");
    print("pinch: " + describe(during) + "; then " + describe(after));
    print("fingers apart: " + std::to_string(start).substr(0, 5) + " at first, " + std::to_string(widest).substr(0, 5) + " at the widest, " +
          std::to_string(end).substr(0, 5) + " when let go");
    good = good && start > 0.159 && start < 0.161 && widest > 0.21 && widest < 0.22 && end > 0.17 && end < 0.18;
    good = good && std::count_if(during.begin(), during.end(), [](Touch const& t) { return t.name == L"touch" && t.a == L"down"; }) == 2;
    good = good && std::count_if(after.begin(), after.end(), [](Touch const& t) { return t.name == L"touch" && t.a == L"up"; }) == 2;
    // The wheel alone scrolls, and a pinch the wheel interrupts lifts first.
    wheel(-120, false);
    auto plain = take();
    wheel(120, true);
    wheel(-120, false);
    auto interrupted = take();
    bool liftedFirst = interrupted.size() >= 5 && interrupted[interrupted.size() - 1].name == L"scroll" && interrupted[interrupted.size() - 2].a == L"up";
    print("the wheel alone: " + describe(plain) + "; a pinch then the wheel: " + describe(interrupted) + (liftedFirst ? ", lifted before the scroll" : ", NOT lifted first"));
    good = good && plain.size() == 1 && plain[0].name == L"scroll" && liftedFirst;
    // The window going to the back lets go at once.
    wheel(120, true);
    take();
    PostMessageW(window, WM_KILLFOCUS, 0, 0);
    Sleep(60);
    auto away = take();
    print("pinching, then the window to the back: " + describe(away) + " at once");
    good = good && std::count_if(away.begin(), away.end(), [](Touch const& t) { return t.name == L"touch" && t.a == L"up"; }) == 2;
    Sleep(400);
    auto later = take();
    good = good && later.empty();
    mirror->close(std::nullopt);
    mirror.reset();
    return good ? 0 : 1;
}

/**
 * `--test-camera-devices`: two webcam sessions one after the other, as a phone's camera feeds
 * OpenGarden Camera: this PC's screen encoded (as the phone would), and in each session decoded on
 * a graphics device of the session's own and put into the camera's meeting place as a session puts
 * them. The second must decode about as many as the first. (A staging texture kept from the first
 * session's device left the second's decoder with one picture; that showed with a phone's H.265
 * and Windows' HEVC decoder, checked live, not with the H.264 this PC can make here.)
 */
int testCameraDevices() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    wchar_t name[48];
    swprintf_s(name, L"OpenGardenCameraDevices%lu", GetCurrentProcessId());
    SetEnvironmentVariableW(L"OPENGARDEN_CAMERA_TEST", name);
    // The place, as the camera makes it.
    PSECURITY_DESCRIPTOR descriptor = nullptr;
    ConvertStringSecurityDescriptorToSecurityDescriptorW(camera::sddlFor(camera::processSid()).c_str(), SDDL_REVISION_1, &descriptor, nullptr);
    SECURITY_ATTRIBUTES security{sizeof(security), descriptor, FALSE};
    HANDLE section = CreateFileMappingW(INVALID_HANDLE_VALUE, &security, PAGE_READWRITE, 0, static_cast<DWORD>(sizeof(camera::Shared)), camera::testName().c_str());
    LocalFree(descriptor);
    auto* shared = section ? static_cast<camera::Shared*>(MapViewOfFile(section, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(camera::Shared))) : nullptr;
    if (!shared) {
        print("no meeting place");
        return 2;
    }
    std::memset(shared, 0, offsetof(camera::Shared, slots));
    shared->magic = camera::MAGIC;
    shared->version = camera::VERSION;
    InterlockedExchange64(&shared->alive, static_cast<LONG64>(GetTickCount64()));
    bool good = true;
    try {
        // The "phone": this PC's screen, 1280 wide, encoded on a device of its own.
        auto phone = live::Gpu::make();
        auto item = live::displayItem(MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY));
        auto size = item.Size();
        int width = 1280, height = static_cast<int>(1280.0 * size.Height / std::max(1, size.Width)) & ~1;
        live::Converter converter(phone, width, height);
        std::vector<int> decoded;
        for (int round = 1; round <= 2; round++) {
            auto gpu = live::Gpu::make();
            live::VideoDecoder decoder(gpu, live::VideoCodec::H264);
            std::mutex counting;
            int pictures = 0;
            live::VideoEncoder encoder(phone, width, height, 30, 4'000'000, [&](live::VideoEncoder::Unit&& unit) {
                std::lock_guard<std::mutex> held(counting);
                live::Bytes whole = unit.config;
                whole.insert(whole.end(), unit.data.begin(), unit.data.end());
                decoder.decode(whole, unit.pts, [&](live::VideoDecoder::Picture const& picture) {
                    pictures++;
                    live::cameraMeeting().put(*gpu, picture.texture, picture.subresource, picture.width, picture.height);
                });
            });
            live::Capture capture(phone, item, [&](live::Picture const& picture) {
                encoder.encode(converter.convert(picture.texture, picture.width, picture.height), picture.pts);
            }, nullptr);
            capture.start();
            Sleep(2500);
            capture.stop();
            encoder.close();
            std::lock_guard<std::mutex> held(counting);
            decoded.push_back(pictures);
            HRESULT removed = gpu->device->GetDeviceRemovedReason();
            print("session " + std::to_string(round) + " (a device of its own): " + std::to_string(pictures) + " pictures decoded and put, its device " +
                  (removed == S_OK ? "sound" : "BROKEN"));
            good = good && removed == S_OK;
        }
        // The screen may be still (a picture a second, or fewer): the second must keep up with the first.
        good = good && decoded[0] > 1 && decoded[1] * 2 >= decoded[0];
        print("the camera's place holds " + std::to_string(InterlockedCompareExchange64(&shared->written, 0, 0)) + " pictures in all");
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
        good = false;
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
        good = false;
    }
    live::cameraMeeting().close();
    UnmapViewOfFile(shared);
    CloseHandle(section);
    return good ? 0 : 1;
}

/**
 * `--test-camera-others`: whether another person signed in at this PC could open this person's
 * camera's meeting place (security #8). Another account is stood in for by this person's own token
 * with their SID made deny-only (CreateRestrictedToken): it keeps everything else a signed-in
 * person has (Interactive, Users, Everyone), which is what the place used to let in.
 *
 * - A place made as the camera makes it now (sddlFor this person) and one made as it was before
 *   (Interactive users let in): this person opens both; the stand-in opens only the old.
 * - The camera's own, if an app is reading it now (Global, under this person's SID): this person
 *   opens it, the stand-in can't; and the old shared name isn't there.
 */
int testCameraOthers() {
    std::wstring self = camera::processSid();
    print("this person: " + std::string(camera::personSid(self) ? "a person's account" : "NOT a person's account"));
    HANDLE token = nullptr, restricted = nullptr, stand = nullptr;
    OpenProcessToken(GetCurrentProcess(), TOKEN_DUPLICATE | TOKEN_QUERY | TOKEN_ASSIGN_PRIMARY | TOKEN_IMPERSONATE, &token);
    DWORD size = 0;
    GetTokenInformation(token, TokenUser, nullptr, 0, &size);
    std::string user(size, '\0');
    GetTokenInformation(token, TokenUser, user.data(), size, &size);
    SID_AND_ATTRIBUTES disable{reinterpret_cast<TOKEN_USER*>(user.data())->User.Sid, 0};
    if (!CreateRestrictedToken(token, 0, 1, &disable, 0, nullptr, 0, nullptr, &restricted) ||
        !DuplicateToken(restricted, SecurityImpersonation, &stand)) {
        print("couldn't make the stand-in token");
        return 2;
    }
    auto opens = [&](std::wstring const& name, bool asOther) {
        if (asOther && !SetThreadToken(nullptr, stand)) return std::string("couldn't impersonate");
        HANDLE section = OpenFileMappingW(FILE_MAP_READ | FILE_MAP_WRITE, FALSE, name.c_str());
        DWORD error = GetLastError();
        if (asOther) RevertToSelf();
        if (section) {
            CloseHandle(section);
            return std::string("opens");
        }
        return error == ERROR_ACCESS_DENIED ? std::string("denied") : error == ERROR_FILE_NOT_FOUND ? std::string("not there") : "error " + std::to_string(error);
    };
    auto made = [](std::wstring const& name, std::wstring const& sddl) {
        PSECURITY_DESCRIPTOR descriptor = nullptr;
        ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl.c_str(), SDDL_REVISION_1, &descriptor, nullptr);
        SECURITY_ATTRIBUTES security{sizeof(security), descriptor, FALSE};
        HANDLE section = CreateFileMappingW(INVALID_HANDLE_VALUE, &security, PAGE_READWRITE, 0, 4096, name.c_str());
        if (descriptor) LocalFree(descriptor);
        return section;
    };
    wchar_t tag[32];
    swprintf_s(tag, L"%lu", GetCurrentProcessId());
    std::wstring now = std::wstring(L"Local\\OpenGardenCameraTestNow") + tag, before = std::wstring(L"Local\\OpenGardenCameraTestBefore") + tag;
    HANDLE a = made(now, camera::sddlFor(self));
    HANDLE b = made(before, L"D:(A;;GA;;;SY)(A;;GA;;;LS)(A;;GRGW;;;IU)S:(ML;;NWNR;;;ME)");
    std::string nowSelf = opens(now, false), nowOther = opens(now, true), beforeSelf = opens(before, false), beforeOther = opens(before, true);
    print("as the camera makes it now: this person " + nowSelf + ", another person " + nowOther);
    print("as it was made before (interactive users let in): this person " + beforeSelf + ", another person " + beforeOther);
    bool good = nowSelf == "opens" && nowOther == "denied" && beforeSelf == "opens" && beforeOther == "opens";
    CloseHandle(a);
    CloseHandle(b);
    std::string realSelf = opens(camera::sectionName(self), false), realOther = opens(camera::sectionName(self), true);
    std::string old = opens(L"Global\\OpenGardenCamera", false);
    print("OpenGarden Camera's own (while an app reads it): this person " + realSelf + ", another person " + realOther + "; the old shared one: " + old);
    if (realSelf == "opens") good = good && realOther == "denied";
    CloseHandle(stand);
    CloseHandle(restricted);
    CloseHandle(token);
    return good ? 0 : 1;
}

/** `--test-sizes`: this PC's encoder set up at sizes a window might have; which it takes. */
int testSizes() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    auto gpu = live::Gpu::make();
    int taken = 0, tried = 0;
    for (auto [w, h] : {std::pair{1920, 1200}, std::pair{1366, 892}, std::pair{1364, 890}, std::pair{1000, 750}, std::pair{998, 746}, std::pair{1918, 1078},
                        std::pair{802, 602}, std::pair{1280, 720}, std::pair{1152, 864}, std::pair{1910, 1074}, std::pair{640, 482}, std::pair{1920, 1072}, std::pair{128, 128}, std::pair{128, 720}, std::pair{1280, 128}, std::pair{2880, 1800}, std::pair{4096, 2160}}) {
        tried++;
        try {
            live::VideoEncoder encoder(gpu, w, h, 60, 8'000'000, nullptr);
            encoder.close();
            taken++;
            print(std::to_string(w) + "x" + std::to_string(h) + ": taken");
        } catch (winrt::hresult_error const& e) {
            print(std::to_string(w) + "x" + std::to_string(h) + ": refused (" + bridge::utf8(std::wstring(e.message())) + ")");
        } catch (std::exception const& e) {
            print(std::to_string(w) + "x" + std::to_string(h) + ": refused (" + e.what() + ")");
        }
    }
    return taken == tried ? 0 : 1;
}

/**
 * `--test-decode <seconds>`: the main display encoded as a session would be, and each access unit
 * decoded again at once, as a phone's would be here: what came out counted and timed, and which
 * codecs this PC decodes.
 */
int testDecode(int seconds) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        print(std::string("decodes h264: ") + (live::VideoDecoder::can(live::VideoCodec::H264) ? "yes" : "no") +
              ", h265: " + (live::VideoDecoder::can(live::VideoCodec::H265) ? "yes" : "no"));
        auto gpu = live::Gpu::make();
        auto item = live::displayItem(MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY));
        auto size = item.Size();
        double scale = std::min(1.0, 1920.0 / std::max(size.Width, size.Height));
        int width = static_cast<int>(size.Width * scale) & ~1;
        int height = static_cast<int>(size.Height * scale) & ~1;
        live::VideoDecoder decoder(gpu, live::VideoCodec::H264);
        print("decoder: " + bridge::utf8(decoder.name) + (decoder.onGpu ? " (on the graphics card)" : " (in memory)"));
        std::mutex counting;
        int units = 0, pictures = 0, refused = 0, wrongSize = 0, callsWithPicture = 0;
        int64_t spent = 0, slowest = 0;
        std::string seen;
        live::Converter converter(gpu, width, height);
        live::VideoEncoder encoder(gpu, width, height, 30, 8'000'000, [&](live::VideoEncoder::Unit&& unit) {
            std::lock_guard<std::mutex> held(counting);
            live::Bytes whole = unit.config;
            whole.insert(whole.end(), unit.data.begin(), unit.data.end());
            units++;
            int64_t began = live::nowMicroseconds();
            int before = pictures;
            bool taken = decoder.decode(whole, unit.pts, [&](live::VideoDecoder::Picture const& picture) {
                pictures++;
                if (picture.width != width || picture.height != height) wrongSize++;
                seen = std::to_string(picture.width) + "x" + std::to_string(picture.height);
            });
            int64_t took = live::nowMicroseconds() - began;
            spent += took;
            slowest = std::max(slowest, took);
            if (!taken) refused++;
            if (pictures > before) callsWithPicture++;
        });
        live::Capture capture(gpu, item, [&](live::Picture const& picture) {
            encoder.encode(converter.convert(picture.texture, picture.width, picture.height), picture.pts);
        }, nullptr);
        capture.start();
        Sleep(seconds * 1000);
        capture.stop();
        encoder.close();
        std::lock_guard<std::mutex> held(counting);
        print("encoded " + std::to_string(units) + " units; decoded " + std::to_string(pictures) + " pictures of " + seen + ", " +
              std::to_string(refused) + " refused, " + std::to_string(wrongSize) + " of the wrong size, " + std::to_string(callsWithPicture) +
              " as soon as fed (none held back); decode " +
              std::to_string(units ? spent / units / 1000.0 : 0.0).substr(0, 4) + " ms a unit on average, slowest " + std::to_string(slowest / 1000) + " ms");
        return pictures > 0 && refused == 0 && wrongSize == 0 && callsWithPicture + 1 >= units ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-decode-file <file> <h264|h265> [width height]`: an Annex-B file decoded as a phone's
 * stream would be here, a picture at a time, the codec setup kept apart and put before each key
 * frame as a session's CONFIG frames are.
 */
/** A JPEG's size, from base64 (WIC reads its header). */
std::pair<UINT, UINT> jpegSize(std::string const& base64) {
    DWORD length = 0;
    CryptStringToBinaryA(base64.c_str(), static_cast<DWORD>(base64.size()), CRYPT_STRING_BASE64, nullptr, &length, nullptr, nullptr);
    std::vector<BYTE> bytes(length);
    if (!CryptStringToBinaryA(base64.c_str(), static_cast<DWORD>(base64.size()), CRYPT_STRING_BASE64, bytes.data(), &length, nullptr, nullptr)) return {0, 0};
    auto wic = winrt::create_instance<IWICImagingFactory>(CLSID_WICImagingFactory);
    winrt::com_ptr<IWICStream> stream;
    wic->CreateStream(stream.put());
    stream->InitializeFromMemory(bytes.data(), length);
    winrt::com_ptr<IWICBitmapDecoder> decoder;
    if (FAILED(wic->CreateDecoderFromStream(stream.get(), nullptr, WICDecodeMetadataCacheOnDemand, decoder.put()))) return {0, 0};
    winrt::com_ptr<IWICBitmapFrameDecode> frame;
    decoder->GetFrame(0, frame.put());
    UINT w = 0, h = 0;
    frame->GetSize(&w, &h);
    return {w, h};
}

int testDecodeFile(std::wstring const& path, std::wstring const& codec, int width, int height, bool turn) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        std::ifstream file(path, std::ios::binary);
        live::Bytes all((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
        bool h265 = codec == L"h265";
        // The NAL units, and which are pictures (VCL) and which the setup.
        std::vector<std::pair<size_t, size_t>> nals;
        for (size_t i = 0; i + 3 <= all.size(); i++) {
            if (all[i] == 0 && all[i + 1] == 0 && all[i + 2] == 1) {
                if (!nals.empty()) nals.back().second = i - nals.back().first;
                nals.push_back({i + 3, 0});
                i += 2;
            }
        }
        if (!nals.empty()) nals.back().second = all.size() - nals.back().first;
        auto type = [&](std::pair<size_t, size_t> const& nal) { return h265 ? (all[nal.first] >> 1) & 0x3F : all[nal.first] & 0x1F; };
        auto isSetup = [&](int t) { return h265 ? (t >= 32 && t <= 34) : (t == 7 || t == 8); };
        auto isPicture = [&](int t) { return h265 ? t < 32 : (t >= 1 && t <= 5); };
        auto isKey = [&](int t) { return h265 ? (t >= 16 && t <= 21) : t == 5; };
        auto gpu = live::Gpu::make();
        live::VideoDecoder decoder(gpu, h265 ? live::VideoCodec::H265 : live::VideoCodec::H264, width, height);
        print("decoder: " + bridge::utf8(decoder.name) + (decoder.onGpu ? " (on the graphics card)" : " (in memory)"));
        // With [turn]: the preview output too, its pictures' sizes noted, the phone turned (rotation
        // 0, then 90) half way, as a camera preview's format says mid-session.
        std::vector<std::pair<UINT, UINT>> before, after;
        bool turned = false;
        std::unique_ptr<live::Previewer> previewer;
        if (turn) {
            previewer = std::make_unique<live::Previewer>(gpu, 0, [&](std::string const& jpeg) { (turned ? after : before).push_back(jpegSize(jpeg)); });
            previewer->format(0, false);
        }
        live::Bytes config, unit;
        bool key = false, waiting = true;
        int units = 0, pictures = 0, refused = 0, sameCall = 0;
        std::string seen;
        int64_t pts = 0;
        auto put = [&](live::Bytes& into, std::pair<size_t, size_t> const& nal) {
            static uint8_t const start[] = {0, 0, 0, 1};
            into.insert(into.end(), start, start + 4);
            into.insert(into.end(), all.begin() + static_cast<std::ptrdiff_t>(nal.first), all.begin() + static_cast<std::ptrdiff_t>(nal.first + nal.second));
        };
        for (auto const& nal : nals) {
            if (nal.second == 0) continue;
            int t = type(nal);
            if (isSetup(t)) {
                if (!unit.empty() || key) config.clear();
                put(config, nal);
                continue;
            }
            put(unit, nal);
            if (!isPicture(t)) continue;
            key = key || isKey(t);
            if (waiting && !key) {
                unit.clear();
                continue;
            }
            live::Bytes given = key ? config : live::Bytes();
            given.insert(given.end(), unit.begin(), unit.end());
            units++;
            int before = pictures;
            if (previewer && !turned && units > 45) {
                turned = true;
                previewer->format(90, false);
            }
            bool taken = decoder.decode(given, pts, [&](live::VideoDecoder::Picture const& picture) {
                pictures++;
                seen = std::to_string(picture.width) + "x" + std::to_string(picture.height);
                if (previewer) previewer->offer(picture);
            });
            if (pictures > before) sameCall++;
            if (!taken) {
                refused++;
                waiting = true;
                decoder.flush();
            } else if (key) {
                waiting = false;
            }
            pts += 33'333;
            unit.clear();
            key = false;
        }
        print("fed " + std::to_string(units) + " pictures; decoded " + std::to_string(pictures) + " of " + seen + ", " + std::to_string(sameCall) +
              " as soon as fed, " + std::to_string(refused) + " refused");
        if (turn) {
            auto shape = [](std::vector<std::pair<UINT, UINT>> const& sizes) {
                std::map<std::string, int> counted;
                for (auto [w, h] : sizes) counted[std::to_string(w) + "x" + std::to_string(h)]++;
                std::string out;
                for (auto const& [size, n] : counted) out += (out.empty() ? "" : ", ") + std::to_string(n) + " at " + size;
                return out.empty() ? std::string("none") : out;
            };
            print("previews upright (rotation 0): " + shape(before) + "; turned (rotation 90): " + shape(after));
            bool good = !before.empty() && !after.empty();
            for (auto [w, h] : before) good = good && h > w;
            for (auto [w, h] : after) good = good && w > h;
            return pictures > 0 && refused == 0 && good ? 0 : 1;
        }
        return pictures > 0 && refused == 0 ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-opus <file.opus>`: an Ogg Opus file's packets decoded as a session's would be: the
 * OpusHead first, as its codec setup, then each packet. Says how much sound came out, and how loud.
 */
int testOpus(std::wstring const& path) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        std::ifstream file(path, std::ios::binary);
        live::Bytes all((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
        std::vector<live::Bytes> packets;
        live::Bytes partial;
        size_t at = 0;
        while (at + 27 <= all.size() && std::memcmp(all.data() + at, "OggS", 4) == 0) {
            int segments = all[at + 26];
            size_t data = at + 27 + segments;
            for (int i = 0; i < segments && data <= all.size(); i++) {
                int lace = all[at + 27 + i];
                partial.insert(partial.end(), all.begin() + static_cast<std::ptrdiff_t>(data), all.begin() + static_cast<std::ptrdiff_t>(data + lace));
                data += lace;
                if (lace < 255) {
                    packets.push_back(partial);
                    partial.clear();
                }
            }
            at = data;
        }
        if (packets.size() < 3) {
            print("not an Ogg Opus file");
            return 1;
        }
        print(std::string("decodes opus: ") + (live::OpusDecoder::can() ? "yes" : "no"));
        live::OpusDecoder decoder(2, live::OpusDecoder::findHead(packets[0]));
        std::vector<int16_t> out;
        int refused = 0;
        for (size_t i = 2; i < packets.size(); i++) {
            if (!decoder.decode(packets[i], out)) refused++;
        }
        double sum = 0;
        for (auto v : out) sum += static_cast<double>(v) * v;
        double rms = out.empty() ? 0 : std::sqrt(sum / out.size());
        size_t frames = out.size() / static_cast<size_t>(decoder.channels());
        print("packets " + std::to_string(packets.size() - 2) + ", " + std::to_string(refused) + " refused; " + std::to_string(frames) + " frames (" +
              std::to_string(frames / 48) + " ms) in " + std::to_string(decoder.channels()) + " channels, loudness " + std::to_string(static_cast<int>(rms)));
        return refused == 0 && frames > 0 && rms > 100 ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-camera <opengarden-camera.dll> [width height]`: OpenGarden Camera's media source made
 * from the DLL in this process (nothing registered) and read as an app reads a camera, through
 * Media Foundation's source reader: two seconds of the still card, three of pictures put in the
 * meeting place as Media puts a phone's, then the card again. Says what came, how fast, and that
 * each part was what it should be.
 */
int testCamera(std::wstring const& dll, int width, int height) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    // Apart from the camera Windows may be running: a meeting place of the test's own.
    SetEnvironmentVariableW(L"OPENGARDEN_CAMERA_TEST", (L"OpenGardenCameraTest" + std::to_wstring(GetCurrentProcessId())).c_str());
    try {
        live::startMediaFoundation();
        HMODULE module = LoadLibraryW(dll.c_str());
        if (!module) {
            print("no DLL there");
            return 1;
        }
        using GetClassObject = HRESULT(STDAPICALLTYPE*)(REFCLSID, REFIID, void**);
        auto getClass = reinterpret_cast<GetClassObject>(GetProcAddress(module, "DllGetClassObject"));
        winrt::com_ptr<IClassFactory> factory;
        winrt::check_hresult(getClass(camera::CLSID_SOURCE, IID_PPV_ARGS(factory.put())));
        winrt::com_ptr<IMFActivate> activate;
        winrt::check_hresult(factory->CreateInstance(nullptr, IID_PPV_ARGS(activate.put())));
        winrt::com_ptr<IMFMediaSource> source;
        winrt::check_hresult(activate->ActivateObject(IID_PPV_ARGS(source.put())));
        // As Windows' Frame Server does: the activation object let go of once it gave the source.
        activate = nullptr;
        factory = nullptr;
        winrt::com_ptr<IMFSourceReader> reader;
        winrt::check_hresult(MFCreateSourceReaderFromMediaSource(source.get(), nullptr, reader.put()));
        std::string offered;
        for (DWORD i = 0;; i++) {
            winrt::com_ptr<IMFMediaType> type;
            if (FAILED(reader->GetNativeMediaType(0, i, type.put()))) break;
            UINT32 w = 0, h = 0, n = 0, d = 0;
            MFGetAttributeSize(type.get(), MF_MT_FRAME_SIZE, &w, &h);
            MFGetAttributeRatio(type.get(), MF_MT_FRAME_RATE, &n, &d);
            offered += (offered.empty() ? "" : ", ") + std::to_string(w) + "x" + std::to_string(h) + "@" + std::to_string(d ? n / d : 0);
        }
        print("offers " + offered);
        winrt::com_ptr<IMFMediaType> wanted;
        for (DWORD i = 0;; i++) {
            winrt::com_ptr<IMFMediaType> type;
            if (FAILED(reader->GetNativeMediaType(0, i, type.put()))) break;
            UINT32 w = 0, h = 0;
            MFGetAttributeSize(type.get(), MF_MT_FRAME_SIZE, &w, &h);
            if (static_cast<int>(w) == width && static_cast<int>(h) == height) wanted = type;
        }
        if (!wanted) {
            print("not offered at that size");
            return 1;
        }
        winrt::check_hresult(reader->SetCurrentMediaType(0, nullptr, wanted.get()));

        live::CameraMeeting meeting;
        std::vector<uint8_t> grey(static_cast<size_t>(width) * height * 3 / 2, 128);
        std::fill(grey.begin(), grey.begin() + static_cast<std::ptrdiff_t>(width) * height, static_cast<uint8_t>(200));
        int64_t began = live::nowMicroseconds();
        // What each sample was: the card (green: its top left's Y is about 100) or a fed picture (Y 200).
        int cards[3] = {0, 0, 0}, fed[3] = {0, 0, 0}, wrongSize = 0, failed = 0;
        bool readersSeen = false;
        std::atomic<bool> feeding{false}, done{false};
        // 30 a second, as a phone's camera sends (a fine timer: Windows' own tick is 15.6 ms).
        timeBeginPeriod(1);
        std::thread feeder([&] {
            while (!done) {
                if (feeding) meeting.put(grey.data(), width, height);
                Sleep(33);
            }
        });
        while (live::nowMicroseconds() - began < 7'500'000) {
            int64_t at = live::nowMicroseconds() - began;
            int part = at < 2'000'000 ? 0 : at < 5'000'000 ? 1 : 2;
            feeding = part == 1;
            DWORD index = 0, flags = 0;
            LONGLONG time = 0;
            winrt::com_ptr<IMFSample> sample;
            if (FAILED(reader->ReadSample(0, 0, &index, &flags, &time, sample.put())) || !sample) {
                failed++;
                continue;
            }
            auto readers = meeting.readers();
            if (readers.count == 1 && readers.width == width && readers.height == height) readersSeen = true;
            winrt::com_ptr<IMFMediaBuffer> buffer;
            sample->ConvertToContiguousBuffer(buffer.put());
            BYTE* bytes = nullptr;
            DWORD length = 0;
            buffer->Lock(&bytes, nullptr, &length);
            if (length < static_cast<DWORD>(width * height * 3 / 2)) wrongSize++;
            int y = bytes[static_cast<size_t>(10) * width + 10];
            buffer->Unlock();
            if (y > 180) fed[part]++;
            else if (y > 60 && y < 140) cards[part]++;
        }
        done = true;
        feeder.join();
        timeEndPeriod(1);
        source->Shutdown();
        auto shown = [](int c, int f) { return std::to_string(c) + " card, " + std::to_string(f) + " fed"; };
        print("0-2 s, nothing fed: " + shown(cards[0], fed[0]) + "; 2-5 s, fed at 30 a second: " + shown(cards[1], fed[1]) +
              "; 5-7.5 s, nothing again: " + shown(cards[2], fed[2]));
        print(std::to_string(wrongSize) + " of the wrong size, " + std::to_string(failed) + " failed reads; readers said " +
              (readersSeen ? "1 at " + std::to_string(width) + "x" + std::to_string(height) : std::string("nothing")));
        // The card at about 30 a second when nothing is fed; the fed pictures, with at most the half
        // second's card at each change.
        bool good = cards[0] >= 54 && fed[0] == 0 && fed[1] >= 80 && cards[2] >= 54 && wrongSize == 0 && readersSeen;
        return good ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-camera-device [seconds] [width height]`: OpenGarden Camera found among this PC's cameras
 * (as installed, and made by a running Media) and read as an app reads it: how many pictures came,
 * how fast, at what size, and how many were the still card and how many a phone's.
 */
int testCameraDevice(int seconds, int width, int height) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        live::startMediaFoundation();
        winrt::com_ptr<IMFAttributes> asked;
        MFCreateAttributes(asked.put(), 1);
        asked->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
        IMFActivate** found = nullptr;
        UINT32 count = 0;
        winrt::check_hresult(MFEnumDeviceSources(asked.get(), &found, &count));
        winrt::com_ptr<IMFActivate> ours;
        std::string names;
        for (UINT32 i = 0; i < count; i++) {
            wchar_t* name = nullptr;
            UINT32 length = 0;
            if (SUCCEEDED(found[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, &name, &length))) {
                names += (names.empty() ? "" : ", ") + bridge::utf8(name);
                if (std::wstring(name).rfind(camera::NAME, 0) == 0) ours.copy_from(found[i]); // "OpenGarden Camera (Windows Virtual Camera)"
                CoTaskMemFree(name);
            }
            found[i]->Release();
        }
        CoTaskMemFree(found);
        print("cameras: " + names);
        if (!ours) {
            print("OpenGarden Camera isn't among them");
            return 1;
        }
        winrt::com_ptr<IMFMediaSource> source;
        winrt::check_hresult(ours->ActivateObject(IID_PPV_ARGS(source.put())));
        winrt::com_ptr<IMFSourceReader> reader;
        winrt::check_hresult(MFCreateSourceReaderFromMediaSource(source.get(), nullptr, reader.put()));
        winrt::com_ptr<IMFMediaType> wanted;
        for (DWORD i = 0;; i++) {
            winrt::com_ptr<IMFMediaType> type;
            if (FAILED(reader->GetNativeMediaType(0, i, type.put()))) break;
            UINT32 w = 0, h = 0;
            MFGetAttributeSize(type.get(), MF_MT_FRAME_SIZE, &w, &h);
            GUID subtype{};
            type->GetGUID(MF_MT_SUBTYPE, &subtype);
            if (static_cast<int>(w) == width && static_cast<int>(h) == height && subtype == MFVideoFormat_NV12) wanted = type;
        }
        if (!wanted) {
            print("not offered at that size");
            return 1;
        }
        winrt::check_hresult(reader->SetCurrentMediaType(0, nullptr, wanted.get()));
        int64_t began = live::nowMicroseconds(), firstAt = 0;
        int samples = 0, cards = 0, fed = 0, wrongSize = 0, failed = 0;
        while (live::nowMicroseconds() - began < static_cast<int64_t>(seconds) * 1'000'000) {
            DWORD index = 0, flags = 0;
            LONGLONG time = 0;
            winrt::com_ptr<IMFSample> sample;
            if (FAILED(reader->ReadSample(0, 0, &index, &flags, &time, sample.put())) || !sample) {
                failed++;
                continue;
            }
            if (!samples++) firstAt = live::nowMicroseconds() - began;
            winrt::com_ptr<IMFMediaBuffer> buffer;
            sample->ConvertToContiguousBuffer(buffer.put());
            BYTE* bytes = nullptr;
            DWORD length = 0;
            buffer->Lock(&bytes, nullptr, &length);
            if (length < static_cast<DWORD>(width * height * 3 / 2)) wrongSize++;
            // The card's top left is OpenGarden's green (Y about 100) and its middle row is the same
            // green either side of the words; a phone's picture is anything else.
            int corner = bytes[static_cast<size_t>(10) * width + 10];
            int edge = bytes[static_cast<size_t>(height / 5) * width + width - 10];
            buffer->Unlock();
            if (corner > 85 && corner < 120 && edge > 75 && edge < 120) cards++;
            else fed++;
        }
        source->Shutdown();
        double took = (live::nowMicroseconds() - began) / 1'000'000.0;
        print(std::to_string(samples) + " pictures in " + std::to_string(took).substr(0, 4) + " s (" + std::to_string(static_cast<int>(samples / took)) +
              " a second), the first after " + std::to_string(firstAt / 1000) + " ms: " + std::to_string(cards) + " still card, " + std::to_string(fed) +
              " from a phone; " + std::to_string(wrongSize) + " of the wrong size, " + std::to_string(failed) + " failed reads");
        return samples > 0 && wrongSize == 0 ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-watch <host> <port> <session> <key> <seconds>`: a watcher, as a phone is one, for trying a
 * source on this PC: connects, asks for a key frame, and counts what comes. Sends no input.
 */
/**
 * `--test-moves <host> <port> <session> <key>`: a watcher that moves the source's mouse, as a phone
 * does with absolute positions (fractions of the picture), to a few places on this PC's main
 * display, and checks where the cursor went. Moves only: nothing is clicked, typed or scrolled. The
 * cursor goes back where it was.
 */
int testMoves(std::wstring const& host, int port, std::wstring const& session, std::wstring const& key) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();
    auto id = live::sessionBytes(session);
    auto secret = live::base64url(key);
    if (!id || !secret || secret->size() != 32) return 2;
    POINT was{};
    GetCursorPos(&was);
    try {
        auto channel = live::Channel::connect({host}, port, *id, *secret, 5000);
        // The source is sending once its format comes: then it takes input.
        while (true) {
            live::Frame frame = channel->receive();
            if (frame.track != live::track::CONTROL) continue;
            auto message = live::Channel::json(frame);
            if (message && bridge::text(*message, L"t") == L"format") break;
        }
        std::thread drain([channel = channel.get()] {
            try {
                while (true) channel->receive();
            } catch (...) {
            }
        });
        MONITORINFO main{sizeof(main)};
        GetMonitorInfoW(MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY), &main);
        RECT r = main.rcMonitor;
        int worst = 0;
        for (auto [u, v] : {std::pair{0.25, 0.25}, std::pair{0.75, 0.5}, std::pair{0.5, 0.9}, std::pair{0.0, 0.0}, std::pair{1.0, 1.0}}) {
            bridge::JsonObject fields;
            bridge::putText(fields, L"a", L"move");
            bridge::putNumber(fields, L"x", u);
            bridge::putNumber(fields, L"y", v);
            channel->sendJson(live::track::INPUT, L"mouse", fields);
            Sleep(250);
            POINT at{};
            GetCursorPos(&at);
            long ex = std::lround(r.left + u * (r.right - r.left - 1)), ey = std::lround(r.top + v * (r.bottom - r.top - 1));
            int off = static_cast<int>(std::max(std::labs(at.x - ex), std::labs(at.y - ey)));
            worst = std::max(worst, off);
            print("  (" + std::to_string(u).substr(0, 4) + ", " + std::to_string(v).substr(0, 4) + ") -> cursor " + std::to_string(at.x) + "," +
                  std::to_string(at.y) + ", expected " + std::to_string(ex) + "," + std::to_string(ey) + (off ? ", " + std::to_string(off) + " px off" : ""));
        }
        channel->close();
        drain.join();
        SetCursorPos(was.x, was.y);
        print("display " + std::to_string(r.right - r.left) + "x" + std::to_string(r.bottom - r.top) + " at " + std::to_string(r.left) + "," +
              std::to_string(r.top) + "; worst " + std::to_string(worst) + " px off");
        return worst <= 1 ? 0 : 1;
    } catch (std::exception const& e) {
        SetCursorPos(was.x, was.y);
        print(std::string("failed: ") + e.what());
    }
    return 1;
}

int testWatch(std::wstring const& host, int port, std::wstring const& session, std::wstring const& key, int seconds) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();
    auto id = live::sessionBytes(session);
    auto secret = live::base64url(key);
    if (!id || !secret || secret->size() != 32) {
        print("a session id and a 32-byte key, base64url");
        return 2;
    }
    try {
        auto channel = live::Channel::connect({host}, port, *id, *secret, 5000);
        print("in: the source is " + bridge::utf8(bridge::text(channel->peer, L"app")));
        std::map<std::string, int> counts;
        size_t videoBytes = 0, audioBytes = 0;
        int64_t firstPts = -1, lastPts = -1;
        bool configFirst = false, sawPicture = false;
        std::atomic<bool> done{false};
        std::thread timer([&] {
            Sleep(static_cast<DWORD>(seconds) * 1000);
            done = true;
            channel->close();
        });
        Sleep(500);
        channel->sendJson(live::track::CONTROL, L"keyframe");
        try {
            while (!done) {
                live::Frame frame = channel->receive();
                if (frame.track == live::track::CONTROL) {
                    auto message = live::Channel::json(frame);
                    std::string t = message ? bridge::utf8(bridge::text(*message, L"t")) : "?";
                    counts["control " + t]++;
                    if (message && (t == "format" || t == "audio" || t == "ended")) print("  control: " + bridge::utf8(std::wstring(message->Stringify())));
                } else if (frame.track == live::track::VIDEO) {
                    if (frame.flags & live::flags::CONFIG) {
                        counts["video setup"]++;
                        if (!sawPicture) configFirst = true;
                    } else {
                        sawPicture = true;
                        counts[frame.flags & live::flags::KEY ? "video key frames" : "video pictures"]++;
                        videoBytes += frame.payload.size();
                        if (firstPts < 0) firstPts = frame.pts;
                        lastPts = frame.pts;
                    }
                } else if (frame.track == live::track::AUDIO) {
                    counts["audio packets"]++;
                    audioBytes += frame.payload.size();
                }
            }
        } catch (...) {
        }
        timer.join();
        for (auto const& [what, count] : counts) print("  " + what + ": " + std::to_string(count));
        print("  video " + std::to_string(videoBytes / 1024) + " KB over " + std::to_string((lastPts - firstPts) / 1000) + " ms; audio " +
              std::to_string(audioBytes / 1024) + " KB; setup before the first picture: " + (configFirst ? "yes" : "no"));
        return counts["video key frames"] > 0 && configFirst ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    }
    return 1;
}

} // namespace

int wmain(int argc, wchar_t** argv) {
    // Positions in real pixels on every display, as capture and SendInput count them.
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    for (int i = 1; i < argc; i++) {
        std::wstring arg = argv[i];
        if (arg == L"--self-test") return live::selfTest(i + 1 < argc ? argv[i + 1] : L"docs\\live-vectors.json");
        if (arg == L"--test-opus" && i + 1 < argc) return testOpus(argv[i + 1]);
        if (arg == L"--test-camera" && i + 1 < argc)
            return testCamera(argv[i + 1], i + 3 < argc ? _wtoi(argv[i + 2]) : 1280, i + 3 < argc ? _wtoi(argv[i + 3]) : 720);
        if (arg == L"--test-camera-device")
            return testCameraDevice(i + 1 < argc ? _wtoi(argv[i + 1]) : 5, i + 3 < argc ? _wtoi(argv[i + 2]) : 1280, i + 3 < argc ? _wtoi(argv[i + 3]) : 720);
        if (arg == L"--test-decode-file" && i + 2 < argc)
            return testDecodeFile(argv[i + 1], argv[i + 2], i + 4 < argc ? _wtoi(argv[i + 3]) : 0, i + 4 < argc ? _wtoi(argv[i + 4]) : 0,
                                  i + 5 < argc && std::wstring(argv[i + 5]) == L"turn");
        if (arg == L"--test-sizes") return testSizes();
        if (arg == L"--test-camera-others") return testCameraOthers();
        if (arg == L"--test-camera-devices") return testCameraDevices();
        if (arg == L"--test-release") return testRelease();
        if (arg == L"--test-confine") return testConfine();
        if (arg == L"--test-pinch") return testPinch();
        if (arg == L"--test-forward" && i + 1 < argc) return testForward(argv[i + 1]);
        if (arg == L"--test-decode") return testDecode(i + 1 < argc ? _wtoi(argv[i + 1]) : 3);
        if (arg == L"--test-encode") return testEncode(i + 1 < argc ? _wtoi(argv[i + 1]) : 3, i + 2 < argc ? argv[i + 2] : L"test.h264");
        if (arg == L"--test-moves" && i + 4 < argc) return testMoves(argv[i + 1], _wtoi(argv[i + 2]), argv[i + 3], argv[i + 4]);
        if (arg == L"--test-watch" && i + 5 < argc) return testWatch(argv[i + 1], _wtoi(argv[i + 2]), argv[i + 3], argv[i + 4], _wtoi(argv[i + 5]));
    }
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();

    bridge::on(L"hello", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putNumber(o, L"version", 1);
        bridge::putNumber(o, L"pid", GetCurrentProcessId());
        answer(o);
    });

    /// What this PC can do for live sessions now, for the app's offer.
    bridge::on(L"status", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bool capture = false;
        try {
            capture = winrt::Windows::Graphics::Capture::GraphicsCaptureSession::IsSupported();
        } catch (...) {
        }
        bridge::putFlag(o, L"capture", capture);
        bridge::putArray(o, L"displays", live::displaysJson());
        bridge::JsonArray encodes;
        if (capture) {
            encodes.Append(bridge::JsonValue::CreateStringValue(L"h264"));
            encodes.Append(bridge::JsonValue::CreateStringValue(L"pcm"));
        }
        bridge::putArray(o, L"encodes", encodes);
        // What a phone may send here: only what this PC really decodes.
        bridge::JsonArray decodes;
        if (live::VideoDecoder::can(live::VideoCodec::H264)) decodes.Append(bridge::JsonValue::CreateStringValue(L"h264"));
        if (live::VideoDecoder::can(live::VideoCodec::H265)) decodes.Append(bridge::JsonValue::CreateStringValue(L"h265"));
        if (decodes.Size() > 0) {
            if (live::OpusDecoder::can()) decodes.Append(bridge::JsonValue::CreateStringValue(L"opus"));
            decodes.Append(bridge::JsonValue::CreateStringValue(L"pcm"));
        }
        bridge::putArray(o, L"decodes", decodes);
        bridge::JsonArray outputs;
        outputs.Append(bridge::JsonValue::CreateStringValue(L"window"));
        outputs.Append(bridge::JsonValue::CreateStringValue(L"preview"));
        outputs.Append(bridge::JsonValue::CreateStringValue(L"none"));
        if (live::virtualCamera().on()) outputs.Append(bridge::JsonValue::CreateStringValue(L"webcam"));
        bridge::putArray(o, L"outputs", outputs);
        answer(o);
    });

    /// Sends this PC's screen: {session, key, request, watcher, choice?, socket?}. `choice` is what
    /// "pick" answered, for a session the person chose before it was asked for; without it, and
    /// without a display, the picker opens now. `socket` is one the app listens on and handed to
    /// this process (so Windows Firewall asks nothing of Media); without it, or when it can't be
    /// had, Media listens itself. Answers the port to give the watcher and the codecs chosen; the
    /// watcher may connect for 30 seconds.
    bridge::on(L"send", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        std::wstring id = bridge::text(ask, L"session");
        auto session = live::sessionBytes(id);
        auto key = live::base64url(bridge::text(ask, L"key"));
        if (!session || !key || key->size() != 32 || !ask.HasKey(L"request")) {
            answer(bridge::failed(L"failed"));
            return;
        }
        auto request = ask.GetNamedObject(L"request");
        if (bridge::text(request, L"kind") != L"computer") {
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"not-offered");
            answer(o);
            return;
        }
        // H.264 is what this PC encodes; a watcher that wants only something else can't have it.
        auto video = request.HasKey(L"video") && request.GetNamedValue(L"video").ValueType() == winrt::Windows::Data::Json::JsonValueType::Object
                         ? request.GetNamedObject(L"video") : nullptr;
        auto codecs = video ? bridge::texts(video, L"codecs") : std::vector<std::wstring>{};
        if (!video || (!codecs.empty() && std::find(codecs.begin(), codecs.end(), L"h264") == codecs.end())) {
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"codec");
            answer(o);
            return;
        }
        bool sound = false;
        if (request.HasKey(L"audio") && request.GetNamedValue(L"audio").ValueType() == winrt::Windows::Data::Json::JsonValueType::Object) {
            auto wanted = bridge::texts(request.GetNamedObject(L"audio"), L"codecs");
            sound = wanted.empty() || std::find(wanted.begin(), wanted.end(), L"pcm") != wanted.end();
        }
        try {
            SOCKET given = live::Channel::Listener::adopt(bridge::text(ask, L"socket"));
            if (ask.HasKey(L"socket") && given == INVALID_SOCKET) bridge::log(L"couldn't take the app's socket (" + std::to_wstring(WSAGetLastError()) + L"); listening here");
            if (!ask.HasKey(L"socket")) bridge::log(L"no socket from the app; listening here");
            auto sending = std::make_shared<live::SendSession>(id, *session, *key, request, sound, bridge::text(ask, L"choice"),
                                                               bridge::text(ask, L"watcher", L"The phone"), given);
            sending->start();
            bridge::JsonObject o;
            bridge::putNumber(o, L"port", sending->port());
            bridge::putText(o, L"video", L"h264");
            if (sound) bridge::putText(o, L"audio", L"pcm");
            answer(o);
        } catch (std::exception const& e) {
            bridge::log(L"couldn't listen for a session: " + bridge::wide(e.what()));
            answer(bridge::failed(L"failed"));
        }
    });

    /// Shows another device's screen here: {session, hosts, port, key, kind, output, video?, audio?,
    /// divert, control, separate, title, via?}. Answers at once, before connecting; the window says
    /// "Connecting" until the first picture. Events: watching, then control (format and whatever
    /// this end doesn't handle) and ended {why?, by?}.
    bridge::on(L"watch", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        live::WatchSession::Setup setup;
        setup.id = bridge::text(ask, L"session");
        auto session = live::sessionBytes(setup.id);
        auto key = live::base64url(bridge::text(ask, L"key"));
        setup.port = static_cast<int>(bridge::number(ask, L"port"));
        if (!session || !key || key->size() != 32 || setup.port <= 0) {
            answer(bridge::failed(L"failed"));
            return;
        }
        setup.session = *session;
        setup.key = *key;
        setup.hosts = bridge::texts(ask, L"hosts");
        setup.kind = bridge::text(ask, L"kind", L"screen");
        setup.output = bridge::text(ask, L"output", L"window");
        bool known = setup.output == L"window" || setup.output == L"none" || setup.output == L"preview";
        if (!known && !(setup.output == L"webcam" && live::virtualCamera().on())) {
            // OpenGarden Camera not installed, or Windows didn't make it.
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"missing");
            answer(o);
            return;
        }
        setup.video = bridge::text(ask, L"video");
        setup.audio = bridge::text(ask, L"audio");
        setup.divert = bridge::flag(ask, L"divert", true);
        setup.control = bridge::flag(ask, L"control");
        setup.separate = bridge::flag(ask, L"separate");
        setup.title = bridge::text(ask, L"title", L"Live");
        setup.via = bridge::text(ask, L"via");
        setup.hidden = bridge::flag(ask, L"hidden");
        // The same session asked for again: the one before goes first.
        auto before = live::WatchSession::all.find(setup.id);
        if (before != live::WatchSession::all.end()) {
            before->second->finish(std::nullopt, false, true);
            live::WatchSession::all.erase(before);
        }
        try {
            auto watching = std::make_shared<live::WatchSession>(setup);
            watching->start();
            answer(bridge::JsonObject());
        } catch (std::exception const& e) {
            bridge::log(L"couldn't show a session: " + bridge::wide(e.what()));
            answer(bridge::failed(L"failed"));
        } catch (winrt::hresult_error const& e) {
            bridge::log(L"couldn't show a session: " + std::wstring(e.message()));
            answer(bridge::failed(L"failed"));
        }
    });

    /// Ends a session, quietly: the app already knows.
    bridge::on(L"end", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        std::optional<std::wstring> why;
        if (ask.HasKey(L"why")) why = bridge::text(ask, L"why");
        auto found = live::SendSession::all.find(bridge::text(ask, L"session"));
        if (found != live::SendSession::all.end()) found->second->finish(why, false);
        auto watched = live::WatchSession::all.find(bridge::text(ask, L"session"));
        if (watched != live::WatchSession::all.end()) watched->second->finish(why, false, true);
        answer(bridge::JsonObject());
    });

    /// "Show this PC on a phone": the person chooses the screen or a window in Windows' picker
    /// first, and the session that follows sends it. Answers once they have chosen ({choice}, to
    /// give "send") or cancelled.
    bridge::on(L"pick", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        live::pick([answer](live::GraphicsCaptureItem const& item, std::wstring const& why) {
            bridge::JsonObject o;
            if (item) {
                bridge::putFlag(o, L"picked", true);
                bridge::putText(o, L"choice", live::keep(item));
            } else {
                bridge::putText(o, L"error", why.empty() ? L"failed" : why);
            }
            answer(o);
        });
    });

    /// A control message from the app's screens, {session, message}, sent as it is on the session's
    /// control track.
    bridge::on(L"session.control", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        auto found = live::SendSession::all.find(bridge::text(ask, L"session"));
        auto watched = live::WatchSession::all.find(bridge::text(ask, L"session"));
        bool missing = found == live::SendSession::all.end() && watched == live::WatchSession::all.end();
        if (missing || !ask.HasKey(L"message") || bridge::text(ask.GetNamedObject(L"message"), L"t").empty()) {
            bridge::JsonObject o;
            bridge::putText(o, L"error", missing ? L"missing" : L"failed");
            answer(o);
            return;
        }
        auto message = ask.GetNamedObject(L"message");
        bridge::JsonObject fields;
        for (auto const& pair : message) {
            if (pair.Key() != L"t") fields.SetNamedValue(pair.Key(), pair.Value());
        }
        if (found != live::SendSession::all.end()) found->second->say(bridge::text(message, L"t"), fields);
        else watched->second->control(bridge::text(message, L"t"), fields);
        answer(bridge::JsonObject());
    });

    /// OpenGarden Camera: {count, width, height, on, installed}. How many apps read it, at what size;
    /// whether Media made it (it is made at start where it is installed, or by camera.start).
    bridge::on(L"camera.watch", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        auto readers = live::cameraMeeting().readers();
        bridge::JsonObject o;
        bridge::putNumber(o, L"count", readers.count);
        if (readers.width > 0) {
            bridge::putNumber(o, L"width", readers.width);
            bridge::putNumber(o, L"height", readers.height);
        }
        bridge::putFlag(o, L"on", live::virtualCamera().on());
        bridge::putFlag(o, L"installed", live::cameraInstalled());
        bridge::putFlag(o, L"current", live::cameraCurrent());
        answer(o);
    });

    /// Makes the virtual camera now (once it is installed): {on, why?}.
    bridge::on(L"camera.start", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        std::wstring why;
        bool on = live::virtualCamera().start(why);
        bridge::log(on ? std::wstring(L"camera: on") : L"camera: " + why);
        bridge::JsonObject o;
        bridge::putFlag(o, L"on", on);
        if (!on) bridge::putText(o, L"why", why);
        answer(o);
    });

    // The camera there while Media runs, where it is installed; and who reads it, said as it changes.
    if (live::cameraInstalled()) {
        std::wstring why;
        bridge::log(live::virtualCamera().start(why) ? std::wstring(L"camera: on") : L"camera: " + why);
    }
    // Who reads it, looked at twice a second on a thread of its own (the bridge's timers want its
    // loop, which isn't running yet), and said on the main thread when it changes.
    std::thread([] {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        live::CameraMeeting::Readers said;
        Sleep(1000);
        while (true) {
            if (live::virtualCamera().on()) {
                auto now = live::cameraMeeting().readers();
                if (!(now == said)) {
                    said = now;
                    bridge::post([now] {
                        bridge::JsonObject o;
                        bridge::putNumber(o, L"count", now.count);
                        if (now.width > 0) {
                            bridge::putNumber(o, L"width", now.width);
                            bridge::putNumber(o, L"height", now.height);
                        }
                        bridge::log(L"camera: " + std::to_wstring(now.count) + L" reading" +
                                    (now.width > 0 ? L" at " + std::to_wstring(now.width) + L"x" + std::to_wstring(now.height) : L""));
                        bridge::say(L"camera.readers", o);
                    });
                }
            }
            Sleep(500);
        }
    }).detach();

    // A graphics card's encoder can take seconds to start the first time in a process (its driver
    // loading), and again after it has been left alone a while (AMD's: 2.7 s after a quarter of an
    // hour): one is started and closed now, while nobody waits for it, and again after five minutes
    // with none open, never while one is being made or used. Noted when it had gone cold.
    std::thread([] {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        constexpr uint64_t IDLE_MS = 5 * 60 * 1000;
        bool first = true;
        while (true) {
            if (first || (live::encodersOpen() == 0 && GetTickCount64() - live::encoderLastUsed() > IDLE_MS)) {
                try {
                    int64_t began = live::nowMicroseconds();
                    auto gpu = live::Gpu::make();
                    live::VideoEncoder warm(gpu, 640, 360, 30, 1'000'000, nullptr);
                    warm.close();
                    int64_t took = (live::nowMicroseconds() - began) / 1000;
                    if (first || took > 1000) bridge::log(std::wstring(first ? L"encoder warmed in " : L"encoder warmed again, it had gone cold: ") + std::to_wstring(took) + L" ms");
                } catch (...) {
                }
                first = false;
            }
            Sleep(30'000);
        }
    }).detach();

    // The app has gone: end every session, telling the other ends, then stop.
    bridge::atExit([] {
        auto sessions = live::SendSession::all;
        for (auto& [id, session] : sessions) session->finish(L"OpenGarden stopped", false);
        auto watched = live::WatchSession::all;
        for (auto& [id, session] : watched) session->finish(std::nullopt, false, true);
        live::closePickers();
        Sleep(400);
        live::virtualCamera().stop();
    });

    return bridge::run();
}
