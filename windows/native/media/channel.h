// One live session's connection, either end (docs/PROTOCOL.md, "The session's connection"): TCP,
// the greetings in the clear, then frames sealed under a key per direction, `hello` first each way.
// As OpenGarden Media's on a Mac (mac/media/Sources/Channel.swift, Socket.swift).

#pragma once

#include "wire.h"

#include <winsock2.h>
#include <ws2tcpip.h>

#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>
#include <stdexcept>

namespace live {

/** Why a connection ended or never began. */
struct SocketError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** Winsock, started once for the program. */
void startNetwork();

/** A connected TCP socket: no delay, a small send buffer. Reads from one thread, writes from one. */
class Socket {
public:
    explicit Socket(SOCKET socket);
    ~Socket();
    Socket(Socket const&) = delete;
    Socket& operator=(Socket const&) = delete;

    void write(uint8_t const* bytes, size_t size);
    void read(uint8_t* into, size_t size);
    Bytes read(size_t size);
    /** 0: none. */
    void readTimeout(int ms);
    /** Safe from any thread, and twice. */
    void close();

    /** The first of [hosts] that answers on [port], tried in turn within [timeoutMs] for them all. */
    static std::unique_ptr<Socket> connect(std::vector<std::wstring> const& hosts, int port, int timeoutMs);

private:
    std::atomic<SOCKET> handle;
};

class Channel {
public:
    /** The name this end gives in its hello. */
    static std::wstring app;

    Channel(std::unique_ptr<Socket> socket, Bytes const& sendKey, Bytes const& receiveKey);

    /** Frames go out whole, in the order sent, from any thread. */
    void send(uint8_t track, uint8_t flags, int64_t pts, uint8_t const* payload, size_t size);
    void send(uint8_t track, uint8_t flags, int64_t pts, Bytes const& payload) { send(track, flags, pts, payload.data(), payload.size()); }

    /** A control or input message: one JSON object, its name in "t". */
    void sendJson(uint8_t track, std::wstring const& name, bridge::JsonObject const& fields = nullptr);

    /** The next frame, from one thread; throws when the connection ends or a frame doesn't open. */
    Frame receive();

    /** A control or input message's JSON; nothing for anything else. */
    static std::optional<bridge::JsonObject> json(Frame const& frame);

    /** What the other end said in its hello. */
    bridge::JsonObject peer{nullptr};

    void close();

    /** The watcher's end: connects to the first of [hosts] that answers. */
    static std::unique_ptr<Channel> connect(std::vector<std::wstring> const& hosts, int port, Id const& session, Bytes const& key, int timeoutMs = 5000);

    /** Both greetings are in: the keys, then each end's hello, which only the key opens. */
    static std::unique_ptr<Channel> begin(std::unique_ptr<Socket> socket, Role role, Bytes const& sessionKey, Greeting const& mine, Greeting const& theirs);

    /** A source's listening end for one session: one watcher, once, under the session's key. */
    class Listener {
    public:
        /**
         * Listens for [session]'s watcher: on [given], a socket the app is already listening on and
         * handed over (see adopt), or else on a port of its own.
         */
        Listener(Id const& session, Bytes const& key, SOCKET given = INVALID_SOCKET);
        ~Listener();

        /**
         * The listening socket the app made and handed to this process (WSADuplicateSocket's
         * WSAPROTOCOL_INFOW, base64url): Windows Firewall takes connections to it as the app's, which
         * the person allowed when they first ran OpenGarden, so a session's port asks nothing more.
         * INVALID_SOCKET when it can't be had.
         */
        static SOCKET adopt(std::wstring const& handed);
        int port() const { return listeningPort; }

        /**
         * Waits for the watcher, until [timeoutMs]. Connections are greeted side by side, a few at
         * a time, and the first to prove it holds the key is the watcher (security #21): one that
         * says nothing, greets for another session (or not as a watcher), or whose hello doesn't
         * open (it hasn't the key) is hung up on, and holds up nobody else.
         */
        std::unique_ptr<Channel> accept(int timeoutMs = 30000);

        void close();

    private:
        std::atomic<SOCKET> listening;
        int listeningPort = 0;
        Id session;
        Bytes key;
    };

private:
    std::unique_ptr<Socket> socket;
    Sealer sender;
    Sealer receiver;
    uint64_t sent = 0;
    uint64_t received = 0;
    std::mutex sending;
};

} // namespace live
