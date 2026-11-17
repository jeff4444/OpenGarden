// OpenGarden's native layer for Windows: the bridge between it and the app.
//
// The Windows app is Kotlin, like the Mac app; this is the part that has to be native, because
// only Windows' own interfaces can do it: the clipboard, Bluetooth, the sound output, what is
// playing, finding other devices on the network. It makes no decisions. The app starts it, tells
// it what to do one line at a time, and it answers and reports what it sees, one line at a time.
// Every line is one JSON object, exactly as with the Mac's native layer (mac/native):
//
//   app  -> here:  {"id": 7, "do": "pasteboard.write", ...}     do something
//   here -> app:   {"re": 7, "ok": true, ...}                   the answer to 7
//   here -> app:   {"on": "pasteboard.copied", ...}             something happened
//
// It stops when the app closes its end (or dies), so it never outlives the app.

#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <functional>
#include <string>
#include <vector>

#include <winrt/base.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Data.Json.h>

namespace bridge {

using winrt::Windows::Data::Json::JsonArray;
using winrt::Windows::Data::Json::JsonObject;
using winrt::Windows::Data::Json::JsonValue;

/** How a command answers. Call it once; it may be called from any thread. */
using Answer = std::function<void(JsonObject const&)>;
using Command = std::function<void(JsonObject const& ask, Answer const& answer)>;

/** Makes [name] something the app can ask for. Commands run on the main thread, one at a time. */
void on(std::wstring const& name, Command command);

/** Tells the app something happened. Any thread. */
void say(std::wstring const& event, JsonObject const& more = nullptr);

/** Sends one line. Any thread. */
void send(JsonObject const& line);

/** Runs [work] on the main thread, after whatever it is doing now. Any thread. */
void post(std::function<void()> work);

/** Runs [work] on the background thread, which may block (files, waiting on Windows). Any thread. */
void background(std::function<void()> work);

/** Calls [tick] every [ms] on the main thread. Main thread only. */
void every(UINT ms, std::function<void()> tick);

/** Calls [once] after [ms] on the main thread. Main thread only. */
void after(UINT ms, std::function<void()> once);

/** Hears a message sent to the bridge's (hidden) window, such as WM_CLIPBOARDUPDATE. Main thread only. */
void onMessage(UINT message, std::function<void(WPARAM, LPARAM)> handler);

/** Runs [cleanup] when the app has gone, before this process ends. */
void atExit(std::function<void()> cleanup);

/** The bridge's hidden window, for Windows calls that want one. */
HWND window();

/** A line for whoever reads the app's errors. Never anything private. */
void log(std::wstring const& text);

/** Starts the bridge: reads the app's lines and runs the main thread until the app has gone. */
int run();

// Reading and writing JSON.
std::wstring text(JsonObject const& o, wchar_t const* name, std::wstring const& otherwise = L"");
double number(JsonObject const& o, wchar_t const* name, double otherwise = 0);
bool flag(JsonObject const& o, wchar_t const* name, bool otherwise = false);
std::vector<std::wstring> texts(JsonObject const& o, wchar_t const* name);
void putText(JsonObject& o, wchar_t const* name, std::wstring const& value);
void putNumber(JsonObject& o, wchar_t const* name, double value);
void putFlag(JsonObject& o, wchar_t const* name, bool value);
void putObject(JsonObject& o, wchar_t const* name, JsonObject const& value);
void putArray(JsonObject& o, wchar_t const* name, JsonArray const& value);
JsonObject failed(std::wstring const& why);

std::string utf8(std::wstring const& text);
std::wstring wide(std::string const& text);

} // namespace bridge

// Each part registers its commands with the bridge.
void registerSystem();
void registerClipboard();
void registerDiscovery();
void registerEarbuds();
void registerPages();
void registerNotify();
