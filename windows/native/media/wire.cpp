// The session's connection's bytes: see wire.h. HMAC, HKDF and AES-256-GCM are Windows' own
// (BCrypt), so nothing here needs a library of its own.

#include "wire.h"

#include <bcrypt.h>

#include <cstring>
#include <stdexcept>

namespace live {

namespace {

constexpr NTSTATUS OK = 0;

BCRYPT_ALG_HANDLE hmacAlgorithm() {
    static BCRYPT_ALG_HANDLE handle = [] {
        BCRYPT_ALG_HANDLE made = nullptr;
        if (BCryptOpenAlgorithmProvider(&made, BCRYPT_SHA256_ALGORITHM, nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG) != OK) throw std::runtime_error("no HMAC-SHA256");
        return made;
    }();
    return handle;
}

BCRYPT_ALG_HANDLE gcmAlgorithm() {
    static BCRYPT_ALG_HANDLE handle = [] {
        BCRYPT_ALG_HANDLE made = nullptr;
        if (BCryptOpenAlgorithmProvider(&made, BCRYPT_AES_ALGORITHM, nullptr, 0) != OK) throw std::runtime_error("no AES");
        if (BCryptSetProperty(made, BCRYPT_CHAINING_MODE, reinterpret_cast<PUCHAR>(const_cast<wchar_t*>(BCRYPT_CHAIN_MODE_GCM)),
                              static_cast<ULONG>(sizeof(BCRYPT_CHAIN_MODE_GCM)), 0) != OK) {
            throw std::runtime_error("no AES-GCM");
        }
        return made;
    }();
    return handle;
}

void putBigEndian(Bytes& out, uint64_t value, int size) {
    for (int i = size - 1; i >= 0; i--) out.push_back(static_cast<uint8_t>(value >> (8 * i)));
}

const char MAGIC[4] = {'O', 'G', 'L', 'V'};

} // namespace

Bytes greeting(Greeting const& greeting) {
    Bytes out(MAGIC, MAGIC + 4);
    out.push_back(VERSION);
    out.push_back(static_cast<uint8_t>(greeting.role));
    out.push_back(0);
    out.push_back(0);
    out.insert(out.end(), greeting.session.begin(), greeting.session.end());
    out.insert(out.end(), greeting.nonce.begin(), greeting.nonce.end());
    return out;
}

std::optional<Greeting> readGreeting(uint8_t const* bytes, size_t size) {
    if (size != GREETING_SIZE || std::memcmp(bytes, MAGIC, 4) != 0 || bytes[4] != VERSION) return std::nullopt;
    if (bytes[5] != static_cast<uint8_t>(Role::WATCHER) && bytes[5] != static_cast<uint8_t>(Role::SOURCE)) return std::nullopt;
    Greeting out{static_cast<Role>(bytes[5]), {}, {}};
    std::memcpy(out.session.data(), bytes + 8, 16);
    std::memcpy(out.nonce.data(), bytes + 24, 16);
    return out;
}

Bytes hmacSha256(Bytes const& key, uint8_t const* data, size_t size) {
    BCRYPT_HASH_HANDLE hash = nullptr;
    if (BCryptCreateHash(hmacAlgorithm(), &hash, nullptr, 0, const_cast<PUCHAR>(key.data()), static_cast<ULONG>(key.size()), 0) != OK) {
        throw std::runtime_error("HMAC didn't start");
    }
    Bytes out(32);
    NTSTATUS hashed = BCryptHashData(hash, const_cast<PUCHAR>(data), static_cast<ULONG>(size), 0);
    NTSTATUS finished = hashed == OK ? BCryptFinishHash(hash, out.data(), 32, 0) : hashed;
    BCryptDestroyHash(hash);
    if (finished != OK) throw std::runtime_error("HMAC failed");
    return out;
}

Bytes hkdf(Bytes const& ikm, Bytes const& salt, std::string const& info, size_t size) {
    if (size > 32) throw std::invalid_argument("HKDF here makes at most one block");
    // Extract: the salt is the HMAC's key (RFC 5869; an empty salt is 32 zeros).
    Bytes prk = hmacSha256(salt.empty() ? Bytes(32, 0) : salt, ikm.data(), ikm.size());
    // Expand, one block: T(1) = HMAC(PRK, info | 0x01).
    Bytes block(info.begin(), info.end());
    block.push_back(1);
    Bytes okm = hmacSha256(prk, block.data(), block.size());
    okm.resize(size);
    return okm;
}

Keys keys(Bytes const& sessionKey, Id const& watcherNonce, Id const& sourceNonce) {
    Bytes salt(watcherNonce.begin(), watcherNonce.end());
    salt.insert(salt.end(), sourceNonce.begin(), sourceNonce.end());
    return {hkdf(sessionKey, salt, "opengarden live w2s", 32), hkdf(sessionKey, salt, "opengarden live s2w", 32)};
}

std::array<uint8_t, 12> nonce(uint64_t counter) {
    std::array<uint8_t, 12> out{};
    for (int i = 0; i < 8; i++) out[4 + i] = static_cast<uint8_t>(counter >> (8 * (7 - i)));
    return out;
}

Bytes plain(uint8_t track, uint8_t flags, int64_t pts, uint8_t const* payload, size_t size) {
    Bytes out;
    out.reserve(HEADER_SIZE + size);
    out.push_back(track);
    out.push_back(flags);
    putBigEndian(out, static_cast<uint64_t>(pts), 8);
    if (size) out.insert(out.end(), payload, payload + size);
    return out;
}

std::optional<Frame> frame(Bytes const& plain) {
    if (plain.size() < HEADER_SIZE) return std::nullopt;
    Frame out;
    out.track = plain[0];
    out.flags = plain[1];
    uint64_t pts = 0;
    for (int i = 0; i < 8; i++) pts = (pts << 8) | plain[2 + i];
    out.pts = static_cast<int64_t>(pts);
    out.payload.assign(plain.begin() + HEADER_SIZE, plain.end());
    return out;
}

Sealer::Sealer(Bytes const& key) {
    if (key.size() != 32) throw std::invalid_argument("a session key is 32 bytes");
    BCRYPT_KEY_HANDLE made = nullptr;
    if (BCryptGenerateSymmetricKey(gcmAlgorithm(), &made, nullptr, 0, const_cast<PUCHAR>(key.data()), 32, 0) != OK) {
        throw std::runtime_error("the AES key wasn't made");
    }
    this->key = made;
}

Sealer::~Sealer() {
    if (key) BCryptDestroyKey(static_cast<BCRYPT_KEY_HANDLE>(key));
}

Bytes Sealer::seal(uint64_t counter, Bytes const& plain) {
    auto iv = nonce(counter);
    Bytes out(plain.size() + TAG_SIZE);
    BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO info;
    BCRYPT_INIT_AUTH_MODE_INFO(info);
    info.pbNonce = iv.data();
    info.cbNonce = static_cast<ULONG>(iv.size());
    info.pbTag = out.data() + plain.size();
    info.cbTag = TAG_SIZE;
    ULONG written = 0;
    NTSTATUS status = BCryptEncrypt(static_cast<BCRYPT_KEY_HANDLE>(key), const_cast<PUCHAR>(plain.data()), static_cast<ULONG>(plain.size()), &info,
                                    nullptr, 0, out.data(), static_cast<ULONG>(plain.size()), &written, 0);
    if (status != OK || written != plain.size()) throw std::runtime_error("a frame wasn't sealed");
    return out;
}

std::optional<Bytes> Sealer::open(uint64_t counter, uint8_t const* sealed, size_t size) {
    if (size < TAG_SIZE) return std::nullopt;
    size_t length = size - TAG_SIZE;
    auto iv = nonce(counter);
    Bytes tag(sealed + length, sealed + size);
    Bytes out(length);
    BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO info;
    BCRYPT_INIT_AUTH_MODE_INFO(info);
    info.pbNonce = iv.data();
    info.cbNonce = static_cast<ULONG>(iv.size());
    info.pbTag = tag.data();
    info.cbTag = TAG_SIZE;
    ULONG written = 0;
    // A zero-length payload is never sent (a frame always has its header), so length > 0.
    NTSTATUS status = BCryptDecrypt(static_cast<BCRYPT_KEY_HANDLE>(key), const_cast<PUCHAR>(sealed), static_cast<ULONG>(length), &info,
                                    nullptr, 0, out.data(), static_cast<ULONG>(length), &written, 0);
    if (status != OK || written != length) return std::nullopt;
    return out;
}

Bytes random(size_t size) {
    Bytes out(size);
    if (size && BCryptGenRandom(nullptr, out.data(), static_cast<ULONG>(size), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != OK) throw std::runtime_error("no random bytes");
    return out;
}

std::optional<Bytes> base64url(std::wstring const& text) {
    auto value = [](wchar_t c) -> int {
        if (c >= L'A' && c <= L'Z') return c - L'A';
        if (c >= L'a' && c <= L'z') return c - L'a' + 26;
        if (c >= L'0' && c <= L'9') return c - L'0' + 52;
        if (c == L'-' || c == L'+') return 62;
        if (c == L'_' || c == L'/') return 63;
        return -1;
    };
    Bytes out;
    uint32_t buffer = 0;
    int bits = 0;
    for (wchar_t c : text) {
        if (c == L'=') break;
        int v = value(c);
        if (v < 0) return std::nullopt;
        buffer = (buffer << 6) | static_cast<uint32_t>(v);
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out.push_back(static_cast<uint8_t>(buffer >> bits));
        }
    }
    return out;
}

std::wstring base64url(Bytes const& bytes) {
    static const wchar_t* alphabet = L"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    std::wstring out;
    uint32_t buffer = 0;
    int bits = 0;
    for (uint8_t b : bytes) {
        buffer = (buffer << 8) | b;
        bits += 8;
        while (bits >= 6) {
            bits -= 6;
            out.push_back(alphabet[(buffer >> bits) & 63]);
        }
    }
    if (bits > 0) out.push_back(alphabet[(buffer << (6 - bits)) & 63]);
    return out;
}

std::optional<Id> sessionBytes(std::wstring const& text) {
    if (auto decoded = base64url(text); decoded && decoded->size() == 16) {
        Id out;
        std::memcpy(out.data(), decoded->data(), 16);
        return out;
    }
    if (text.size() == 32) {
        Bytes hex = fromHex(bridge::utf8(text));
        if (hex.size() == 16) {
            Id out;
            std::memcpy(out.data(), hex.data(), 16);
            return out;
        }
    }
    return std::nullopt;
}

Bytes fromHex(std::string const& hex) {
    auto digit = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    Bytes out;
    if (hex.size() % 2) return out;
    for (size_t i = 0; i < hex.size(); i += 2) {
        int high = digit(hex[i]), low = digit(hex[i + 1]);
        if (high < 0 || low < 0) return {};
        out.push_back(static_cast<uint8_t>(high * 16 + low));
    }
    return out;
}

std::string toHex(uint8_t const* bytes, size_t size) {
    static const char* digits = "0123456789abcdef";
    std::string out;
    out.reserve(size * 2);
    for (size_t i = 0; i < size; i++) {
        out.push_back(digits[bytes[i] >> 4]);
        out.push_back(digits[bytes[i] & 15]);
    }
    return out;
}

} // namespace live
