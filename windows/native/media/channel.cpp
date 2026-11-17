// A live session's connection: see channel.h.

#include "channel.h"

#include <chrono>
#include <memory>
#include <mutex>
#include <optional>
#include <thread>

#include <cstring>

namespace live {

std::wstring Channel::app = L"OpenGarden Media Windows";

void startNetwork() {
    static bool started = [] {
        WSADATA data;
        return WSAStartup(MAKEWORD(2, 2), &data) == 0;
    }();
    if (!started) throw SocketError("the network didn't start");
}

namespace {

void tune(SOCKET socket) {
    BOOL yes = TRUE;
    setsockopt(socket, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<char const*>(&yes), sizeof(yes));
    // A small send buffer: frames that can't go yet wait in the session's outbox, not the kernel.
    int buffer = 64 * 1024;
    setsockopt(socket, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<char const*>(&buffer), sizeof(buffer));
}

} // namespace

Socket::Socket(SOCKET socket) : handle(socket) { tune(socket); }

Socket::~Socket() { close(); }

void Socket::close() {
    SOCKET socket = handle.exchange(INVALID_SOCKET);
    if (socket == INVALID_SOCKET) return;
    shutdown(socket, SD_BOTH);
    closesocket(socket);
}

void Socket::write(uint8_t const* bytes, size_t size) {
    while (size > 0) {
        SOCKET socket = handle.load();
        if (socket == INVALID_SOCKET) throw SocketError("the connection is closed");
        int sent = ::send(socket, reinterpret_cast<char const*>(bytes), static_cast<int>(std::min<size_t>(size, 1 << 20)), 0);
        if (sent <= 0) throw SocketError("the connection was lost while sending");
        bytes += sent;
        size -= static_cast<size_t>(sent);
    }
}

void Socket::read(uint8_t* into, size_t size) {
    while (size > 0) {
        SOCKET socket = handle.load();
        if (socket == INVALID_SOCKET) throw SocketError("the connection is closed");
        int got = ::recv(socket, reinterpret_cast<char*>(into), static_cast<int>(std::min<size_t>(size, 1 << 20)), 0);
        if (got == 0) throw SocketError("the other end closed the connection");
        if (got < 0) throw SocketError(WSAGetLastError() == WSAETIMEDOUT ? "the other end didn't answer in time" : "the connection was lost");
        into += got;
        size -= static_cast<size_t>(got);
    }
}

Bytes Socket::read(size_t size) {
    Bytes out(size);
    read(out.data(), size);
    return out;
}

void Socket::readTimeout(int ms) {
    DWORD timeout = static_cast<DWORD>(ms);
    setsockopt(handle.load(), SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<char const*>(&timeout), sizeof(timeout));
}

std::unique_ptr<Socket> Socket::connect(std::vector<std::wstring> const& hosts, int port, int timeoutMs) {
    startNetwork();
    std::wstring service = std::to_wstring(port);
    // One deadline for them all, shared out: a host that doesn't answer leaves time for the rest.
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    for (size_t index = 0; index < hosts.size(); index++) {
        auto const& host = hosts[index];
        long long left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
        if (left <= 0) break;
        long long share = std::min<long long>(left, std::max<long long>(500, left / static_cast<long long>(hosts.size() - index)));
        ADDRINFOW hints{};
        hints.ai_family = AF_UNSPEC;
        hints.ai_socktype = SOCK_STREAM;
        hints.ai_protocol = IPPROTO_TCP;
        ADDRINFOW* found = nullptr;
        if (GetAddrInfoW(host.c_str(), service.c_str(), &hints, &found) != 0 || !found) continue;
        for (ADDRINFOW* at = found; at; at = at->ai_next) {
            SOCKET socket = ::socket(at->ai_family, at->ai_socktype, at->ai_protocol);
            if (socket == INVALID_SOCKET) continue;
            // Connecting without blocking, to give up on a host that doesn't answer.
            u_long nonBlocking = 1;
            ioctlsocket(socket, FIONBIO, &nonBlocking);
            int result = ::connect(socket, at->ai_addr, static_cast<int>(at->ai_addrlen));
            bool connected = result == 0;
            if (!connected && WSAGetLastError() == WSAEWOULDBLOCK) {
                fd_set writable, failed;
                FD_ZERO(&writable);
                FD_ZERO(&failed);
                FD_SET(socket, &writable);
                FD_SET(socket, &failed);
                timeval wait{static_cast<long>(share / 1000), static_cast<long>((share % 1000) * 1000)};
                if (select(0, nullptr, &writable, &failed, &wait) > 0 && FD_ISSET(socket, &writable)) {
                    int error = 0;
                    int length = sizeof(error);
                    getsockopt(socket, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&error), &length);
                    connected = error == 0;
                }
            }
            if (connected) {
                u_long blocking = 0;
                ioctlsocket(socket, FIONBIO, &blocking);
                FreeAddrInfoW(found);
                return std::make_unique<Socket>(socket);
            }
            closesocket(socket);
        }
        FreeAddrInfoW(found);
    }
    throw SocketError("none of the source's addresses answered");
}

Channel::Channel(std::unique_ptr<Socket> socket, Bytes const& sendKey, Bytes const& receiveKey)
    : socket(std::move(socket)), sender(sendKey), receiver(receiveKey) {}

void Channel::send(uint8_t track, uint8_t flags, int64_t pts, uint8_t const* payload, size_t size) {
    if (size > MAX_PAYLOAD) throw SocketError("a frame too large");
    std::lock_guard<std::mutex> lock(sending);
    Bytes sealed = sender.seal(sent, plain(track, flags, pts, payload, size));
    sent++;
    Bytes out;
    out.reserve(4 + sealed.size());
    uint32_t length = static_cast<uint32_t>(sealed.size());
    for (int i = 3; i >= 0; i--) out.push_back(static_cast<uint8_t>(length >> (8 * i)));
    out.insert(out.end(), sealed.begin(), sealed.end());
    socket->write(out.data(), out.size());
}

void Channel::sendJson(uint8_t track, std::wstring const& name, bridge::JsonObject const& fields) {
    bridge::JsonObject message;
    if (fields) {
        for (auto const& pair : fields) message.SetNamedValue(pair.Key(), pair.Value());
    }
    message.SetNamedValue(L"t", bridge::JsonValue::CreateStringValue(name));
    std::string text = bridge::utf8(std::wstring(message.Stringify()));
    send(track, 0, 0, reinterpret_cast<uint8_t const*>(text.data()), text.size());
}

Frame Channel::receive() {
    uint8_t head[4];
    socket->read(head, 4);
    size_t length = (static_cast<size_t>(head[0]) << 24) | (static_cast<size_t>(head[1]) << 16) | (static_cast<size_t>(head[2]) << 8) | head[3];
    if (length < HEADER_SIZE + TAG_SIZE || length > MAX_PAYLOAD + HEADER_SIZE + TAG_SIZE) throw SocketError("a frame of a size no frame has");
    Bytes sealed = socket->read(length);
    auto opened = receiver.open(received, sealed.data(), sealed.size());
    if (!opened) throw SocketError("a frame didn't open with the session's key");
    received++;
    auto made = frame(*opened);
    if (!made) throw SocketError("a frame too short");
    return std::move(*made);
}

std::optional<bridge::JsonObject> Channel::json(Frame const& frame) {
    std::string text(frame.payload.begin(), frame.payload.end());
    bridge::JsonObject out{nullptr};
    if (!bridge::JsonObject::TryParse(winrt::hstring(bridge::wide(text)), out) || !out) return std::nullopt;
    return out;
}

void Channel::close() { socket->close(); }

std::unique_ptr<Channel> Channel::begin(std::unique_ptr<Socket> socket, Role role, Bytes const& sessionKey, Greeting const& mine, Greeting const& theirs) {
    Id const& watcherNonce = role == Role::WATCHER ? mine.nonce : theirs.nonce;
    Id const& sourceNonce = role == Role::WATCHER ? theirs.nonce : mine.nonce;
    Keys made = keys(sessionKey, watcherNonce, sourceNonce);
    auto channel = role == Role::WATCHER ? std::make_unique<Channel>(std::move(socket), made.w2s, made.s2w)
                                         : std::make_unique<Channel>(std::move(socket), made.s2w, made.w2s);
    bridge::JsonObject hello;
    bridge::putText(hello, L"role", role == Role::WATCHER ? L"watcher" : L"source");
    bridge::putText(hello, L"app", app);
    // Said straight after the greetings, without waiting for the other's.
    channel->sendJson(track::CONTROL, L"hello", hello);
    Frame first;
    try {
        first = channel->receive();
    } catch (...) {
        throw SocketError("the other end hasn't the session's key");
    }
    auto heard = json(first);
    if (first.track != track::CONTROL || !heard || bridge::text(*heard, L"t") != L"hello") throw SocketError("the other end didn't say hello");
    channel->peer = *heard;
    channel->socket->readTimeout(0);
    return channel;
}

std::unique_ptr<Channel> Channel::connect(std::vector<std::wstring> const& hosts, int port, Id const& session, Bytes const& key, int timeoutMs) {
    auto socket = Socket::connect(hosts, port, timeoutMs);
    socket->readTimeout(timeoutMs);
    Greeting mine{Role::WATCHER, session, {}};
    Bytes nonce = random(16);
    std::memcpy(mine.nonce.data(), nonce.data(), 16);
    Bytes said = greeting(mine);
    socket->write(said.data(), said.size());
    Bytes heard = socket->read(GREETING_SIZE);
    auto theirs = readGreeting(heard.data(), heard.size());
    if (!theirs || theirs->role != Role::SOURCE || theirs->session != session) throw SocketError("the other end isn't this session's source");
    return begin(std::move(socket), Role::WATCHER, key, mine, *theirs);
}

SOCKET Channel::Listener::adopt(std::wstring const& handed) {
    if (handed.empty()) return INVALID_SOCKET;
    startNetwork();
    auto bytes = base64url(handed);
    if (!bytes || bytes->size() != sizeof(WSAPROTOCOL_INFOW)) return INVALID_SOCKET;
    WSAPROTOCOL_INFOW info{};
    std::memcpy(&info, bytes->data(), sizeof(info));
    SOCKET socket = WSASocketW(FROM_PROTOCOL_INFO, FROM_PROTOCOL_INFO, FROM_PROTOCOL_INFO, &info, 0, WSA_FLAG_OVERLAPPED);
    if (socket == INVALID_SOCKET) return INVALID_SOCKET;
    // It has to be listening already, or it is no use.
    BOOL listens = FALSE;
    int length = sizeof(listens);
    if (getsockopt(socket, SOL_SOCKET, SO_ACCEPTCONN, reinterpret_cast<char*>(&listens), &length) != 0 || !listens) {
        closesocket(socket);
        return INVALID_SOCKET;
    }
    return socket;
}

Channel::Listener::Listener(Id const& session, Bytes const& key, SOCKET given) : listening(INVALID_SOCKET), session(session), key(key) {
    startNetwork();
    if (given != INVALID_SOCKET) {
        sockaddr_storage bound{};
        int length = sizeof(bound);
        getsockname(given, reinterpret_cast<sockaddr*>(&bound), &length);
        listeningPort = bound.ss_family == AF_INET6 ? ntohs(reinterpret_cast<sockaddr_in6*>(&bound)->sin6_port) : ntohs(reinterpret_cast<sockaddr_in*>(&bound)->sin_port);
        listening = given;
        return;
    }
    // Both IPv6 and IPv4 on one socket where it can, on a port Windows chooses.
    SOCKET socket = ::socket(AF_INET6, SOCK_STREAM, IPPROTO_TCP);
    if (socket != INVALID_SOCKET) {
        DWORD both = 0;
        setsockopt(socket, IPPROTO_IPV6, IPV6_V6ONLY, reinterpret_cast<char const*>(&both), sizeof(both));
        sockaddr_in6 any{};
        any.sin6_family = AF_INET6;
        any.sin6_addr = in6addr_any;
        if (bind(socket, reinterpret_cast<sockaddr*>(&any), sizeof(any)) != 0) {
            closesocket(socket);
            socket = INVALID_SOCKET;
        }
    }
    if (socket == INVALID_SOCKET) {
        socket = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        sockaddr_in any{};
        any.sin_family = AF_INET;
        any.sin_addr.s_addr = htonl(INADDR_ANY);
        if (socket == INVALID_SOCKET || bind(socket, reinterpret_cast<sockaddr*>(&any), sizeof(any)) != 0) {
            if (socket != INVALID_SOCKET) closesocket(socket);
            throw SocketError("couldn't listen for the session");
        }
    }
    if (::listen(socket, 4) != 0) {
        closesocket(socket);
        throw SocketError("couldn't listen for the session");
    }
    sockaddr_storage bound{};
    int length = sizeof(bound);
    getsockname(socket, reinterpret_cast<sockaddr*>(&bound), &length);
    listeningPort = bound.ss_family == AF_INET6 ? ntohs(reinterpret_cast<sockaddr_in6*>(&bound)->sin6_port) : ntohs(reinterpret_cast<sockaddr_in*>(&bound)->sin_port);
    listening = socket;
}

Channel::Listener::~Listener() { close(); }

void Channel::Listener::close() {
    SOCKET socket = listening.exchange(INVALID_SOCKET);
    if (socket != INVALID_SOCKET) closesocket(socket);
}

std::unique_ptr<Channel> Channel::Listener::accept(int timeoutMs) {
    // Who got in, and how many are being greeted now: shared with the threads that greet.
    struct Door {
        std::mutex lock;
        std::unique_ptr<Channel> watcher;
        int greeting = 0;
        bool over = false;
    };
    auto door = std::make_shared<Door>();
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    Id const wanted = session;
    Bytes const sessionKey = key;
    while (true) {
        {
            std::lock_guard<std::mutex> held(door->lock);
            if (door->watcher) break;
        }
        SOCKET socket = listening.load();
        if (socket == INVALID_SOCKET) break;
        auto left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
        if (left <= 0) break;
        fd_set readable;
        FD_ZERO(&readable);
        FD_SET(socket, &readable);
        long wait = static_cast<long>(std::min<long long>(left, 200));
        timeval tv{wait / 1000, (wait % 1000) * 1000};
        if (select(0, &readable, nullptr, nullptr, &tv) <= 0) continue;
        SOCKET came = ::accept(socket, nullptr, nullptr);
        if (came == INVALID_SOCKET) continue;
        {
            std::lock_guard<std::mutex> held(door->lock);
            if (door->greeting >= 8) {
                closesocket(came);
                continue;
            }
            door->greeting++;
        }
        // Greeted side by side, so one that says nothing holds up nobody else (security #21):
        // the first to prove it holds the key is the watcher.
        std::thread([door, came, wanted, sessionKey] {
            std::unique_ptr<Channel> channel;
            try {
                auto connection = std::make_unique<Socket>(came);
                connection->readTimeout(5000);
                Bytes heard = connection->read(GREETING_SIZE);
                std::optional<Greeting> theirs = readGreeting(heard.data(), heard.size());
                if (theirs && theirs->role == Role::WATCHER && theirs->session == wanted) {
                    Greeting mine{Role::SOURCE, wanted, {}};
                    Bytes nonce = random(16);
                    std::memcpy(mine.nonce.data(), nonce.data(), 16);
                    Bytes said = greeting(mine);
                    connection->write(said.data(), said.size());
                    channel = Channel::begin(std::move(connection), Role::SOURCE, sessionKey, mine, *theirs);
                }
                // Someone else (another session's watcher, not OpenGarden, nobody with the key):
                // hung up on as the connection goes.
            } catch (...) {
            }
            std::lock_guard<std::mutex> held(door->lock);
            door->greeting--;
            if (channel && !door->watcher && !door->over) door->watcher = std::move(channel);
            // Any other channel closes here, as it goes.
        }).detach();
    }
    std::lock_guard<std::mutex> held(door->lock);
    door->over = true;
    close();
    if (door->watcher) return std::move(door->watcher);
    throw SocketError("no watcher came");
}


} // namespace live
