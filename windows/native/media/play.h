// A watched session's sound, played here: PCM or Opus from the session's audio track through the
// default output (WASAPI, shared), kept a little behind what arrives so that it plays without gaps. As
// OpenGarden Media's player on a Mac (mac/media/Sources/Sound.swift): a buffer that fills to its
// target before it plays, plays silence and fills again when it runs dry (never stretching), drops
// what is far behind, and drains a little that is just behind, one frame in 500, which nobody hears.

#pragma once

#include "opus.h"
#include "wire.h"

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace live {

class Player {
public:
    /**
     * [targetMs]: how far behind it plays (50 for a screen). Wi-Fi holds packets up now and then,
     * so each time it runs dry it stays a little further behind, as far as 150 ms.
     */
    explicit Player(int targetMs);
    ~Player();

    /** The session's `audio` message. True when this PC plays that codec (PCM; Opus where Windows decodes it). */
    bool configure(std::wstring const& codec, int rate, int channels);

    /** One packet from the audio track: PCM's 16-bit samples, interleaved, or one Opus packet; or the codec's setup. */
    void packet(Bytes const& data, bool config);

    /** Plays nothing, still keeping up ("Sound here" off). */
    void mute(bool on) { muted = on; }

    /** How far behind the sound plays, in microseconds: the target and the output's own delay. */
    int64_t latency() const;

    void stop();

    /** How the sound went, for the notes: packets in, sound out, times it ran dry, the output used. */
    std::wstring tally();

private:
    void run();
    void write(int16_t const* samples, size_t frames, int channels);

    /** Starts where it was asked to; each time the sound runs dry, 20 ms further behind, up to MAX_TARGET_MS. */
    std::atomic<int> targetMs;
    static constexpr int MAX_TARGET_MS = 150;
    std::mutex lock;
    std::condition_variable changed;
    std::wstring codec = L"pcm";
    int rate = 48000;
    int channels = 2;
    /** Stereo frames, 16-bit, in a ring of two seconds. */
    std::vector<int16_t> ring;
    size_t readAt = 0;
    size_t filled = 0;
    bool priming = true;
    int64_t played = 0;
    /** The output should be opened again (the format or the default output changed). */
    bool reopen = false;
    std::atomic<bool> muted{false};
    std::atomic<bool> stopping{false};
    std::atomic<int64_t> outputDelay{0};
    std::thread thread;

    // Opus (the receiving thread's): the decoder, made at the first packet, and the stream's OpusHead.
    std::unique_ptr<OpusDecoder> opus;
    Bytes opusHead;
    bool opusFailed = false;
    std::vector<int16_t> decoded;

    // For the notes (under lock).
    int packets = 0;
    int undecoded = 0;
    int64_t framesPlayed = 0;
    int dry = 0;
    bool wasPlaying = false;
    bool opened = false;
};

} // namespace live
