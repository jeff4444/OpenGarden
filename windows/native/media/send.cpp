// This PC's screen to a phone: see send.h.

#include "send.h"

#include "screens.h"

namespace live {

std::map<std::wstring, std::shared_ptr<SendSession>> SendSession::all;

void Outbox::put(std::vector<Item>&& group) {
    std::lock_guard<std::mutex> held(lock);
    if (closed) return;
    for (auto const& item : group) {
        if (!item.picture()) continue;
        if (item.flags & flags::KEY) {
            // A key frame makes the pictures before it moot.
            items.erase(std::remove_if(items.begin(), items.end(), [](Item const& i) { return i.picture(); }), items.end());
            dropping = false;
        } else if (dropping || std::count_if(items.begin(), items.end(), [](Item const& i) { return i.picture(); }) >= BEHIND) {
            dropping = true;
            return;
        }
        break;
    }
    for (auto& item : group) items.push_back(std::move(item));
    changed.notify_one();
}

std::optional<Outbox::Item> Outbox::take() {
    std::unique_lock<std::mutex> held(lock);
    while (items.empty() && !closed) {
        if (dropping) {
            // The queue drained after a drop: a key frame starts the picture afresh.
            dropping = false;
            if (wantKey) {
                auto want = wantKey;
                held.unlock();
                want();
                held.lock();
                continue;
            }
        }
        changed.wait_for(held, std::chrono::milliseconds(50));
    }
    if (closed) return std::nullopt;
    Item out = std::move(items.front());
    items.pop_front();
    return out;
}

void Outbox::close() {
    std::lock_guard<std::mutex> held(lock);
    closed = true;
    changed.notify_all();
}

SendSession::SendSession(std::wstring id, Id const& session, Bytes const& key, bridge::JsonObject const& request, bool sound, std::wstring choice,
                         std::wstring watcher, SOCKET given)
    : id(std::move(id)), request(request), wantsSound(sound), choice(std::move(choice)), watcher(std::move(watcher)) {
    auto video = request.HasKey(L"video") ? request.GetNamedObject(L"video") : bridge::JsonObject();
    maxSide = static_cast<int>(bridge::number(video, L"maxSide", 1920));
    fps = std::clamp(static_cast<int>(bridge::number(video, L"fps", 60)), 1, 120);
    if (video.HasKey(L"bitrate") && video.GetNamedValue(L"bitrate").ValueType() == winrt::Windows::Data::Json::JsonValueType::Number) {
        cap = static_cast<int>(video.GetNamedNumber(L"bitrate"));
    }
    bitrate = std::min(cap.value_or(8'000'000), 8'000'000);
    // Made once, before any thread uses it; it asks where the picture is at each touch. Only when
    // the person here allowed the watcher to use this PC (security #6): otherwise there is none,
    // and the watcher's touches and keys are dropped, whatever it sends.
    if (bridge::flag(request, L"control", false)) injector = std::make_unique<Injector>(
        [this] {
            std::lock_guard<std::mutex> held(areaLock);
            return area ? area() : RECT{};
        },
        [this] {
            HWND shared;
            {
                std::lock_guard<std::mutex> held(areaLock);
                shared = window;
            }
            bringForward(shared);
        });
    listener = std::make_unique<Channel::Listener>(session, key, given);
}

SendSession::~SendSession() { stopCapture(); }

void SendSession::start() {
    all[id] = shared_from_this();
    auto self = shared_from_this();
    std::thread([self] {
        try {
            auto made = self->listener->accept(30000);
            std::shared_ptr<Channel> connected(made.release());
            bridge::post([self, connected] { self->arrived(connected); });
        } catch (std::exception const& e) {
            bridge::log(L"session " + self->id.substr(0, 6) + L": no watcher: " + bridge::wide(e.what()));
            bridge::post([self] { self->finish(self->watcher + L" didn't connect", true); });
        } catch (...) {
            bridge::post([self] { self->finish(self->watcher + L" didn't connect", true); });
        }
    }).detach();
    std::wstring display = bridge::text(request, L"display");
    bridge::log(L"session " + id.substr(0, 6) + L": port " + std::to_wstring(port()) + L", " +
                (!display.empty() ? L"display " + display : !choice.empty() ? std::wstring(L"what was picked") : std::wstring(L"the picker")));
    if (!display.empty()) {
        chooseDisplay(display);
    } else if (!choice.empty()) {
        if (auto chosen = take(choice)) chose(chosen);
        else finish(L"What was chosen to show has gone", true);
    } else {
        closePicker = pick([self](GraphicsCaptureItem const& picked, std::wstring const& why) {
            bridge::log(L"session " + self->id.substr(0, 6) + L": picker " + (picked ? std::wstring(L"chose") : why));
            if (picked) self->chose(picked);
            else self->finish(why == L"cancelled" ? L"Nothing was chosen to show" : L"Windows didn't let OpenGarden show the screen", true);
        });
    }
}

/** A whole display, asked for by the phone. */
void SendSession::chooseDisplay(std::wstring const& id) {
    auto found = display(id);
    if (!found && id != L"main") found = display(L"main");
    if (!found) {
        finish(L"That display isn't there", true);
        return;
    }
    try {
        chose(displayItem(found->monitor));
    } catch (...) {
        finish(L"Windows didn't let OpenGarden show the screen", true);
    }
}

void SendSession::chose(GraphicsCaptureItem const& chosen) {
    if (ended) return;
    item = chosen;
    {
        std::lock_guard<std::mutex> held(areaLock);
        auto found = locate(chosen);
        area = found.area;
        window = found.window;
    }
    prepare();
}

void SendSession::prepare() {
    if (preparing || encoder || !item || ended) return;
    preparing = true;
    auto self = shared_from_this();
    auto size = item.Size();
    auto video = request.HasKey(L"video") ? request.GetNamedObject(L"video") : bridge::JsonObject();
    double w = size.Width, h = size.Height;
    // What was picked can say a size of next to nothing (a window not yet drawn, say): its place on
    // the screen then says how big it is.
    {
        std::lock_guard<std::mutex> held(areaLock);
        if (area) {
            RECT r = area();
            w = std::max<double>(w, r.right - r.left);
            h = std::max<double>(h, r.bottom - r.top);
        }
    }
    auto [madeWidth, madeHeight] = madeSize(w, h);
    bridge::log(L"session " + id.substr(0, 6) + L": " + std::to_wstring(static_cast<int>(w)) + L"x" + std::to_wstring(static_cast<int>(h)) + L" picked, " +
                std::to_wstring(madeWidth) + L"x" + std::to_wstring(madeHeight) + L" sent");
    {
        std::lock_guard<std::mutex> held(codingLock);
        sourceWidth = static_cast<int>(w);
        sourceHeight = static_cast<int>(h);
    }
    int rate = fps, bits = bitrate;
    auto device = gpu;
    int made1 = ++encoderMade;
    std::thread([self, device, madeWidth, madeHeight, rate, bits, made1] {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        try {
            int64_t began = nowMicroseconds();
            auto made = device ? device : Gpu::make();
            auto converting = std::make_shared<Converter>(made, madeWidth, madeHeight);
            auto encoding = std::make_shared<VideoEncoder>(made, madeWidth, madeHeight, rate, bits, [self, made1](VideoEncoder::Unit&& unit) {
                if (made1 == self->encoderMade) self->encoded(std::move(unit));
            });
            bridge::log(L"encoder " + encoding->name + L" ready in " + std::to_wstring((nowMicroseconds() - began) / 1000) + L" ms");
            bridge::post([self, made, converting, encoding, madeWidth, madeHeight] {
                self->preparing = false;
                if (self->ended) {
                    encoding->close();
                    return;
                }
                self->gpu = made;
                {
                    std::lock_guard<std::mutex> held(self->codingLock);
                    self->converter = converting;
                    self->encoder = encoding;
                }
                self->width = madeWidth;
                self->height = madeHeight;
                self->begin();
            });
        } catch (std::exception const& e) {
            bridge::log(L"sending didn't start: " + bridge::wide(e.what()));
            bridge::post([self] {
                self->preparing = false;
                self->finish(L"This PC's encoder didn't start", true);
            });
        } catch (winrt::hresult_error const& e) {
            bridge::log(L"sending didn't start: " + std::wstring(e.message()));
            bridge::post([self] {
                self->preparing = false;
                self->finish(L"Windows didn't let OpenGarden show the screen", true);
            });
        }
    }).detach();
}

std::pair<int, int> SendSession::madeSize(double w, double h) const {
    auto video = request.HasKey(L"video") ? request.GetNamedObject(L"video") : bridge::JsonObject();
    if (video.HasKey(L"exact") && video.GetNamedValue(L"exact").ValueType() == winrt::Windows::Data::Json::JsonValueType::Object) {
        auto exact = video.GetNamedObject(L"exact");
        w = bridge::number(exact, L"width", w);
        h = bridge::number(exact, L"height", h);
    } else if (std::max(w, h) > maxSide) {
        double scale = maxSide / std::max(w, h);
        w *= scale;
        h *= scale;
    }
    // The encoder takes nothing much smaller (AMD's refuses 64x64): a small window is shown in the
    // middle of a picture of at least this, on black.
    constexpr int SMALLEST = 128;
    return {std::max(SMALLEST, static_cast<int>(w) & ~1), std::max(SMALLEST, static_cast<int>(h) & ~1)};
}

/**
 * The pictures come at another size now (a window restored, resized, or picked before it was
 * drawn, which says next to no size): the encoder is made again at the size those make, on a
 * thread of its own, and the watcher told the new format; the old encoder's last units are
 * dropped, and the new one starts with a key frame and its setup.
 */
void SendSession::resize(int w, int h) {
    if (ended) {
        resizing = false;
        return;
    }
    auto [madeWidth, madeHeight] = madeSize(w, h);
    if (madeWidth == width && madeHeight == height) {
        std::lock_guard<std::mutex> held(codingLock);
        sourceWidth = w;
        sourceHeight = h;
        resizing = false;
        return;
    }
    bridge::log(L"session " + id.substr(0, 6) + L": the picture is " + std::to_wstring(w) + L"x" + std::to_wstring(h) + L" now, " + std::to_wstring(madeWidth) +
                L"x" + std::to_wstring(madeHeight) + L" sent");
    auto self = shared_from_this();
    auto device = gpu;
    int rate = fps, bits = bitrate;
    std::thread([self, device, madeWidth, madeHeight, w, h, rate, bits] {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        try {
            int made = ++self->encoderMade;
            auto converting = std::make_shared<Converter>(device, madeWidth, madeHeight);
            auto encoding = std::make_shared<VideoEncoder>(device, madeWidth, madeHeight, rate, bits, [self, made](VideoEncoder::Unit&& unit) {
                if (made == self->encoderMade) self->encoded(std::move(unit));
            });
            bridge::post([self, converting, encoding, madeWidth, madeHeight, w, h] {
                if (self->ended) {
                    encoding->close();
                    self->resizing = false;
                    return;
                }
                std::shared_ptr<VideoEncoder> old;
                {
                    std::lock_guard<std::mutex> held(self->codingLock);
                    old = self->encoder;
                    self->converter = converting;
                    self->encoder = encoding;
                    self->sourceWidth = w;
                    self->sourceHeight = h;
                }
                self->width = madeWidth;
                self->height = madeHeight;
                {
                    std::lock_guard<std::mutex> held(self->pictureLock);
                    self->lastPicture = nullptr; // of the old size
                }
                self->sendFormat();
                self->resizing = false;
                if (old) std::thread([old] { old->close(); }).detach();
            });
        } catch (...) {
            bridge::log(L"session " + self->id.substr(0, 6) + L": couldn't make the encoder again; the picture stays as it was");
            bridge::post([self, w, h] {
                std::lock_guard<std::mutex> held(self->codingLock);
                self->sourceWidth = w;
                self->sourceHeight = h;
                self->resizing = false;
            });
        }
    }).detach();
}

void SendSession::sendFormat() {
    bridge::JsonObject format;
    bridge::putNumber(format, L"width", width);
    bridge::putNumber(format, L"height", height);
    bridge::putNumber(format, L"rotation", 0);
    bridge::putFlag(format, L"mirrored", false);
    bridge::putText(format, L"codec", L"h264");
    bridge::putNumber(format, L"fps", fps);
    control(L"format", format);
}

void SendSession::arrived(std::shared_ptr<Channel> connected) {
    if (ended) {
        // It ended before the watcher was in: it hears why, not only that the connection went.
        auto why = endedWhy;
        std::thread([connected, why] {
            bridge::JsonObject fields;
            if (why) bridge::putText(fields, L"why", *why);
            try {
                connected->sendJson(track::CONTROL, L"ended", fields);
            } catch (...) {
            }
            connected->close();
        }).detach();
        return;
    }
    channel = connected;
    bridge::log(L"session " + id.substr(0, 6) + L": watcher in");
    auto self = shared_from_this();
    std::thread([self, connected] { self->sendLoop(connected); }).detach();
    std::thread([self, connected] { self->receiveLoop(connected); }).detach();
    begin();
}

/** Main thread: the watcher is in and the encoder ready: capture, encode, send. */
void SendSession::begin() {
    if (!channel || !item || !encoder || capture || ended) return;
    try {
        auto self = shared_from_this();
        bridge::log(L"sending " + std::to_wstring(width) + L"x" + std::to_wstring(height) + L" with " + encoder->name);
        outbox.wantKey = [self] { self->keyFrame(); };
        sendFormat();
        if (wantsSound && !sound) {
            bridge::JsonObject audio;
            bridge::putText(audio, L"codec", L"pcm");
            bridge::putNumber(audio, L"rate", 48000);
            bridge::putNumber(audio, L"channels", 2);
            control(L"audio", audio);
            sound = std::make_unique<Loopback>([self](Bytes&& pcm, int64_t pts) {
                std::vector<Outbox::Item> group(1);
                group[0].track = track::AUDIO;
                group[0].pts = pts;
                group[0].payload = std::move(pcm);
                self->outbox.put(std::move(group));
            });
            sound->start();
        }
        capture = std::make_unique<Capture>(gpu, item, [self](Picture const& p) { self->picture(p); }, [self] {
            bridge::post([self] { self->finish(L"What was being shown has closed", true); });
        });
        capture->start();
        bridge::JsonObject said;
        bridge::putText(said, L"session", id);
        bridge::say(L"sending", said);
    } catch (std::exception const& e) {
        bridge::log(L"sending didn't start: " + bridge::wide(e.what()));
        finish(L"This PC's encoder didn't start", true);
    } catch (winrt::hresult_error const& e) {
        bridge::log(L"sending didn't start: " + std::wstring(e.message()));
        finish(L"Windows didn't let OpenGarden show the screen", true);
    }
}

void SendSession::stopCapture() {
    if (capture) capture->stop();
    capture.reset();
    if (sound) sound->stop();
    sound.reset();
    if (encoder) encoder->close();
}

/** Capture's thread. */
void SendSession::picture(Picture const& p) {
    if (paused || ended) {
        std::lock_guard<std::mutex> held(pictureLock);
        lastAt = p.pts;
        return;
    }
    std::shared_ptr<Converter> converting;
    std::shared_ptr<VideoEncoder> encoding;
    bool otherSize;
    {
        std::lock_guard<std::mutex> held(codingLock);
        converting = converter;
        encoding = encoder;
        otherSize = sourceWidth > 0 && (std::abs(p.width - sourceWidth) > 2 || std::abs(p.height - sourceHeight) > 2);
    }
    if (otherSize && !resizing.exchange(true)) {
        auto self = shared_from_this();
        int w = p.width, h = p.height;
        bridge::post([self, w, h] { self->resize(w, h); });
    }
    if (!converting) return;
    auto converted = converting->convert(p.texture, p.width, p.height);
    {
        std::lock_guard<std::mutex> held(pictureLock);
        lastPicture = converted;
        lastAt = p.pts;
    }
    if (encoding) encoding->encode(converted, p.pts);
}

void SendSession::encoded(VideoEncoder::Unit&& unit) {
    std::vector<Outbox::Item> group;
    if (!unit.config.empty()) {
        Outbox::Item setup;
        setup.track = track::VIDEO;
        setup.flags = flags::CONFIG;
        setup.pts = unit.pts;
        setup.payload = std::move(unit.config);
        group.push_back(std::move(setup));
    }
    Outbox::Item picture;
    picture.track = track::VIDEO;
    picture.flags = unit.key ? flags::KEY : 0;
    picture.pts = unit.pts;
    picture.payload = std::move(unit.data);
    group.push_back(std::move(picture));
    outbox.put(std::move(group));
}

/**
 * A key frame now. Windows.Graphics.Capture sends nothing while the screen is still, so the last
 * picture is encoded again if no new one comes soon.
 */
void SendSession::keyFrame() {
    std::shared_ptr<VideoEncoder> e;
    {
        std::lock_guard<std::mutex> held(codingLock);
        e = encoder;
    }
    if (!e) return;
    e->keyFrame();
    int64_t asked = nowMicroseconds();
    auto self = shared_from_this();
    bridge::post([self, asked] {
        bridge::after(100, [self, asked] {
            winrt::com_ptr<ID3D11Texture2D> picture;
            {
                std::lock_guard<std::mutex> held(self->pictureLock);
                if (self->lastAt >= asked || self->paused || self->ended) return;
                picture = self->lastPicture;
            }
            std::shared_ptr<VideoEncoder> encoding;
            {
                std::lock_guard<std::mutex> held(self->codingLock);
                encoding = self->encoder;
            }
            if (picture && encoding) encoding->encode(picture, nowMicroseconds());
        });
    });
}

void SendSession::control(std::wstring const& name, bridge::JsonObject const& fields) {
    bridge::JsonObject message;
    if (fields) {
        for (auto const& pair : fields) message.SetNamedValue(pair.Key(), pair.Value());
    }
    message.SetNamedValue(L"t", bridge::JsonValue::CreateStringValue(name));
    std::string text = bridge::utf8(std::wstring(message.Stringify()));
    std::vector<Outbox::Item> group(1);
    group[0].track = track::CONTROL;
    group[0].payload.assign(text.begin(), text.end());
    outbox.put(std::move(group));
}

void SendSession::say(std::wstring const& name, bridge::JsonObject const& fields) { control(name, fields); }

void SendSession::sendLoop(std::shared_ptr<Channel> connected) {
    while (auto item = outbox.take()) {
        try {
            connected->send(item->track, item->flags, item->pts, item->payload);
        } catch (...) {
            auto self = shared_from_this();
            bridge::post([self] { self->finish(L"The connection to the phone was lost", true); });
            return;
        }
    }
}

void SendSession::receiveLoop(std::shared_ptr<Channel> connected) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    auto self = shared_from_this();
    try {
        while (true) {
            Frame frame = connected->receive();
            auto message = Channel::json(frame);
            if (!message) continue;
            if (frame.track == track::INPUT) {
                {
                    std::lock_guard<std::mutex> held(inputsLock);
                    inputs[bridge::text(*message, L"t", L"?")]++;
                }
                if (injector) injector->handle(*message);
            } else if (frame.track == track::CONTROL) {
                auto heard = *message;
                bridge::post([self, heard] { self->heard(heard); });
            }
        }
    } catch (...) {
        bridge::post([self] { self->finish(L"The connection to the phone was lost", true); });
    }
}

/** Main thread: what the watcher asks. */
void SendSession::heard(bridge::JsonObject const& message) {
    if (ended) return;
    std::wstring t = bridge::text(message, L"t");
    if (t == L"keyframe") {
        keyFrame();
    } else if (t == L"bitrate") {
        int bps = static_cast<int>(bridge::number(message, L"bps", bitrate));
        bitrate = std::min(bps, cap.value_or(bps));
        if (encoder) encoder->bitrate(bitrate);
    } else if (t == L"pause") {
        paused = bridge::flag(message, L"on", true);
        if (!paused) keyFrame();
    } else if (t == L"switch") {
        if (message.HasKey(L"maxSide")) maxSide = static_cast<int>(bridge::number(message, L"maxSide", maxSide));
        if (message.HasKey(L"fps")) fps = std::clamp(static_cast<int>(bridge::number(message, L"fps", fps)), 1, 120);
        std::wstring display = bridge::text(message, L"display");
        // Only a session asked for as a whole display may move to another: a window the person
        // picked stays that window.
        if (!display.empty() && bridge::text(request, L"display").empty()) display.clear();
        // The picture starts again, same session: the watcher hears its new format, then a key frame.
        stopCapture();
        {
            std::lock_guard<std::mutex> held(codingLock);
            encoder.reset();
            converter.reset();
            sourceWidth = sourceHeight = 0;
        }
        sound.reset();
        if (!display.empty()) {
            item = nullptr;
            chooseDisplay(display);
        } else {
            prepare();
        }
    } else if (t == L"stop") {
        finish(std::nullopt, true, false);
    } else if (t == L"divert" || t == L"hello") {
        // The PC keeps playing its own sound.
    } else {
        // Anything else (camera.*, names added later): the app's screens may know it.
        bridge::JsonObject said;
        bridge::putText(said, L"session", id);
        bridge::putObject(said, L"message", message);
        bridge::say(L"control", said);
    }
}

void SendSession::finish(std::optional<std::wstring> why, bool tellApp, bool tellWatcher) {
    if (ended) return;
    ended = true;
    endedWhy = why;
    std::wstring tally;
    {
        std::lock_guard<std::mutex> held(inputsLock);
        for (auto const& [kind, count] : inputs) tally += (tally.empty() ? L"; input " : L", ") + std::to_wstring(count) + L" " + kind;
    }
    bridge::log(L"session " + id.substr(0, 6) + L": ended" + (why ? L": " + *why : L"") + (tellApp ? L"" : L" (by the app)") + tally);
    listener->close();
    // Whatever the phone still held down here (a shortcut cut off half way, a drag) is let go,
    // not left held for the person at the PC.
    if (injector) {
        if (int let = injector->releaseAll()) bridge::log(L"session " + id.substr(0, 6) + L": let go of " + std::to_wstring(let) + L" still held");
    }
    stopCapture();
    // Nobody is to choose any more: the picker goes too.
    if (closePicker) closePicker();
    if (tellWatcher) {
        bridge::JsonObject fields;
        if (why) bridge::putText(fields, L"why", *why);
        control(L"ended", fields);
    }
    auto self = shared_from_this();
    // A moment for "ended" to go, then the connection closes.
    bridge::after(300, [self] {
        self->outbox.close();
        if (self->channel) self->channel->close();
        std::lock_guard<std::mutex> held(self->codingLock);
        self->encoder.reset();
        all.erase(self->id);
    });
    if (tellApp) {
        bridge::JsonObject said;
        bridge::putText(said, L"session", id);
        if (why) bridge::putText(said, L"why", *why);
        bridge::say(L"ended", said);
    }
}

} // namespace live
