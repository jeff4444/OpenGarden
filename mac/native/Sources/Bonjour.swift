// Finding the garden's other members on the local network, and being found, with Bonjour.
//
//   bonjour.announce {name, type, port, txt: {key: value}}   say this Mac is here
//   bonjour.browse {type}                                    look for others
//   -> bonjour.found {name, hosts: [address], port, txt: {key: value}}
//   bonjour.stop {}                                          stop both

import Foundation

enum Bonjour {
    private static var announced: NetService?
    private static var browser: NetServiceBrowser?
    private static let listener = Listener()
    /// Services being looked up: they must be kept alive until they answer.
    fileprivate static var resolving: [NetService] = []

    static func register() {
        Bridge.on("bonjour.announce") { ask, answer in
            guard let name = ask["name"] as? String, let type = ask["type"] as? String, let port = ask["port"] as? Int else {
                answer(["ok": false])
                return
            }
            announced?.stop()
            let service = NetService(domain: "local.", type: type, name: name, port: Int32(port))
            let txt = (ask["txt"] as? [String: String]) ?? [:]
            service.setTXTRecord(NetService.data(fromTXTRecord: txt.mapValues { Data($0.utf8) }))
            service.publish()
            announced = service
            answer([:])
        }
        Bridge.on("bonjour.browse") { ask, answer in
            guard let type = ask["type"] as? String else {
                answer(["ok": false])
                return
            }
            browser?.stop()
            let fresh = NetServiceBrowser()
            fresh.delegate = listener
            fresh.searchForServices(ofType: type, inDomain: "local.")
            browser = fresh
            answer([:])
        }
        Bridge.on("bonjour.stop") { _, answer in
            announced?.stop()
            announced = nil
            browser?.stop()
            browser = nil
            resolving.removeAll()
            answer([:])
        }
    }

    private final class Listener: NSObject, NetServiceBrowserDelegate, NetServiceDelegate {
        func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
            service.delegate = self
            Bonjour.resolving.append(service)
            service.resolve(withTimeout: 8)
        }

        func netServiceDidResolveAddress(_ sender: NetService) {
            // IPv4 addresses only: a link-local IPv6 address is no use without its network.
            var hosts: [String] = []
            for data in sender.addresses ?? [] {
                data.withUnsafeBytes { raw in
                    guard let base = raw.baseAddress, raw.count >= MemoryLayout<sockaddr_in>.size else { return }
                    let address = base.assumingMemoryBound(to: sockaddr_in.self).pointee
                    guard address.sin_family == sa_family_t(AF_INET) else { return }
                    var ip = address.sin_addr
                    var text = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                    if inet_ntop(AF_INET, &ip, &text, socklen_t(INET_ADDRSTRLEN)) != nil { hosts.append(String(cString: text)) }
                }
            }
            var txt: [String: String] = [:]
            if let record = sender.txtRecordData() {
                for (key, value) in NetService.dictionary(fromTXTRecord: record) { txt[key] = String(data: value, encoding: .utf8) ?? "" }
            }
            Bonjour.resolving.removeAll { $0 === sender }
            if !hosts.isEmpty { Bridge.say("bonjour.found", ["name": sender.name, "hosts": hosts, "port": sender.port, "txt": txt]) }
        }

        func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
            Bonjour.resolving.removeAll { $0 === sender }
        }
    }
}
