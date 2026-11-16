// Another device's screen, an app or a camera, shown here: the watcher's end of a live session
// (docs/PROTOCOL.md, "Live sessions (channel 17)"). It connects to the source, decodes the picture
// on the graphics card into a window of its own, plays the sound, and sends the person's touches
// and keys back. As OpenGarden Media's WatchSession on a Mac (mac/media/Sources/Watch.swift).

#pragma once

#include "channel.h"
#include "decoder.h"
#include "mirror.h"
#include "play.h"
#include "preview.h"

#include <atomic>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>

namespace live {

class WatchSession : public std::enable_shared_from_this<WatchSession> {
public:
    struct Setup {
        std::wstring id;
        Id session{};
        Bytes key;
        std::vector<std::wstring> hosts;
        int port = 0;
        /** "screen", "app", "computer" or "camera". */
        std::wstring kind = L"screen";
        /** "window"; "webcam" (OpenGarden Camera's picture); "preview" (small pictures for the app's own screens); "none" (the sound alone). */
        std::wstring output = L"window";
        /** The codecs granted: "h264", "h265"; "pcm". Empty for none. */
        std::wstring video;
        std::wstring audio;
        bool divert = true;
        bool control = false;
        bool separate = false;
        std::wstring title = L"Live";
        std::wstring via;
        bool hidden = false;
    };

    /** Every session watched now, by id. Main thread. */
    static std::map<std::wstring, std::shared_ptr<WatchSession>> all;

    explicit WatchSession(Setup setup);
    ~WatchSession();

    /** Main thread: opens the window (saying "Connecting…") and connects. Throws when it can't. */
    void start();

    /** A control message from the app for the source; "divert" also quietens it here. */
    void control(std::wstring const& name, bridge::JsonObject const& fields);

    /**
     * Ends it, once: tells the app ([tellApp]) and the source ([tellSource], with `stop`), and
     * closes the window, showing [why] for a moment. Main thread.
     */
    void finish(std::optional<std::wstring> why, bool tellApp, bool tellSource, bool byPerson = false);

private:
    void run();
    void video(Frame const& frame);
    void heard(bridge::JsonObject const& message);
    void askKeyFrame();
    void send(uint8_t track, std::wstring const& name, bridge::JsonObject const& fields);
    std::wstring shortId() const { return setup.id.substr(0, 6); }
    std::wstring inputSummary();

    Setup setup;
    std::shared_ptr<Gpu> gpu;
    std::unique_ptr<Mirror> mirror;
    std::unique_ptr<Previewer> previewer;
    std::unique_ptr<Player> player;
    std::shared_ptr<Channel> channel;
    std::mutex channelLock;
    std::atomic<bool> ended{false};

    // The picture (the receiving thread's).
    std::unique_ptr<VideoDecoder> decoder;
    std::wstring codec;
    int formatWidth = 0;
    int formatHeight = 0;
    Bytes config;
    bool waitingForKey = true;
    int64_t lastAsked = 0;

    // For the notes: how it went (never what it showed).
    std::atomic<int> pictures{0};
    std::atomic<int> refused{0};
    std::atomic<int> asked{0};
    int64_t startedAt = 0;
    int64_t firstPictureAt = 0;
    std::mutex inputsLock;
    std::map<std::wstring, int> inputKinds;
    std::atomic<int> inputs{0};
};

} // namespace live
