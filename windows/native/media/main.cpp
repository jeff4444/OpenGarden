// OpenGarden Media for Windows: the program that sends and shows live sessions (docs/PROTOCOL.md,
// "Live sessions (channel 17)"). This PC's screen to a phone, and later a phone's screen here. It
// is its own process, as on a Mac (mac/media), so an encoder's or a decoder's trouble never stalls
// the clipboard, the AirPods or the device pages; the app starts it when a session needs it. It
// makes no decisions: the app says what to send and show over the same bridge as the native layer
// (one JSON object a line), and the picture, sound and input go over each session's own
// connection, never through the app.

#include "capture.h"
#include "channel.h"
#include "convert.h"
#include "encoder.h"
#include "screens.h"
#include "selftest.h"
#include "send.h"

#include <fstream>
#include <map>

namespace {

void print(std::string const& line) {
    std::string out = line + "\n";
    DWORD written = 0;
    HANDLE handle = GetStdHandle(STD_OUTPUT_HANDLE);
    if (handle && handle != INVALID_HANDLE_VALUE) WriteFile(handle, out.data(), static_cast<DWORD>(out.size()), &written, nullptr);
}

/**
 * `--test-encode <seconds> <file.h264>`: the main display captured and encoded as a session would
 * be (at most 1920 a side, 30 a second), into an Annex-B file, and what came out counted.
 */
int testEncode(int seconds, std::wstring const& path) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    try {
        auto gpu = live::Gpu::make();
        auto item = live::displayItem(MonitorFromPoint({0, 0}, MONITOR_DEFAULTTOPRIMARY));
        auto size = item.Size();
        double scale = std::min(1.0, 1920.0 / std::max(size.Width, size.Height));
        int width = static_cast<int>(size.Width * scale) & ~1;
        int height = static_cast<int>(size.Height * scale) & ~1;
        print("display " + std::to_string(size.Width) + "x" + std::to_string(size.Height) + " on " + bridge::utf8(gpu->adapterName) +
              ", encoding " + std::to_string(width) + "x" + std::to_string(height));
        std::ofstream file(path, std::ios::binary);
        std::mutex counting;
        int pictures = 0, units = 0, keys = 0, configs = 0, keysWithConfig = 0;
        size_t bytes = 0;
        live::Converter converter(gpu, width, height);
        live::VideoEncoder encoder(gpu, width, height, 30, 8'000'000, [&](live::VideoEncoder::Unit&& unit) {
            std::lock_guard<std::mutex> held(counting);
            if (!unit.config.empty()) {
                configs++;
                file.write(reinterpret_cast<char const*>(unit.config.data()), static_cast<std::streamsize>(unit.config.size()));
            }
            file.write(reinterpret_cast<char const*>(unit.data.data()), static_cast<std::streamsize>(unit.data.size()));
            units++;
            bytes += unit.data.size();
            if (unit.key) {
                keys++;
                if (!unit.config.empty()) keysWithConfig++;
            }
        });
        print("encoder: " + bridge::utf8(encoder.name));
        live::Capture capture(gpu, item, [&](live::Picture const& picture) {
            {
                std::lock_guard<std::mutex> held(counting);
                pictures++;
            }
            encoder.encode(converter.convert(picture.texture, picture.width, picture.height), picture.pts);
        }, nullptr);
        capture.start();
        for (int s = 0; s < seconds * 10; s++) {
            Sleep(100);
            if (s == seconds * 5) encoder.keyFrame();
        }
        capture.stop();
        encoder.close();
        std::lock_guard<std::mutex> held(counting);
        print("captured " + std::to_string(pictures) + " pictures; encoded " + std::to_string(units) + " units, " + std::to_string(keys) +
              " key frames (" + std::to_string(keysWithConfig) + " with SPS/PPS), " + std::to_string(bytes / 1024) + " KB");
        return units > 0 && keys > 0 && keysWithConfig == keys ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    } catch (winrt::hresult_error const& e) {
        print("failed: " + bridge::utf8(std::wstring(e.message())));
    }
    return 1;
}

/**
 * `--test-watch <host> <port> <session> <key> <seconds>`: a watcher, as a phone is one, for trying a
 * source on this PC: connects, asks for a key frame, and counts what comes. Sends no input.
 */
int testWatch(std::wstring const& host, int port, std::wstring const& session, std::wstring const& key, int seconds) {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();
    auto id = live::sessionBytes(session);
    auto secret = live::base64url(key);
    if (!id || !secret || secret->size() != 32) {
        print("a session id and a 32-byte key, base64url");
        return 2;
    }
    try {
        auto channel = live::Channel::connect({host}, port, *id, *secret, 5000);
        print("in: the source is " + bridge::utf8(bridge::text(channel->peer, L"app")));
        std::map<std::string, int> counts;
        size_t videoBytes = 0, audioBytes = 0;
        int64_t firstPts = -1, lastPts = -1;
        bool configFirst = false, sawPicture = false;
        std::atomic<bool> done{false};
        std::thread timer([&] {
            Sleep(static_cast<DWORD>(seconds) * 1000);
            done = true;
            channel->close();
        });
        Sleep(500);
        channel->sendJson(live::track::CONTROL, L"keyframe");
        try {
            while (!done) {
                live::Frame frame = channel->receive();
                if (frame.track == live::track::CONTROL) {
                    auto message = live::Channel::json(frame);
                    std::string t = message ? bridge::utf8(bridge::text(*message, L"t")) : "?";
                    counts["control " + t]++;
                    if (message && (t == "format" || t == "audio" || t == "ended")) print("  control: " + bridge::utf8(std::wstring(message->Stringify())));
                } else if (frame.track == live::track::VIDEO) {
                    if (frame.flags & live::flags::CONFIG) {
                        counts["video setup"]++;
                        if (!sawPicture) configFirst = true;
                    } else {
                        sawPicture = true;
                        counts[frame.flags & live::flags::KEY ? "video key frames" : "video pictures"]++;
                        videoBytes += frame.payload.size();
                        if (firstPts < 0) firstPts = frame.pts;
                        lastPts = frame.pts;
                    }
                } else if (frame.track == live::track::AUDIO) {
                    counts["audio packets"]++;
                    audioBytes += frame.payload.size();
                }
            }
        } catch (...) {
        }
        timer.join();
        for (auto const& [what, count] : counts) print("  " + what + ": " + std::to_string(count));
        print("  video " + std::to_string(videoBytes / 1024) + " KB over " + std::to_string((lastPts - firstPts) / 1000) + " ms; audio " +
              std::to_string(audioBytes / 1024) + " KB; setup before the first picture: " + (configFirst ? "yes" : "no"));
        return counts["video key frames"] > 0 && configFirst ? 0 : 1;
    } catch (std::exception const& e) {
        print(std::string("failed: ") + e.what());
    }
    return 1;
}

} // namespace

int wmain(int argc, wchar_t** argv) {
    // Positions in real pixels on every display, as capture and SendInput count them.
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    for (int i = 1; i < argc; i++) {
        std::wstring arg = argv[i];
        if (arg == L"--self-test") return live::selfTest(i + 1 < argc ? argv[i + 1] : L"docs\\live-vectors.json");
        if (arg == L"--test-encode") return testEncode(i + 1 < argc ? _wtoi(argv[i + 1]) : 3, i + 2 < argc ? argv[i + 2] : L"test.h264");
        if (arg == L"--test-watch" && i + 5 < argc) return testWatch(argv[i + 1], _wtoi(argv[i + 2]), argv[i + 3], argv[i + 4], _wtoi(argv[i + 5]));
    }
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();

    bridge::on(L"hello", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putNumber(o, L"version", 1);
        bridge::putNumber(o, L"pid", GetCurrentProcessId());
        answer(o);
    });

    /// What this PC can do for live sessions now, for the app's offer.
    bridge::on(L"status", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bool capture = false;
        try {
            capture = winrt::Windows::Graphics::Capture::GraphicsCaptureSession::IsSupported();
        } catch (...) {
        }
        bridge::putFlag(o, L"capture", capture);
        bridge::putArray(o, L"displays", live::displaysJson());
        bridge::JsonArray encodes;
        if (capture) {
            encodes.Append(bridge::JsonValue::CreateStringValue(L"h264"));
            encodes.Append(bridge::JsonValue::CreateStringValue(L"pcm"));
        }
        bridge::putArray(o, L"encodes", encodes);
        bridge::putArray(o, L"decodes", bridge::JsonArray());
        answer(o);
    });

    /// Sends this PC's screen: {session, key, request, watcher, choice?, socket?}. `choice` is what
    /// "pick" answered, for a session the person chose before it was asked for; without it, and
    /// without a display, the picker opens now. `socket` is one the app listens on and handed to
    /// this process (so Windows Firewall asks nothing of Media); without it, or when it can't be
    /// had, Media listens itself. Answers the port to give the watcher and the codecs chosen; the
    /// watcher may connect for 30 seconds.
    bridge::on(L"send", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        std::wstring id = bridge::text(ask, L"session");
        auto session = live::sessionBytes(id);
        auto key = live::base64url(bridge::text(ask, L"key"));
        if (!session || !key || key->size() != 32 || !ask.HasKey(L"request")) {
            answer(bridge::failed(L"failed"));
            return;
        }
        auto request = ask.GetNamedObject(L"request");
        if (bridge::text(request, L"kind") != L"computer") {
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"not-offered");
            answer(o);
            return;
        }
        // H.264 is what this PC encodes; a watcher that wants only something else can't have it.
        auto video = request.HasKey(L"video") && request.GetNamedValue(L"video").ValueType() == winrt::Windows::Data::Json::JsonValueType::Object
                         ? request.GetNamedObject(L"video") : nullptr;
        auto codecs = video ? bridge::texts(video, L"codecs") : std::vector<std::wstring>{};
        if (!video || (!codecs.empty() && std::find(codecs.begin(), codecs.end(), L"h264") == codecs.end())) {
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"codec");
            answer(o);
            return;
        }
        bool sound = false;
        if (request.HasKey(L"audio") && request.GetNamedValue(L"audio").ValueType() == winrt::Windows::Data::Json::JsonValueType::Object) {
            auto wanted = bridge::texts(request.GetNamedObject(L"audio"), L"codecs");
            sound = wanted.empty() || std::find(wanted.begin(), wanted.end(), L"pcm") != wanted.end();
        }
        try {
            SOCKET given = live::Channel::Listener::adopt(bridge::text(ask, L"socket"));
            if (ask.HasKey(L"socket") && given == INVALID_SOCKET) bridge::log(L"couldn't take the app's socket (" + std::to_wstring(WSAGetLastError()) + L"); listening here");
            if (!ask.HasKey(L"socket")) bridge::log(L"no socket from the app; listening here");
            auto sending = std::make_shared<live::SendSession>(id, *session, *key, request, sound, bridge::text(ask, L"choice"),
                                                               bridge::text(ask, L"watcher", L"The phone"), given);
            sending->start();
            bridge::JsonObject o;
            bridge::putNumber(o, L"port", sending->port());
            bridge::putText(o, L"video", L"h264");
            if (sound) bridge::putText(o, L"audio", L"pcm");
            answer(o);
        } catch (std::exception const& e) {
            bridge::log(L"couldn't listen for a session: " + bridge::wide(e.what()));
            answer(bridge::failed(L"failed"));
        }
    });

    /// Shows a phone's screen here: not yet on a PC.
    bridge::on(L"watch", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putText(o, L"error", L"not-offered");
        answer(o);
    });

    /// Ends a session, quietly: the app already knows.
    bridge::on(L"end", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        auto found = live::SendSession::all.find(bridge::text(ask, L"session"));
        if (found != live::SendSession::all.end()) {
            std::optional<std::wstring> why;
            if (ask.HasKey(L"why")) why = bridge::text(ask, L"why");
            found->second->finish(why, false);
        }
        answer(bridge::JsonObject());
    });

    /// "Show this PC on a phone": the person chooses the screen or a window in Windows' picker
    /// first, and the session that follows sends it. Answers once they have chosen ({choice}, to
    /// give "send") or cancelled.
    bridge::on(L"pick", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        live::pick([answer](live::GraphicsCaptureItem const& item, std::wstring const& why) {
            bridge::JsonObject o;
            if (item) {
                bridge::putFlag(o, L"picked", true);
                bridge::putText(o, L"choice", live::keep(item));
            } else {
                bridge::putText(o, L"error", why.empty() ? L"failed" : why);
            }
            answer(o);
        });
    });

    /// A control message from the app's screens, {session, message}, sent as it is on the session's
    /// control track.
    bridge::on(L"session.control", [](bridge::JsonObject const& ask, bridge::Answer const& answer) {
        auto found = live::SendSession::all.find(bridge::text(ask, L"session"));
        if (found == live::SendSession::all.end() || !ask.HasKey(L"message")) {
            bridge::JsonObject o;
            bridge::putText(o, L"error", L"missing");
            answer(o);
            return;
        }
        auto message = ask.GetNamedObject(L"message");
        bridge::JsonObject fields;
        for (auto const& pair : message) {
            if (pair.Key() != L"t") fields.SetNamedValue(pair.Key(), pair.Value());
        }
        found->second->say(bridge::text(message, L"t"), fields);
        answer(bridge::JsonObject());
    });

    // A graphics card's encoder can take seconds to start the first time in a process (its driver
    // loading): one is started and closed now, while nobody waits for it.
    std::thread([] {
        winrt::init_apartment(winrt::apartment_type::multi_threaded);
        try {
            int64_t began = live::nowMicroseconds();
            auto gpu = live::Gpu::make();
            live::VideoEncoder warm(gpu, 640, 360, 30, 1'000'000, nullptr);
            warm.close();
            bridge::log(L"encoder warmed in " + std::to_wstring((live::nowMicroseconds() - began) / 1000) + L" ms");
        } catch (...) {
        }
    }).detach();

    // The app has gone: end every session, telling the other ends, then stop.
    bridge::atExit([] {
        auto sessions = live::SendSession::all;
        for (auto& [id, session] : sessions) session->finish(L"OpenGarden stopped", false);
        Sleep(400);
    });

    return bridge::run();
}
