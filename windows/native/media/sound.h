// This PC's sound, for a session that sends its screen: what plays on its default output, by
// WASAPI loopback, as 20 ms packets of PCM (16-bit, 48 kHz, stereo, interleaved), as the protocol's
// `pcm` has it. Loopback gives nothing while nothing plays, so silence is made here on the sound's
// own clock: the watcher's player never waits on a gap. When the output changes (earbuds
// connected), it follows the new one.

#pragma once

#include "wire.h"

#include <atomic>
#include <functional>
#include <thread>

namespace live {

class Loopback {
public:
    /** 960 frames: 20 ms of 48 kHz stereo, 3840 bytes. */
    static constexpr int PACKET_FRAMES = 960;

    /** [packet] gets each packet and its time (microseconds, the system's clock), on the loopback's own thread. */
    explicit Loopback(std::function<void(Bytes&& pcm, int64_t pts)> packet);
    ~Loopback();

    void start();
    void stop();

private:
    void run();

    std::function<void(Bytes&&, int64_t)> packet;
    std::thread thread;
    std::atomic<bool> stopping{false};
};

/** The system's clock in microseconds: the one Windows.Graphics.Capture stamps pictures with. */
int64_t nowMicroseconds();

} // namespace live
