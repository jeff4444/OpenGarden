// Another device's screen, shown here: see watch.h.

#include "watch.h"
#include "sound.h"
#include "webcam.h"

#include <thread>

namespace live {

std::map<std::wstring, std::shared_ptr<WatchSession>> WatchSession::all;

namespace {

/** Whether an access unit holds a picture that needs no other: an IDR (H.264) or an IRAP (H.265). */
bool holdsKey(Bytes const& data, bool h265) {
    size_t n = data.size();
    for (size_t i = 0; i + 3 < n; i++) {
        if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 1) continue;
        uint8_t header = data[i + 3];
        if (h265) {
            int type = (header >> 1) & 0x3F;
            if (type >= 16 && type <= 21) return true;
        } else if ((header & 0x1F) == 5) {
            return true;
        }
        i += 2;
    }
    return false;
}

} // namespace

WatchSession::WatchSession(Setup setup) : setup(std::move(setup)), codec(this->setup.video) {}

WatchSession::~WatchSession() {
    if (player) player->stop();
}

void WatchSession::start() {
    all[setup.id] = shared_from_this();
    startedAt = nowMicroseconds();
    bool window = setup.output == L"window" && !setup.video.empty();
    bool picture = !setup.video.empty() && (window || setup.output == L"webcam" || setup.output == L"preview");
    bridge::log(L"watch " + shortId() + L": " + setup.kind + L" to " + (picture ? setup.output : std::wstring(L"no picture")) + L", video " +
                (setup.video.empty() ? L"none" : setup.video) + L", sound " + (setup.audio.empty() ? L"none" : setup.audio) +
                (setup.control ? L", with control" : L""));
    if (picture) gpu = Gpu::make();
    if (picture && setup.output != L"window") {
        // OpenGarden's own screens get small pictures: the Camera tab's view a dozen and more a
        // second; the tray panel's thumbnail of the webcam a few (as a Mac sends 1 in 8).
        std::weak_ptr<WatchSession> weak = shared_from_this();
        auto id = setup.id;
        previewer = std::make_unique<Previewer>(gpu, setup.output == L"webcam" ? 250 : 66, [weak, id](std::string const& jpeg) {
            bridge::post([weak, id, jpeg] {
                auto self = weak.lock();
                if (!self || self->ended) return;
                bridge::JsonObject said;
                bridge::putText(said, L"session", id);
                bridge::putText(said, L"jpeg", bridge::wide(jpeg));
                bridge::say(L"preview", said);
            });
        });
    }
    if (window) {
        std::weak_ptr<WatchSession> weak = shared_from_this();
        Mirror::Setup look{setup.title, setup.kind, setup.control, !setup.audio.empty(), setup.divert, setup.separate, setup.via, setup.hidden};
        Mirror::Events events;
        events.input = [weak](std::wstring const& name, bridge::JsonObject const& fields) {
            if (auto self = weak.lock()) {
                {
                    std::lock_guard<std::mutex> held(self->inputsLock);
                    self->inputKinds[name]++;
                    self->inputs++;
                }
                self->send(track::INPUT, name, fields);
            }
        };
        events.control = [weak](std::wstring const& name, bridge::JsonObject const& fields) {
            if (auto self = weak.lock()) self->send(track::CONTROL, name, fields);
        };
        events.soundHere = [weak](bool on) {
            if (auto self = weak.lock(); self && self->player) self->player->mute(!on);
        };
        events.closed = [weak] {
            bridge::post([weak] {
                if (auto self = weak.lock()) self->finish(std::nullopt, true, true, true);
            });
        };
        mirror = std::make_unique<Mirror>(gpu, look, events);
    }
    if (!setup.audio.empty()) {
        // 50 ms behind, an app's sound too: a Mac plays an app's 200 ms behind and holds its
        // picture back to match, which this window doesn't yet, so it would lag the picture.
        player = std::make_unique<Player>(50);
        player->mute(!setup.divert);
    }
    auto self = shared_from_this();
    std::thread([self] { self->run(); }).detach();
}

void WatchSession::run() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    // A webcam feeds a call that may go on with nobody touching the PC: it stays awake for it
    // (the screen may still sleep).
    if (setup.output == L"webcam") SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED);
    std::shared_ptr<Channel> connected;
    try {
        auto made = Channel::connect(setup.hosts, setup.port, setup.session, setup.key, 5000);
        connected.reset(made.release());
    } catch (std::exception const& e) {
        bridge::log(L"watch " + shortId() + L": didn't connect: " + bridge::wide(e.what()));
        auto self = shared_from_this();
        bridge::post([self] { self->finish(self->setup.title + L" didn't answer", true, false); });
        return;
    }
    {
        std::lock_guard<std::mutex> held(channelLock);
        if (ended) {
            // Ended while it connected: nobody to tell.
            connected->close();
            return;
        }
        channel = connected;
    }
    bridge::log(L"watch " + shortId() + L": connected to " + bridge::text(connected->peer, L"app", L"the source"));
    auto self = shared_from_this();
    bridge::post([self] {
        if (self->ended) return;
        bridge::JsonObject said;
        bridge::putText(said, L"session", self->setup.id);
        bridge::say(L"watching", said);
    });
    // A picture to start from, whatever the source had sent before.
    askKeyFrame();
    try {
        while (true) {
            Frame frame = connected->receive();
            if (frame.track == track::VIDEO) {
                video(frame);
            } else if (frame.track == track::AUDIO) {
                if (player) player->packet(frame.payload, (frame.flags & 2) != 0);
            } else if (frame.track == track::CONTROL) {
                if (auto message = Channel::json(frame)) heard(*message);
            }
        }
    } catch (...) {
        bridge::post([self] { self->finish(L"The connection to " + self->setup.title + L" was lost", true, false); });
    }
    decoder.reset();
    SetThreadExecutionState(ES_CONTINUOUS);
}

void WatchSession::heard(bridge::JsonObject const& message) {
    std::wstring name = bridge::text(message, L"t");
    auto self = shared_from_this();
    if (name == L"hello") return;
    if (name == L"ended") {
        std::wstring why = bridge::text(message, L"why");
        bridge::post([self, why] { self->finish(why.empty() ? std::nullopt : std::optional<std::wstring>(why), true, false); });
        return;
    }
    if (name == L"audio") {
        if (player && !player->configure(bridge::text(message, L"codec", L"pcm"), static_cast<int>(bridge::number(message, L"rate", 48000)),
                                         static_cast<int>(bridge::number(message, L"channels", 2)))) {
            bridge::log(L"watch " + shortId() + L": no player for " + bridge::text(message, L"codec"));
        }
        return;
    }
    if (name == L"format") {
        int w = static_cast<int>(bridge::number(message, L"width"));
        int h = static_cast<int>(bridge::number(message, L"height"));
        if (w <= 0 || h <= 0) return;
        std::wstring now = bridge::text(message, L"codec", L"h264");
        if (now != codec) {
            // Another codec from here on: a decoder for it, from its next key frame.
            codec = now;
            decoder.reset();
            config.clear();
            waitingForKey = true;
        }
        if (w != formatWidth || h != formatHeight) {
            // A decoder told one size may not take another: the next is told the new one.
            formatWidth = w;
            formatHeight = h;
            decoder.reset();
            waitingForKey = true;
        }
        if (mirror) mirror->format(w, h, static_cast<int>(bridge::number(message, L"rotation")), bridge::flag(message, L"mirrored"));
        if (previewer) previewer->format(static_cast<int>(bridge::number(message, L"rotation")), bridge::flag(message, L"mirrored"));
        bridge::log(L"watch " + shortId() + L": format " + std::to_wstring(w) + L"x" + std::to_wstring(h) + L" " + codec);
    }
    // The format, and what this end doesn't handle itself (camera.state, say), go to the app too.
    auto copy = message;
    bridge::post([self, copy] {
        if (self->ended) return;
        bridge::JsonObject said;
        bridge::putText(said, L"session", self->setup.id);
        bridge::putObject(said, L"message", copy);
        bridge::say(L"control", said);
    });
}

void WatchSession::video(Frame const& frame) {
    if (!gpu || codec.empty()) return;
    bool h265 = codec == L"h265";
    // The codec's setup (SPS and PPS; VPS too for H.265), kept for the key frames after it.
    if (frame.flags & 2) {
        config = frame.payload;
        return;
    }
    bool key = (frame.flags & 1) != 0 || holdsKey(frame.payload, h265);
    if (waitingForKey && !key) {
        askKeyFrame();
        return;
    }
    // The decoder is told the picture's size, which comes in the source's `format`, always first.
    if (formatWidth <= 0 || formatHeight <= 0) return;
    if (!decoder) {
        try {
            decoder = std::make_unique<VideoDecoder>(gpu, h265 ? VideoCodec::H265 : VideoCodec::H264, formatWidth, formatHeight);
            bridge::log(L"watch " + shortId() + L": decoder " + decoder->name + (decoder->onGpu ? L" on the graphics card" : L" in memory"));
        } catch (std::exception const& e) {
            bridge::log(L"watch " + shortId() + L": no decoder: " + bridge::wide(e.what()));
            askKeyFrame();
            return;
        }
    }
    Bytes data;
    if (key && !config.empty()) {
        data = config;
        data.insert(data.end(), frame.payload.begin(), frame.payload.end());
    }
    Bytes const& given = data.empty() ? frame.payload : data;
    bool taken = decoder->decode(given, frame.pts, [&](VideoDecoder::Picture const& picture) {
        if (pictures++ == 0) {
            firstPictureAt = nowMicroseconds();
            bridge::log(L"watch " + shortId() + L": first picture, " + std::to_wstring(picture.width) + L"x" + std::to_wstring(picture.height) + L", " +
                        std::to_wstring((firstPictureAt - startedAt) / 1000) + L" ms after asking");
        }
        if (mirror) mirror->show(picture);
        // The webcam's picture: upright, unmirrored and at the size asked for already, as the phone
        // sends a webcam's, so it goes to the camera as it is.
        if (setup.output == L"webcam") cameraMeeting().put(*gpu, picture.texture, picture.subresource, picture.width, picture.height);
        if (previewer) previewer->offer(picture);
    });
    if (!taken) {
        // A picture the decoder couldn't take: everything after it waits for the next key frame.
        refused++;
        waitingForKey = true;
        decoder->flush();
        askKeyFrame();
        return;
    }
    if (key) waitingForKey = false;
}

/** Asks the source for a key frame, at most twice a second. */
void WatchSession::askKeyFrame() {
    int64_t now = nowMicroseconds();
    if (now - lastAsked < 500'000) return;
    lastAsked = now;
    asked++;
    send(track::CONTROL, L"keyframe", bridge::JsonObject());
}

void WatchSession::send(uint8_t track, std::wstring const& name, bridge::JsonObject const& fields) {
    std::shared_ptr<Channel> to;
    {
        std::lock_guard<std::mutex> held(channelLock);
        to = channel;
    }
    if (!to || ended) return;
    try {
        to->sendJson(track, name, fields);
    } catch (...) {
    }
}

std::wstring WatchSession::inputSummary() {
    std::lock_guard<std::mutex> held(inputsLock);
    std::wstring out;
    for (auto const& [kind, count] : inputKinds) out += (out.empty() ? L"" : L", ") + std::to_wstring(count) + L" " + kind;
    return out;
}

void WatchSession::control(std::wstring const& name, bridge::JsonObject const& fields) {
    if (name == L"divert" && player) player->mute(!bridge::flag(fields, L"on"));
    send(track::CONTROL, name, fields);
}

void WatchSession::finish(std::optional<std::wstring> why, bool tellApp, bool tellSource, bool byPerson) {
    if (ended) return;
    if (tellSource) send(track::CONTROL, L"stop", bridge::JsonObject());
    ended = true;
    bridge::log(L"watch " + shortId() + L": ended" + (why ? L": " + *why : L"") + (byPerson ? L" (closed here)" : tellApp ? L"" : L" (by the app)") + L"; " +
                std::to_wstring(pictures.load()) + L" pictures, " + std::to_wstring(refused.load()) + L" refused, " + std::to_wstring(asked.load()) +
                L" key frames asked for" + (player ? L"; sound: " + player->tally() : L"") + (inputs ? L"; input sent: " + inputSummary() : L""));
    std::shared_ptr<Channel> closing;
    {
        std::lock_guard<std::mutex> held(channelLock);
        closing = channel;
    }
    // A moment for `stop` to go, then the connection closes, and the receiving with it.
    if (closing) bridge::after(200, [closing] { closing->close(); });
    if (mirror) mirror->close(byPerson ? std::nullopt : why);
    if (player) player->stop();
    if (tellApp) {
        bridge::JsonObject said;
        bridge::putText(said, L"session", setup.id);
        if (why) bridge::putText(said, L"why", *why);
        if (byPerson) bridge::putText(said, L"by", L"person");
        bridge::say(L"ended", said);
    }
    // Kept while the window shows why, then let go (unless another session has the id by then).
    std::weak_ptr<WatchSession> weak = shared_from_this();
    auto id = setup.id;
    bridge::after(2500, [weak, id] {
        auto found = all.find(id);
        if (found != all.end() && found->second == weak.lock()) all.erase(found);
    });
}

} // namespace live
