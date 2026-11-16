// The session's picture encoded as H.264 by the graphics card's own encoder (Media Foundation's
// hardware encoder for the adapter the picture is on), for a phone's decoder: Main profile, no
// B-frames, a long GOP and key frames when asked, low latency, Annex-B. Each key frame comes with
// its SPS and PPS, as the codec setup the protocol sends first (flags 2).

#pragma once

#include "wire.h"
#include "gpu.h"

#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

#include <mfidl.h>
#include <mftransform.h>
#include <strmif.h>

namespace live {

/** Media Foundation, started once for the process; throws when it can't be. */
void startMediaFoundation();

/** How many encoders are open now, and when one was last made or let go (GetTickCount64): for keeping the encoder warm while idle. */
int encodersOpen();
uint64_t encoderLastUsed();

class VideoEncoder {
    /** Counted open from the start, so that one that fails to start is counted out again too. */
    struct Open {
        Open();
        ~Open();
    } counted;

public:
    struct Unit {
        /** SPS and PPS, with start codes, before a key frame; empty otherwise. */
        Bytes config;
        /** One access unit, Annex-B. */
        Bytes data;
        bool key = false;
        /** Microseconds, as given to encode(). */
        int64_t pts = 0;
    };

    /** Throws when this PC has no hardware H.264 encoder for that adapter, or it won't take this size. */
    VideoEncoder(std::shared_ptr<Gpu> gpu, int width, int height, int fps, int bitrate, std::function<void(Unit&&)> encoded);
    ~VideoEncoder();

    /** An NV12 picture of the encoder's size. Kept for the next free slot if the encoder is busy. */
    void encode(winrt::com_ptr<ID3D11Texture2D> const& picture, int64_t pts);

    /** The next picture encoded is a key frame. */
    void keyFrame();

    /** At most this many bits a second, from now. */
    void bitrate(int bps);

    void close();

    /** The encoder's own name ("NVIDIA H.264 Encoder MFT"), for the notes. */
    std::wstring name;

private:
    void events();
    void feed(winrt::com_ptr<ID3D11Texture2D> const& picture, int64_t pts);
    void output();

    std::shared_ptr<Gpu> gpu;
    int width;
    int height;
    int fps;
    std::function<void(Unit&&)> encoded;
    winrt::com_ptr<IMFTransform> transform;
    winrt::com_ptr<IMFMediaEventGenerator> generator;
    winrt::com_ptr<ICodecAPI> codec;
    winrt::com_ptr<IMFDXGIDeviceManager> manager;
    std::thread eventThread;
    std::mutex lock;
    int credits = 0;
    bool hasPending = false;
    winrt::com_ptr<ID3D11Texture2D> pending;
    int64_t pendingPts = 0;
    int64_t lastPts = -1;
    std::atomic<bool> wantKey{true};
    std::atomic<bool> closing{false};
    Bytes sps;
    Bytes pps;
};

} // namespace live
