// The phone using this PC: the session's input track (docs/PROTOCOL.md, "Input") posted as if from
// the PC's own mouse and keyboard, by SendInput. Positions are fractions of what is sent: a
// display, or a window wherever it is now. Keys go by scancode, so the PC's own keyboard layout
// decides what a key types; typed text goes as Unicode, whatever the layout. Windows silently
// keeps input from reaching a program running as administrator (UIPI): the phone can see it, not
// use it.

#pragma once

#include "../src/bridge.h"

#include <functional>
#include <mutex>
#include <set>
#include <vector>

namespace live {

/**
 * The input track's name (a W3C KeyboardEvent code) for a key of this PC's keyboard, from its
 * scancode, or for a media key its virtual key; empty for a key it has no name for.
 */
std::wstring keyCode(unsigned scan, bool extended, unsigned short virtualKey);

class Injector {
public:
    /** Where what the phone sees is, in the virtual desktop's pixels, now. [cursor] is where the pointer is (GetCursorPos; tests give their own). */
    explicit Injector(std::function<RECT()> area, std::function<void()> forward = nullptr, std::function<POINT()> cursor = nullptr)
        : area(std::move(area)), forward(std::move(forward)), cursor(cursor ? std::move(cursor) : [] {
              POINT at{};
              GetCursorPos(&at);
              return at;
          }) {}
    ~Injector() { releaseAll(); }

    void handle(bridge::JsonObject const& message);

    /**
     * The session is over: whatever the phone still holds down here (a key, the modifiers pressed
     * for it, a mouse button, a finger) is let go, so nothing stays held for the person at the PC,
     * and nothing after it goes in. How many it let go.
     */
    int releaseAll();

    /** For tests: what would go to SendInput goes here instead (null for SendInput again). */
    static void sendTo(std::function<void(std::vector<INPUT> const&)> sink);

private:
    void mouse(bridge::JsonObject const& message);
    void touch(bridge::JsonObject const& message);
    void scroll(bridge::JsonObject const& message);
    void key(bridge::JsonObject const& message);
    void text(std::wstring const& text);
    void nav(std::wstring const& key);
    bool moveTo(bridge::JsonObject const& message);
    void pointAt(double x, double y);
    void keepInside();
    void button(std::wstring const& which, bool down);
    void press(unsigned short scan, bool extended, bool down);
    void chord(std::initializer_list<unsigned short> virtualKeys);

    std::function<RECT()> area;
    std::function<POINT()> cursor;
    /** Brings a shared window in front before a press, a touch or a key reaches it; null for a display. */
    std::function<void()> forward;
    std::mutex lock;
    double scrollX = 0;
    double scrollY = 0;
    /** Modifiers pressed here for a key that said them, to let go with it. */
    std::set<std::wstring> pressedForKey;
    /** What the phone has down here now, to let go if the session ends first: keys by code, keys by virtual key, mouse buttons. */
    std::set<std::wstring> keysDown;
    std::set<unsigned short> virtualsDown;
    std::set<std::wstring> buttonsDown;
    bool released = false;
};

} // namespace live
