// This PC's screen, or one window of it, sent to a phone: the `computer` kind. Captured with
// Windows.Graphics.Capture, encoded by the graphics card, its sound by loopback, the phone's
// touches and keys posted back as the PC's own. As OpenGarden Media's SendSession on a Mac
// (mac/media/Sources/Send.swift).

#pragma once

#include "capture.h"
#include "channel.h"
#include "convert.h"
#include "encoder.h"
#include "inject.h"
#include "sound.h"

#include <condition_variable>
#include <deque>
#include <map>
#include <memory>

namespace live {

/**
 * Frames waiting to go out, and the rule for when the network can't keep up: never queue pictures
 * as delay. Once more than a few are waiting, pictures are dropped until the queue has drained,
 * then a key frame starts the picture afresh. Sound and control always go.
 */
class Outbox {
public:
    struct Item {
        uint8_t track = 0;
        uint8_t flags = 0;
        int64_t pts = 0;
        Bytes payload;
        bool picture() const { return track == track::VIDEO && !(flags & flags::CONFIG); }
    };

    /** A picture and what goes with it (a key frame's setup), as one. */
    void put(std::vector<Item>&& group);

    /** The next to send; nothing once closed. */
    std::optional<Item> take();

    void close();

    /** The queue has drained after a drop: a key frame is wanted. */
    std::function<void()> wantKey;

    static constexpr int BEHIND = 3;

private:
    std::deque<Item> items;
    std::mutex lock;
    std::condition_variable changed;
    bool dropping = false;
    bool closed = false;
};

class SendSession : public std::enable_shared_from_this<SendSession> {
public:
    /** Every session sent now, by id. Main thread. */
    static std::map<std::wstring, std::shared_ptr<SendSession>> all;

    /** Listens on [given] (the app's socket, handed over) or else on a port of its own. Throws when it can't listen. */
    SendSession(std::wstring id, Id const& session, Bytes const& key, bridge::JsonObject const& request, bool sound, std::wstring choice, std::wstring watcher,
                SOCKET given = INVALID_SOCKET);
    ~SendSession();

    int port() const { return listener->port(); }

    /** Main thread: waits for the watcher and for what to show, together, then starts. */
    void start();

    /** Main thread. Stops capturing and sending, says why to the watcher, and to the app unless it asked. Safe twice. */
    void finish(std::optional<std::wstring> why, bool tellApp, bool tellWatcher = true);

    /** A control message from the app's screens, to the watcher. */
    void say(std::wstring const& name, bridge::JsonObject const& fields);

    std::wstring const id;

private:
    void arrived(std::shared_ptr<Channel> channel);
    void chooseDisplay(std::wstring const& display);
    void chose(GraphicsCaptureItem const& item);
    /** Main thread: the graphics device and the encoder made on a thread of their own (an encoder can take seconds to start), then begin(). */
    void prepare();
    void begin();
    void stopCapture();
    void picture(Picture const& picture);
    void encoded(VideoEncoder::Unit&& unit);
    void keyFrame();
    void control(std::wstring const& name, bridge::JsonObject const& fields = nullptr);
    void heard(bridge::JsonObject const& message);
    void sendLoop(std::shared_ptr<Channel> channel);
    void receiveLoop(std::shared_ptr<Channel> channel);

    bridge::JsonObject request;
    bool wantsSound;
    std::wstring choice;
    /** Closes Windows' picker, while it waits for the person to choose. */
    std::function<void()> closePicker;
    std::wstring watcher;
    std::unique_ptr<Channel::Listener> listener;
    std::shared_ptr<Channel> channel;
    GraphicsCaptureItem item{nullptr};
    std::shared_ptr<Gpu> gpu;
    std::unique_ptr<Capture> capture;
    std::shared_ptr<Converter> converter;
    bool preparing = false;
    std::shared_ptr<VideoEncoder> encoder;
    std::unique_ptr<Loopback> sound;
    std::unique_ptr<Injector> injector;
    std::function<RECT()> area;
    /** The window shared, when one is (under areaLock): brought in front before the phone presses. */
    HWND window = nullptr;
    std::mutex areaLock;
    Outbox outbox;
    std::atomic<bool> ended{false};
    std::optional<std::wstring> endedWhy;

    /** How many of each kind of input the watcher sent, for the log when it ends (never what). */
    std::map<std::wstring, int> inputs;
    std::mutex inputsLock;
    std::atomic<bool> paused{false};
    int maxSide;
    int fps;
    int bitrate;
    std::optional<int> cap;
    int width = 0;
    int height = 0;
    /**
     * The picture's own size the encoder was made for (before it was made smaller). Pictures of
     * another size (a window restored, resized, or picked before it was drawn) make it again.
     * Under codingLock, with converter and encoder as pictures use them.
     */
    int sourceWidth = 0;
    int sourceHeight = 0;
    std::mutex codingLock;
    std::atomic<bool> resizing{false};
    /** Which encoder's units go out: one made later outdates those before it. */
    std::atomic<int> encoderMade{0};
    /** The size sent for a picture of [w] x [h]: as asked (exact), else at most maxSide, even, at least 128 a side. */
    std::pair<int, int> madeSize(double w, double h) const;
    /** Main thread: the encoder made again for pictures of [w] x [h]. */
    void resize(int w, int h);
    void sendFormat();
    std::mutex pictureLock;
    winrt::com_ptr<ID3D11Texture2D> lastPicture;
    int64_t lastAt = 0;
};

} // namespace live
