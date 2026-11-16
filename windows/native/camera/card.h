// OpenGarden Camera's still card: what apps see while no phone feeds it, so that a picture never
// stands frozen. As the Mac's (mac/camera/Sources/Card.swift): OpenGarden's green, deeper at the
// foot, the mark (three joined dots), and two lines of words.

#pragma once

#include <cstdint>
#include <vector>

namespace camera {

/** The card at [width] x [height], NV12 (BT.709, video range), rows tightly packed. Empty if it couldn't be drawn. */
std::vector<uint8_t> card(int width, int height);

} // namespace camera
