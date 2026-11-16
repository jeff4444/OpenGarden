// The bytes of a live session's own connection, as docs/PROTOCOL.md has them under "The
// session's connection": the greeting, the keys, and the sealed frames. Kept apart from the socket
// so the self-test can check each against the spec and core's test vectors (docs/live-vectors.json).
// The same as OpenGarden Media's on a Mac (mac/media/Sources/Channel.swift), in Windows' own crypto.

#pragma once

#include "../src/bridge.h"

#include <array>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

namespace live {

using Bytes = std::vector<uint8_t>;
using Id = std::array<uint8_t, 16>;

constexpr uint8_t VERSION = 1;
constexpr size_t GREETING_SIZE = 40;
constexpr size_t TAG_SIZE = 16;
/** track (1) | flags (1) | pts (8) */
constexpr size_t HEADER_SIZE = 10;
constexpr size_t MAX_PAYLOAD = 8 * 1024 * 1024;

enum class Role : uint8_t { WATCHER = 1, SOURCE = 2 };

namespace track {
constexpr uint8_t CONTROL = 0;
constexpr uint8_t VIDEO = 1;
constexpr uint8_t AUDIO = 2;
constexpr uint8_t INPUT = 3;
} // namespace track

namespace flags {
/** A video frame that starts a picture afresh. */
constexpr uint8_t KEY = 1;
/** Codec setup: SPS/PPS(/VPS), or the Opus or AAC header. */
constexpr uint8_t CONFIG = 2;
} // namespace flags

struct Greeting {
    Role role;
    Id session;
    Id nonce;
};

struct Frame {
    uint8_t track = 0;
    uint8_t flags = 0;
    int64_t pts = 0;
    Bytes payload;
};

/** "OGLV" | version | role | 2 zero bytes | session id (16) | nonce (16) */
Bytes greeting(Greeting const& greeting);

/** Nothing for anything that isn't a version 1 greeting. */
std::optional<Greeting> readGreeting(uint8_t const* bytes, size_t size);

Bytes hmacSha256(Bytes const& key, uint8_t const* data, size_t size);

/** HKDF-SHA256 (RFC 5869), at most 32 bytes. */
Bytes hkdf(Bytes const& ikm, Bytes const& salt, std::string const& info, size_t size);

struct Keys {
    Bytes w2s;
    Bytes s2w;
};

/** One key per direction: watcher to source, and source to watcher. */
Keys keys(Bytes const& sessionKey, Id const& watcherNonce, Id const& sourceNonce);

/** 4 zero bytes and the counter, big endian. */
std::array<uint8_t, 12> nonce(uint64_t counter);

/** track | flags | pts (big endian) | payload */
Bytes plain(uint8_t track, uint8_t flags, int64_t pts, uint8_t const* payload, size_t size);

/** Nothing when it is too short to have a header. */
std::optional<Frame> frame(Bytes const& plain);

/** AES-256-GCM under one key, as the frames use it. Not for two threads at once. */
class Sealer {
public:
    explicit Sealer(Bytes const& key);
    ~Sealer();
    Sealer(Sealer const&) = delete;
    Sealer& operator=(Sealer const&) = delete;

    /** The sealed bytes and the tag. */
    Bytes seal(uint64_t counter, Bytes const& plain);

    /** Nothing if [sealed] wasn't made with this key and counter. */
    std::optional<Bytes> open(uint64_t counter, uint8_t const* sealed, size_t size);

private:
    void* key = nullptr;
};

Bytes random(size_t size);

std::optional<Bytes> base64url(std::wstring const& text);
std::wstring base64url(Bytes const& bytes);

/** A session id as the garden writes it (base64url of 16 bytes), or as hex. */
std::optional<Id> sessionBytes(std::wstring const& text);

Bytes fromHex(std::string const& hex);
std::string toHex(uint8_t const* bytes, size_t size);

} // namespace live
