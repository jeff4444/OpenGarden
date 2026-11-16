/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

import Darwin
import Foundation

struct SocketError: Error, CustomStringConvertible {
    let description: String
    init(_ what: String) { description = what }
    static func errno(_ what: String) -> SocketError { SocketError("\(what): \(String(cString: strerror(Darwin.errno)))") }
}

/// A TCP connection, blocking, set up for live pictures: no delay for small packets, and a small
/// send buffer, so a frame that can't go yet waits in the sender (where it can be dropped) and not
/// in the kernel.
final class Socket {
    let fd: Int32
    private let lock = NSLock()
    private var shut = false

    init(fd: Int32) {
        self.fd = fd
        var yes: Int32 = 1
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
        var buffer: Int32 = 64 * 1024
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buffer, socklen_t(MemoryLayout<Int32>.size))
        // Wake a writer only when little is left unsent, so the sender sees a backlog early.
        var lowWater: Int32 = 32 * 1024
        setsockopt(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, &lowWater, socklen_t(MemoryLayout<Int32>.size))
    }

    deinit { Darwin.close(fd) }

    /// Two ends of one connection inside this process, for the self-test.
    static func pair() -> (Socket, Socket)? {
        var fds: [Int32] = [0, 0]
        guard socketpair(AF_UNIX, SOCK_STREAM, 0, &fds) == 0 else { return nil }
        return (Socket(fd: fds[0]), Socket(fd: fds[1]))
    }

    /// Connects to the first of `hosts` that answers, each given a share of `timeoutMs`.
    static func connect(hosts: [String], port: Int, timeoutMs: Int) throws -> Socket {
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000)
        var last = SocketError("no address to connect to")
        for (index, host) in hosts.enumerated() {
            let left = deadline.timeIntervalSinceNow
            if left <= 0 { break }
            let share = max(0.5, left / Double(hosts.count - index))
            do {
                return try connect(host: host, port: port, seconds: min(left, share))
            } catch let error as SocketError {
                last = error
            }
        }
        throw last
    }

    private static func connect(host: String, port: Int, seconds: Double) throws -> Socket {
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        hints.ai_flags = AI_NUMERICSERV
        var list: UnsafeMutablePointer<addrinfo>?
        // A link-local IPv6 address may come with its interface ("fe80::1%en0"), which getaddrinfo reads.
        guard getaddrinfo(host, String(port), &hints, &list) == 0, let first = list else { throw SocketError("can't read the address") }
        defer { freeaddrinfo(list) }
        var error = SocketError("couldn't connect")
        var info: UnsafeMutablePointer<addrinfo>? = first
        while let at = info {
            info = at.pointee.ai_next
            let fd = socket(at.pointee.ai_family, at.pointee.ai_socktype, at.pointee.ai_protocol)
            if fd < 0 { continue }
            let flags = fcntl(fd, F_GETFL)
            _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)
            var result = Darwin.connect(fd, at.pointee.ai_addr, at.pointee.ai_addrlen)
            if result != 0 && Darwin.errno == EINPROGRESS {
                var poller = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
                if poll(&poller, 1, Int32(seconds * 1000)) == 1 {
                    var problem: Int32 = 0
                    var size = socklen_t(MemoryLayout<Int32>.size)
                    getsockopt(fd, SOL_SOCKET, SO_ERROR, &problem, &size)
                    result = problem == 0 ? 0 : -1
                    if problem != 0 { error = SocketError("couldn't connect: \(String(cString: strerror(problem)))") }
                } else {
                    error = SocketError("no answer")
                }
            } else if result != 0 {
                error = SocketError.errno("couldn't connect")
            }
            if result == 0 {
                _ = fcntl(fd, F_SETFL, flags & ~O_NONBLOCK)
                return Socket(fd: fd)
            }
            Darwin.close(fd)
        }
        throw error
    }

    /// Waits at most `seconds` for any one read, or for ever with 0.
    func readTimeout(_ seconds: Double) {
        var time = timeval(tv_sec: Int(seconds), tv_usec: Int32((seconds - Double(Int(seconds))) * 1_000_000))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &time, socklen_t(MemoryLayout<timeval>.size))
    }

    func read(_ count: Int) throws -> Data {
        var data = Data(count: count)
        var done = 0
        try data.withUnsafeMutableBytes { (raw: UnsafeMutableRawBufferPointer) in
            guard let base = raw.baseAddress else { return }
            while done < count {
                let got = recv(fd, base + done, count - done, 0)
                if got > 0 {
                    done += got
                } else if got == 0 {
                    throw SocketError("the other end closed")
                } else if Darwin.errno != EINTR {
                    throw SocketError.errno("read")
                }
            }
        }
        return data
    }

    func write(_ data: Data) throws {
        try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            guard let base = raw.baseAddress else { return }
            var done = 0
            while done < raw.count {
                let put = send(fd, base + done, raw.count - done, 0)
                if put > 0 {
                    done += put
                } else if put < 0 && Darwin.errno != EINTR {
                    throw SocketError.errno("write")
                }
            }
        }
    }

    /// Bytes written but not yet sent, as far as the kernel says.
    var unsent: Int {
        var count: Int32 = 0
        var size = socklen_t(MemoryLayout<Int32>.size)
        return getsockopt(fd, SOL_SOCKET, SO_NWRITE, &count, &size) == 0 ? Int(count) : 0
    }

    /// Ends the connection both ways; a read waiting on it returns. Safe to call twice.
    func close() {
        lock.lock()
        defer { lock.unlock() }
        if shut { return }
        shut = true
        shutdown(fd, SHUT_RDWR)
    }
}

/// A port waiting for connections, on every address of this Mac (IPv6 and IPv4 at once).
final class ListeningSocket {
    let fd: Int32
    let port: Int
    private var shut = false

    init() throws {
        let fd = socket(AF_INET6, SOCK_STREAM, 0)
        if fd < 0 { throw SocketError.errno("socket") }
        var no: Int32 = 0
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &no, socklen_t(MemoryLayout<Int32>.size))
        var address = sockaddr_in6()
        address.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
        address.sin6_family = sa_family_t(AF_INET6)
        address.sin6_addr = in6addr_any
        address.sin6_port = 0
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in6>.size)) }
        }
        guard bound == 0, Darwin.listen(fd, 4) == 0 else {
            let error = SocketError.errno("listen")
            Darwin.close(fd)
            throw error
        }
        var size = socklen_t(MemoryLayout<sockaddr_in6>.size)
        var got = sockaddr_in6()
        _ = withUnsafeMutablePointer(to: &got) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &size) }
        }
        self.fd = fd
        self.port = Int(UInt16(bigEndian: got.sin6_port))
    }

    deinit { Darwin.close(fd) }

    /// The next connection, or nil once `deadline` has passed or the port was closed.
    func accept(until deadline: Date) -> Socket? {
        while !shut {
            let left = deadline.timeIntervalSinceNow
            if left <= 0 { return nil }
            var poller = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
            let ready = poll(&poller, 1, Int32(min(left, 0.5) * 1000))
            if ready <= 0 { continue }
            let client = Darwin.accept(fd, nil, nil)
            if client >= 0 { return Socket(fd: client) }
        }
        return nil
    }

    func close() {
        shut = true
        shutdown(fd, SHUT_RDWR)
    }
}
