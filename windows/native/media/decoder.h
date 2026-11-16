// A phone's picture decoded on the graphics card: H.264 or H.265 in Annex-B, through Windows' own
// decoder (Microsoft's, which uses the card through DXVA; H.265 needs Windows' HEVC Video
// Extensions), into NV12 textures for the window.

#pragma once

#include "wire.h"
#include "gpu.h"

#include <functional>

#include <mfidl.h>
#include <mftransform.h>

namespace live {

enum class VideoCodec { H264, H265 };

class VideoDecoder {
public:
    /** A decoded picture: valid only while [VideoDecoder::decode]'s callback runs. */
    struct Picture {
        /** NV12; the picture is [subresource] of it. */
        ID3D11Texture2D* texture = nullptr;
        UINT subresource = 0;
        /** What of it is the picture, from the top left (a 1080-line picture is coded in 1088). */
        int width = 0;
        int height = 0;
        /** Microseconds, as given to decode(). */
        int64_t pts = 0;
    };

    /** Whether this PC has a decoder for [codec]. */
    static bool can(VideoCodec codec);

    /**
     * Throws when this PC can't decode [codec]. [width] and [height]: the picture's size as the
     * source said (its `format`), which some decoders (H.265's) want before they say what they give.
     */
    VideoDecoder(std::shared_ptr<Gpu> gpu, VideoCodec codec, int width = 0, int height = 0);
    ~VideoDecoder();

    /**
     * One access unit, Annex-B, with the codec's setup before it when it has one. [decoded] is
     * called for each picture that comes out, on this thread. False when the decoder refused it:
     * the next key frame is what it needs.
     */
    bool decode(Bytes const& data, int64_t pts, std::function<void(Picture const&)> const& decoded);

    /** Drops whatever was in flight, after a gap: the next access unit should be a key frame. */
    void flush();

    /** The decoder's own name ("Microsoft H264 Video Decoder MFT"), for the notes. */
    std::wstring name;
    /** Whether it decodes on the graphics card (else in memory, and pictures are copied up). */
    bool onGpu = false;

private:
    bool chooseOutput();
    bool drain(std::function<void(Picture const&)> const& decoded);
    void deliver(IMFSample* sample, std::function<void(Picture const&)> const& decoded);

    std::shared_ptr<Gpu> gpu;
    winrt::com_ptr<IMFTransform> transform;
    winrt::com_ptr<IMFDXGIDeviceManager> manager;
    bool providesSamples = false;
    /** Its output isn't set yet: it says what it gives once it has seen the stream's setup. */
    bool outputPending = false;
    DWORD sampleSize = 0;
    int codedWidth = 0;
    int codedHeight = 0;
    int width = 0;
    int height = 0;
    LONG stride = 0;
    /** For a decoder that decodes in memory: where its pictures are copied up. */
    winrt::com_ptr<ID3D11Texture2D> upload;
};

} // namespace live
