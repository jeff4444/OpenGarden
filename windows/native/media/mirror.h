// The window a watched session shows in: the other device's picture, kept to its shape, with a bar
// above it (the phone's Back, Home and Recent apps, Sound here, Stop; for a phone's screen, its
// screen or apps on this PC) and a line of help below. The person's mouse, wheel and keys in the
// picture go to the other device: touches and Back for a phone, the mouse and keyboard as they
// are for a computer. As OpenGarden Media's window on a Mac (mac/media/Sources/Mirror.swift).
//
// It all draws on one flip-model swap chain: the picture by the graphics card's video processor,
// straight from the decoder's NV12, and the bars and words by Direct2D over it. The window has a
// thread of its own; pictures are drawn from the thread that decodes them, as soon as they come.

#pragma once

#include "decoder.h"
#include "gpu.h"

#include <atomic>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <thread>

#include <d2d1_1.h>
#include <dwrite.h>

namespace live {

class Mirror {
public:
    struct Setup {
        /** The device's name, the window's title. */
        std::wstring title;
        /** "screen", "app", "computer" or "camera". */
        std::wstring kind = L"screen";
        /** The person may use the device from here. */
        bool control = false;
        /** The session has sound: "Sound here" is offered. */
        bool sound = false;
        /** "Sound here" starts on. */
        bool divert = true;
        /** The phone can show apps on a screen of their own here. */
        bool separate = false;
        /** Words in the corner, bottom right. */
        std::wstring via;
        /** For tests: off the screen, never brought forward, not on the taskbar. */
        bool hidden = false;
    };

    struct Events {
        /** For the input track: touch, mouse, scroll, key, text, nav. */
        std::function<void(std::wstring const& name, bridge::JsonObject const& fields)> input;
        /** For the control track: switch, divert. */
        std::function<void(std::wstring const& name, bridge::JsonObject const& fields)> control;
        /** "Sound here" changed. */
        std::function<void(bool on)> soundHere;
        /** The person closed the window, or pressed Stop. */
        std::function<void()> closed;
    };

    /** Opens the window, saying "Connecting…" until the first picture. */
    Mirror(std::shared_ptr<Gpu> gpu, Setup setup, Events events);
    /** Closes it, if it is still open. */
    ~Mirror();

    /** What the pictures are now: their size as sent, turned [rotation] clockwise upright, and mirrored first. Any thread. */
    void format(int width, int height, int rotation, bool mirrored);

    /** A picture, drawn now. From the thread that decodes. */
    void show(VideoDecoder::Picture const& picture);

    /** Words over the picture ("Starting apps on this PC…"), or none. Any thread. */
    void say(std::wstring const& words);

    /** Closes the window: at once, or showing [why] for a moment first. Any thread; once. */
    void close(std::optional<std::wstring> const& why);

private:
    struct Button {
        std::wstring id;
        D2D1_RECT_F rect{};
        std::wstring label;
        bool round = false;
        bool on = false;
        bool enabled = true;
        bool visible = true;
    };

    void run();
    static LRESULT CALLBACK proc(HWND window, UINT message, WPARAM w, LPARAM l);
    LRESULT handle(UINT message, WPARAM w, LPARAM l);
    bool keyGoesAsKey(MSG const& message);

    // Drawing (under drawing).
    bool prepare();
    void draw();
    void drawChrome();
    void drawIcon(Button const& button, D2D1_COLOR_F color);
    void layout();
    void releaseTargets();

    // Sizes, in device pixels unless said.
    float scale() const;
    D2D1_RECT_F pictureArea() const;
    D2D1_RECT_F pictureRect() const;
    std::pair<int, int> upright() const;
    void sizeWindow(bool first);
    void sizing(WPARAM edge, RECT* rect);

    // Input.
    std::optional<std::pair<double, double>> where(LPARAM l, bool clamp) const;
    void sendInput(std::wstring const& name, bridge::JsonObject const& fields);
    void sendKey(std::wstring const& code, bool down);
    bridge::JsonArray mods() const;
    void letGo();
    void press(std::wstring const& id);
    bool phone() const { return setup.kind == L"screen" || setup.kind == L"app"; }
    void pinchFingers(wchar_t const* action);
    void endPinch();
    bool pointer(UINT message, WPARAM w, LPARAM l);

    std::shared_ptr<Gpu> gpu;
    Setup setup;
    Events events;
    std::thread thread;
    std::atomic<HWND> window{nullptr};
    std::atomic<bool> closing{false};
    std::atomic<bool> closedByPerson{false};

    // What is shown (under drawing).
    std::recursive_mutex drawing;
    int pictureWidth = 1080;
    int pictureHeight = 2400;
    int rotation = 0;
    bool mirrored = false;
    bool formatted = false;
    bool resized = false;
    std::wstring words = L"Connecting…";
    winrt::com_ptr<ID3D11Texture2D> last;
    int lastWidth = 0;
    int lastHeight = 0;
    bool hasPicture = false;
    std::vector<Button> buttons;
    std::wstring hovered;
    std::wstring hint;

    // The swap chain and what draws on it (under drawing).
    winrt::com_ptr<IDXGISwapChain1> swapChain;
    winrt::com_ptr<ID3D11VideoDevice> videoDevice;
    winrt::com_ptr<ID3D11VideoContext> videoContext;
    winrt::com_ptr<ID3D11VideoProcessorEnumerator> enumerator;
    winrt::com_ptr<ID3D11VideoProcessor> processor;
    winrt::com_ptr<ID3D11VideoProcessorOutputView> outputView;
    winrt::com_ptr<ID3D11VideoProcessorInputView> inputView;
    int processorIn[2] = {0, 0};
    int processorOut[2] = {0, 0};
    winrt::com_ptr<ID2D1Factory1> d2d;
    winrt::com_ptr<ID2D1Device> d2dDevice;
    winrt::com_ptr<ID2D1DeviceContext> d2dContext;
    winrt::com_ptr<ID2D1Bitmap1> target;
    winrt::com_ptr<IDWriteFactory> writer;
    winrt::com_ptr<IDWriteTextFormat> textFormat;
    winrt::com_ptr<IDWriteTextFormat> smallFormat;
    winrt::com_ptr<IDWriteTextFormat> wordsFormat;
    UINT width = 0;
    UINT height = 0;

    // Input (window thread).
    bool touching = false;
    /**
     * A pinch on this PC's touchpad (or Ctrl with the wheel) over a phone: two fingers either side
     * of where it began, spread by [scale], let go a moment after the last of it.
     */
    struct Pinch {
        double x;
        double y;
        double scale;
    };
    std::optional<Pinch> pinch;
    /** Fingers on this PC's touchscreen over a phone's picture, by Windows' pointer id: the touch id each goes as. */
    std::map<UINT32, int> fingers;
    std::set<std::wstring> keysDown;
    std::set<std::wstring> buttonsDown;
    wchar_t highSurrogate = 0;

    /** Troubles drawing, noted once each. */
    std::set<std::wstring> noted;
    void note(std::wstring const& what, HRESULT hr);
};

} // namespace live
