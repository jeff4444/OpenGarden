// This PC's displays, Windows' own picker for "Show this PC on a phone", and where something being
// captured is on the screen (for placing the phone's touches).

#pragma once

#include "capture.h"

#include <functional>

namespace live {

struct DisplayInfo {
    /** "DISPLAY1": Windows' own name for it, steady while it stays plugged in. */
    std::wstring id;
    std::wstring name;
    RECT rect{};
    bool primary = false;
    HMONITOR monitor = nullptr;
};

std::vector<DisplayInfo> displays();

/** [id] ("main", or one of displays()'s), or nothing when it isn't there. */
std::optional<DisplayInfo> display(std::wstring const& id);

/** The displays as the app's offer wants them: {id, name, width, height}. */
bridge::JsonArray displaysJson();

/**
 * Windows' capture picker, over this PC: [done] gets what the person chose, or nothing and why
 * ("cancelled", "failed"). Main thread. Gives back what closes it unanswered: the picker belongs
 * to Windows, not to this process, and would stay on the screen after the session or Media went.
 */
std::function<void()> pick(std::function<void(GraphicsCaptureItem const&, std::wstring const& why)> done);

/** Closes every picker still open (Media is stopping). */
void closePickers();

/** What was chosen before a session asked for it, kept ten minutes under the name returned. */
std::wstring keep(GraphicsCaptureItem const& item);
GraphicsCaptureItem take(std::wstring const& choice);

/**
 * Where [item] is on the screen, in the virtual desktop's pixels, now: a window wherever it has
 * moved, or a display. Found once by its name and size, then followed.
 */
std::function<RECT()> locate(GraphicsCaptureItem const& item);

} // namespace live
