// The bridge: reading the app's lines, running its commands one at a time on the main thread,
// and writing answers and reports back. See bridge.h.

#include "bridge.h"

#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <thread>

namespace bridge {

namespace {

constexpr UINT RUN_POSTED = WM_APP + 1;
constexpr UINT APP_GONE = WM_APP + 2;

HWND hidden = nullptr;
DWORD mainThread = 0;
std::map<std::wstring, Command> commands;
std::map<UINT, std::function<void(WPARAM, LPARAM)>> listeners;
std::vector<std::function<void()>> cleanups;

std::mutex writing;
std::mutex postedLock;
std::deque<std::function<void()>> posted;

struct Timer {
    std::function<void()> fire;
    bool once;
};
std::map<UINT_PTR, Timer> timers;
UINT_PTR nextTimer = 1;

std::mutex backgroundLock;
std::condition_variable backgroundWake;
std::deque<std::function<void()>> backgroundWork;

void write(std::string const& line) {
    std::lock_guard<std::mutex> lock(writing);
    HANDLE out = GetStdHandle(STD_OUTPUT_HANDLE);
    std::string withEnd = line + "\n";
    DWORD written = 0;
    const char* at = withEnd.data();
    size_t left = withEnd.size();
    while (left > 0 && WriteFile(out, at, static_cast<DWORD>(left), &written, nullptr) && written > 0) {
        at += written;
        left -= written;
    }
}

void dispatch(std::string const& line) {
    JsonObject ask{nullptr};
    if (!JsonObject::TryParse(winrt::to_hstring(line), ask) || !ask) return;
    std::wstring name = text(ask, L"do");
    if (name.empty()) return;
    bool hasId = ask.HasKey(L"id");
    double id = number(ask, L"id");
    Answer answer = [hasId, id](JsonObject const& said) {
        if (!hasId) return;
        JsonObject line = said ? said : JsonObject();
        line.SetNamedValue(L"re", JsonValue::CreateNumberValue(id));
        if (!line.HasKey(L"ok")) line.SetNamedValue(L"ok", JsonValue::CreateBooleanValue(true));
        send(line);
    };
    auto found = commands.find(name);
    if (found == commands.end()) {
        answer(failed(L"no such command: " + name));
        return;
    }
    try {
        found->second(ask, answer);
    } catch (winrt::hresult_error const& e) {
        answer(failed(std::wstring(e.message())));
    } catch (std::exception const& e) {
        answer(failed(wide(e.what())));
    }
}

LRESULT CALLBACK windowProc(HWND window, UINT message, WPARAM w, LPARAM l) {
    if (message == RUN_POSTED) {
        std::deque<std::function<void()>> work;
        {
            std::lock_guard<std::mutex> lock(postedLock);
            work.swap(posted);
        }
        for (auto& item : work) {
            try {
                item();
            } catch (winrt::hresult_error const& e) {
                log(L"main: " + std::wstring(e.message()));
            } catch (std::exception const& e) {
                log(L"main: " + wide(e.what()));
            }
        }
        return 0;
    }
    if (message == APP_GONE) {
        PostQuitMessage(0);
        return 0;
    }
    if (message == WM_TIMER) {
        auto found = timers.find(static_cast<UINT_PTR>(w));
        if (found != timers.end()) {
            auto fire = found->second.fire;
            if (found->second.once) {
                KillTimer(window, found->first);
                timers.erase(found);
            }
            try {
                fire();
            } catch (winrt::hresult_error const& e) {
                log(L"timer: " + std::wstring(e.message()));
            } catch (std::exception const& e) {
                log(L"timer: " + wide(e.what()));
            }
        }
        return 0;
    }
    auto heard = listeners.find(message);
    if (heard != listeners.end()) {
        heard->second(w, l);
        return 0;
    }
    return DefWindowProcW(window, message, w, l);
}

void readLines() {
    HANDLE in = GetStdHandle(STD_INPUT_HANDLE);
    std::string buffer;
    std::vector<char> chunk(64 * 1024);
    DWORD got = 0;
    while (ReadFile(in, chunk.data(), static_cast<DWORD>(chunk.size()), &got, nullptr) && got > 0) {
        buffer.append(chunk.data(), got);
        size_t end;
        while ((end = buffer.find('\n')) != std::string::npos) {
            std::string line = buffer.substr(0, end);
            buffer.erase(0, end + 1);
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (!line.empty()) post([line] { dispatch(line); });
        }
    }
    // The app has gone.
    PostMessageW(hidden, APP_GONE, 0, 0);
}

void runBackground() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    while (true) {
        std::function<void()> work;
        {
            std::unique_lock<std::mutex> lock(backgroundLock);
            backgroundWake.wait(lock, [] { return !backgroundWork.empty(); });
            work = std::move(backgroundWork.front());
            backgroundWork.pop_front();
        }
        try {
            work();
        } catch (winrt::hresult_error const& e) {
            log(L"background: " + std::wstring(e.message()));
        } catch (std::exception const& e) {
            log(L"background: " + wide(e.what()));
        }
    }
}

} // namespace

void on(std::wstring const& name, Command command) { commands[name] = std::move(command); }

void say(std::wstring const& event, JsonObject const& more) {
    JsonObject line = more ? more : JsonObject();
    line.SetNamedValue(L"on", JsonValue::CreateStringValue(event));
    send(line);
}

void send(JsonObject const& line) { write(winrt::to_string(line.Stringify())); }

void post(std::function<void()> work) {
    {
        std::lock_guard<std::mutex> lock(postedLock);
        posted.push_back(std::move(work));
    }
    PostMessageW(hidden, RUN_POSTED, 0, 0);
}

void background(std::function<void()> work) {
    {
        std::lock_guard<std::mutex> lock(backgroundLock);
        backgroundWork.push_back(std::move(work));
    }
    backgroundWake.notify_one();
}

void every(UINT ms, std::function<void()> tick) {
    UINT_PTR id = nextTimer++;
    timers[id] = Timer{std::move(tick), false};
    SetTimer(hidden, id, ms, nullptr);
}

void after(UINT ms, std::function<void()> once) {
    UINT_PTR id = nextTimer++;
    timers[id] = Timer{std::move(once), true};
    SetTimer(hidden, id, ms, nullptr);
}

void onMessage(UINT message, std::function<void(WPARAM, LPARAM)> handler) { listeners[message] = std::move(handler); }

void atExit(std::function<void()> cleanup) { cleanups.push_back(std::move(cleanup)); }

HWND window() { return hidden; }

void log(std::wstring const& text) {
    std::string line = "opengarden-native: " + utf8(text) + "\n";
    DWORD written = 0;
    WriteFile(GetStdHandle(STD_ERROR_HANDLE), line.data(), static_cast<DWORD>(line.size()), &written, nullptr);
}

int run() {
    mainThread = GetCurrentThreadId();
    WNDCLASSEXW type{sizeof(WNDCLASSEXW)};
    type.lpfnWndProc = windowProc;
    type.hInstance = GetModuleHandleW(nullptr);
    type.lpszClassName = L"OpenGardenNative";
    RegisterClassExW(&type);
    hidden = CreateWindowExW(0, type.lpszClassName, L"OpenGarden", 0, 0, 0, 0, 0, HWND_MESSAGE, nullptr, type.hInstance, nullptr);
    if (!hidden) return 1;

    std::thread(runBackground).detach();
    std::thread(readLines).detach();

    MSG message;
    while (GetMessageW(&message, nullptr, 0, 0) > 0) {
        TranslateMessage(&message);
        DispatchMessageW(&message);
    }
    // Finish what was already asked, undo what must not outlast the app, say it, and stop.
    for (auto& cleanup : cleanups) {
        try {
            cleanup();
        } catch (...) {
        }
    }
    std::lock_guard<std::mutex> lock(writing);
    FlushFileBuffers(GetStdHandle(STD_OUTPUT_HANDLE));
    ExitProcess(0);
}

std::wstring text(JsonObject const& o, wchar_t const* name, std::wstring const& otherwise) {
    if (!o || !o.HasKey(name)) return otherwise;
    auto value = o.GetNamedValue(name);
    if (value.ValueType() != winrt::Windows::Data::Json::JsonValueType::String) return otherwise;
    return std::wstring(value.GetString());
}

double number(JsonObject const& o, wchar_t const* name, double otherwise) {
    if (!o || !o.HasKey(name)) return otherwise;
    auto value = o.GetNamedValue(name);
    if (value.ValueType() != winrt::Windows::Data::Json::JsonValueType::Number) return otherwise;
    return value.GetNumber();
}

bool flag(JsonObject const& o, wchar_t const* name, bool otherwise) {
    if (!o || !o.HasKey(name)) return otherwise;
    auto value = o.GetNamedValue(name);
    if (value.ValueType() != winrt::Windows::Data::Json::JsonValueType::Boolean) return otherwise;
    return value.GetBoolean();
}

std::vector<std::wstring> texts(JsonObject const& o, wchar_t const* name) {
    std::vector<std::wstring> all;
    if (!o || !o.HasKey(name)) return all;
    auto value = o.GetNamedValue(name);
    if (value.ValueType() != winrt::Windows::Data::Json::JsonValueType::Array) return all;
    for (auto const& item : value.GetArray()) {
        if (item.ValueType() == winrt::Windows::Data::Json::JsonValueType::String) all.emplace_back(item.GetString());
    }
    return all;
}

void putText(JsonObject& o, wchar_t const* name, std::wstring const& value) { o.SetNamedValue(name, JsonValue::CreateStringValue(value)); }
void putNumber(JsonObject& o, wchar_t const* name, double value) { o.SetNamedValue(name, JsonValue::CreateNumberValue(value)); }
void putFlag(JsonObject& o, wchar_t const* name, bool value) { o.SetNamedValue(name, JsonValue::CreateBooleanValue(value)); }
void putObject(JsonObject& o, wchar_t const* name, JsonObject const& value) { o.SetNamedValue(name, value); }
void putArray(JsonObject& o, wchar_t const* name, JsonArray const& value) { o.SetNamedValue(name, value); }

JsonObject failed(std::wstring const& why) {
    JsonObject o;
    putFlag(o, L"ok", false);
    putText(o, L"why", why);
    return o;
}

std::string utf8(std::wstring const& text) {
    if (text.empty()) return {};
    int size = WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0, nullptr, nullptr);
    std::string out(size, '\0');
    WideCharToMultiByte(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), out.data(), size, nullptr, nullptr);
    return out;
}

std::wstring wide(std::string const& text) {
    if (text.empty()) return {};
    int size = MultiByteToWideChar(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), nullptr, 0);
    std::wstring out(size, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, text.data(), static_cast<int>(text.size()), out.data(), size);
    return out;
}

} // namespace bridge

int wmain() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    bridge::on(L"hello", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putNumber(o, L"version", 1);
        bridge::putNumber(o, L"pid", GetCurrentProcessId());
        answer(o);
    });
    registerSystem();
    registerClipboard();
    registerDiscovery();
    registerEarbuds();
    registerPages();
    return bridge::run();
}
