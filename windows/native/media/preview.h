// Small pictures of a watched session for OpenGarden's own screens (the Camera tab's view, the
// tray panel's thumbnail): at most 640 a side, turned upright and unmirrored here, as JPEGs, a few
// a second. As OpenGarden Media's preview output on a Mac (mac/media/Sources/Outputs.swift), which
// leaves the turning to the JPEG's EXIF: here the pixels are turned, so any reader shows it right.

#pragma once

#include "decoder.h"
#include "gpu.h"

#include <functional>
#include <string>

namespace live {

class Previewer {
public:
    /** [sent]: each picture, a JPEG in base64. [everyMs]: at most one so often. */
    Previewer(std::shared_ptr<Gpu> gpu, int everyMs, std::function<void(std::string const& jpeg)> sent);

    /** How the pictures are to be turned upright: [rotation] clockwise, and mirrored first. */
    void format(int rotation, bool mirrored);

    /** A decoded picture, made a preview if it is time for one. On the thread that decodes. */
    void offer(VideoDecoder::Picture const& picture);

private:
    bool encode(VideoDecoder::Picture const& picture, std::string& out);

    std::shared_ptr<Gpu> gpu;
    int everyMs;
    std::function<void(std::string const&)> sent;
    int rotation = 0;
    bool mirrored = false;
    int64_t lastAt = 0;
    winrt::com_ptr<ID3D11VideoDevice> videoDevice;
    winrt::com_ptr<ID3D11VideoContext> videoContext;
    winrt::com_ptr<ID3D11VideoProcessorEnumerator> enumerator;
    winrt::com_ptr<ID3D11VideoProcessor> processor;
    winrt::com_ptr<ID3D11Texture2D> input;
    winrt::com_ptr<ID3D11Texture2D> target;
    winrt::com_ptr<ID3D11Texture2D> staging;
    int madeFor[4] = {0, 0, 0, 0};
};

} // namespace live
