// This PC's screen, or one window of it, as pictures on the session's graphics device:
// Windows.Graphics.Capture. A display asked for from the phone is captured as it is; "Show this PC
// on a phone" captures what the person picks in Windows' own picker. Windows draws its yellow
// border around what is captured while it is (that, not a prompt, is how a PC says so).

#pragma once

#include "gpu.h"

#include <atomic>
#include <functional>
#include <mutex>

#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.h>

namespace live {

using winrt::Windows::Graphics::Capture::GraphicsCaptureItem;

/** The whole of one display. */
GraphicsCaptureItem displayItem(HMONITOR monitor);

/** One picture: the frame's texture (BGRA), the part of it that is the content, and when it was. */
struct Picture {
    ID3D11Texture2D* texture = nullptr;
    int width = 0;
    int height = 0;
    /** The system's own clock, in microseconds. */
    int64_t pts = 0;
};

class Capture {
public:
    /**
     * [picture] is called on capture's own thread for each new picture (none come while nothing
     * on screen changes); [closed] when what was captured has gone (a window closed).
     */
    Capture(std::shared_ptr<Gpu> gpu, GraphicsCaptureItem const& item, std::function<void(Picture const&)> picture, std::function<void()> closed);
    ~Capture();

    void start();
    void stop();

    /** What is captured, now: a window's size changes with it. */
    winrt::Windows::Graphics::SizeInt32 size() const { return item.Size(); }

    GraphicsCaptureItem const& captured() const { return item; }

private:
    void arrived();

    std::shared_ptr<Gpu> gpu;
    GraphicsCaptureItem item;
    std::function<void(Picture const&)> picture;
    std::function<void()> closed;
    winrt::Windows::Graphics::Capture::Direct3D11CaptureFramePool pool{nullptr};
    winrt::Windows::Graphics::Capture::GraphicsCaptureSession session{nullptr};
    winrt::Windows::Graphics::Capture::Direct3D11CaptureFramePool::FrameArrived_revoker arrivedToken;
    GraphicsCaptureItem::Closed_revoker closedToken;
    winrt::Windows::Graphics::SizeInt32 poolSize{};
    std::mutex lock;
    std::atomic<bool> stopped{false};
};

} // namespace live
