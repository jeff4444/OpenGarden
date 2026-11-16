// `opengarden-media --self-test <docs/live-vectors.json>`: the session's connection, checked
// against core's test vectors byte for byte, and then for real over this PC's own loopback. As
// OpenGarden Media's on a Mac (mac/media/Sources/SelfTest.swift). Prints one line a check, and
// ends 0 when every check passed.

#include "channel.h"
#include "selftest.h"

#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <thread>

namespace live {

namespace {

int problems = 0;

void say(std::string const& line) {
    std::string out = line + "\n";
    DWORD written = 0;
    HANDLE handle = GetStdHandle(STD_OUTPUT_HANDLE);
    if (handle && handle != INVALID_HANDLE_VALUE) WriteFile(handle, out.data(), static_cast<DWORD>(out.size()), &written, nullptr);
}

void check(std::string const& what, bool ok) {
    if (!ok) problems++;
    say((ok ? "  ok    " : "  WRONG ") + what);
}

std::string field(bridge::JsonObject const& o, wchar_t const* name) { return bridge::utf8(bridge::text(o, name)); }

Id id(std::string const& hex) {
    Bytes bytes = fromHex(hex);
    Id out{};
    if (bytes.size() == 16) std::memcpy(out.data(), bytes.data(), 16);
    return out;
}

/** A frame's wire: length (big endian) | sealed | tag. */
Bytes wire(Sealer& sealer, uint64_t counter, uint8_t track, uint8_t flags, int64_t pts, Bytes const& payload) {
    Bytes sealed = sealer.seal(counter, plain(track, flags, pts, payload.data(), payload.size()));
    Bytes out;
    uint32_t length = static_cast<uint32_t>(sealed.size());
    for (int i = 3; i >= 0; i--) out.push_back(static_cast<uint8_t>(length >> (8 * i)));
    out.insert(out.end(), sealed.begin(), sealed.end());
    return out;
}

void vectors(bridge::JsonObject const& v) {
    say("Vectors");
    Bytes sessionKey = fromHex(field(v, L"sessionKey"));
    Id session = id(field(v, L"sessionHex"));
    Id watcherNonce = id(field(v, L"watcherNonce"));
    Id sourceNonce = id(field(v, L"sourceNonce"));

    auto decoded = sessionBytes(bridge::text(v, L"session"));
    check("the session id, base64url, decodes to its 16 bytes", decoded && *decoded == session);
    check("and the hex form too", sessionBytes(bridge::wide(field(v, L"sessionHex"))) == session);

    Bytes watcherGreeting = greeting({Role::WATCHER, session, watcherNonce});
    Bytes sourceGreeting = greeting({Role::SOURCE, session, sourceNonce});
    check("the watcher's greeting", toHex(watcherGreeting.data(), watcherGreeting.size()) == field(v, L"watcherGreeting"));
    check("the source's greeting", toHex(sourceGreeting.data(), sourceGreeting.size()) == field(v, L"sourceGreeting"));
    auto read = readGreeting(sourceGreeting.data(), sourceGreeting.size());
    check("a greeting reads back", read && read->role == Role::SOURCE && read->session == session && read->nonce == sourceNonce);
    Bytes wrong = sourceGreeting;
    wrong[4] = 2;
    check("another version isn't a greeting", !readGreeting(wrong.data(), wrong.size()));

    Keys made = keys(sessionKey, watcherNonce, sourceNonce);
    check("the watcher-to-source key", toHex(made.w2s.data(), 32) == field(v, L"w2s"));
    check("the source-to-watcher key", toHex(made.s2w.data(), 32) == field(v, L"s2w"));

    Bytes watcherStream = watcherGreeting, sourceStream = sourceGreeting;
    struct Side {
        wchar_t const* name;
        Bytes key;
        Bytes* stream;
    } sides[] = {{L"watcherFrames", made.w2s, &watcherStream}, {L"sourceFrames", made.s2w, &sourceStream}};
    for (auto& side : sides) {
        Sealer sealer(side.key);
        Sealer opener(side.key);
        for (auto const& value : v.GetNamedArray(side.name)) {
            auto f = value.GetObject();
            uint64_t counter = static_cast<uint64_t>(bridge::number(f, L"counter"));
            auto track = static_cast<uint8_t>(bridge::number(f, L"track"));
            auto flags = static_cast<uint8_t>(bridge::number(f, L"flags"));
            auto pts = static_cast<int64_t>(bridge::number(f, L"pts"));
            Bytes payload = fromHex(field(f, L"payload"));
            auto n = nonce(counter);
            check(bridge::utf8(side.name) + " " + std::to_string(counter) + ": the nonce", toHex(n.data(), 12) == field(f, L"nonce"));
            Bytes made = wire(sealer, counter, track, flags, pts, payload);
            check(bridge::utf8(side.name) + " " + std::to_string(counter) + ": sealed byte for byte", toHex(made.data(), made.size()) == field(f, L"wire"));
            auto opened = opener.open(counter, made.data() + 4, made.size() - 4);
            auto back = opened ? frame(*opened) : std::nullopt;
            check(bridge::utf8(side.name) + " " + std::to_string(counter) + ": opens to the same frame",
                  back && back->track == track && back->flags == flags && back->pts == pts && back->payload == payload);
            check(bridge::utf8(side.name) + " " + std::to_string(counter) + ": not with another counter", !opener.open(counter + 1, made.data() + 4, made.size() - 4));
            side.stream->insert(side.stream->end(), made.begin(), made.end());
        }
    }
    check("the watcher's whole stream", toHex(watcherStream.data(), watcherStream.size()) == field(v, L"watcherStream"));
    check("the source's whole stream", toHex(sourceStream.data(), sourceStream.size()) == field(v, L"sourceStream"));
}

void loopback() {
    say("Over this PC's loopback");
    Id session{};
    Bytes sid = random(16);
    std::memcpy(session.data(), sid.data(), 16);
    Bytes key = random(32);

    {
        Channel::Listener listener(session, key);
        check("a source listens on a port of its own", listener.port() > 0);
        std::unique_ptr<Channel> source;
        std::string sourceError;
        std::thread accepting([&] {
            try {
                source = listener.accept(10000);
            } catch (std::exception const& e) {
                sourceError = e.what();
            }
        });
        std::unique_ptr<Channel> watcher;
        try {
            watcher = Channel::connect({L"127.0.0.1"}, listener.port(), session, key, 5000);
        } catch (std::exception const& e) {
            say(std::string("  (") + e.what() + ")");
        }
        accepting.join();
        check("the watcher is in, both hellos heard", watcher && source && sourceError.empty());
        if (watcher && source) {
            check("the source heard the watcher's hello", bridge::text(source->peer, L"role") == L"watcher");
            check("the watcher heard the source's hello", bridge::text(watcher->peer, L"role") == L"source");
            Bytes picture = fromHex("00000001658884000ff2a3b4c5d6e7f8");
            source->send(track::VIDEO, flags::KEY, 33333, picture);
            Frame heard = watcher->receive();
            check("a key frame goes from source to watcher", heard.track == track::VIDEO && heard.flags == flags::KEY && heard.pts == 33333 && heard.payload == picture);
            bridge::JsonObject touch;
            bridge::putText(touch, L"a", L"down");
            bridge::putNumber(touch, L"x", 0.5);
            watcher->sendJson(track::INPUT, L"mouse", touch);
            Frame input = source->receive();
            auto message = Channel::json(input);
            check("an input message goes from watcher to source", input.track == track::INPUT && message && bridge::text(*message, L"t") == L"mouse");
        }
    }

    {
        Channel::Listener listener(session, key);
        std::string sourceError;
        std::thread accepting([&] {
            try {
                listener.accept(5000);
            } catch (std::exception const& e) {
                sourceError = e.what();
            }
        });
        bool refused = false;
        try {
            Channel::connect({L"127.0.0.1"}, listener.port(), session, random(32), 3000);
        } catch (...) {
            refused = true;
        }
        accepting.join();
        check("a watcher without the session's key isn't let in", refused && !sourceError.empty());
    }

    {
        Channel::Listener listener(session, key);
        std::unique_ptr<Channel> source;
        std::thread accepting([&] {
            try {
                source = listener.accept(8000);
            } catch (...) {
            }
        });
        Id other = session;
        other[0] ^= 0xFF;
        bool hungUp = false;
        try {
            Channel::connect({L"127.0.0.1"}, listener.port(), other, key, 3000);
        } catch (...) {
            hungUp = true;
        }
        std::unique_ptr<Channel> watcher;
        try {
            watcher = Channel::connect({L"127.0.0.1"}, listener.port(), session, key, 3000);
        } catch (...) {
        }
        accepting.join();
        check("one greeting for another session is hung up on, and the source goes on waiting", hungUp && watcher && source);
    }
}

} // namespace

int selfTest(std::wstring const& vectorsPath) {
    startNetwork();
    std::ifstream file(vectorsPath, std::ios::binary);
    if (!file) {
        say("The vectors aren't at that path: give docs/live-vectors.json.");
        return 2;
    }
    std::stringstream read;
    read << file.rdbuf();
    bridge::JsonObject v{nullptr};
    if (!bridge::JsonObject::TryParse(winrt::hstring(bridge::wide(read.str())), v)) {
        say("The vectors aren't JSON.");
        return 2;
    }
    try {
        vectors(v);
        loopback();
    } catch (std::exception const& e) {
        check(std::string("no error: ") + e.what(), false);
    } catch (winrt::hresult_error const& e) {
        check("no error: " + bridge::utf8(std::wstring(e.message())), false);
    }
    say(problems == 0 ? "\nEverything as it should be." : "\n" + std::to_string(problems) + " wrong.");
    return problems == 0 ? 0 : 1;
}

} // namespace live
