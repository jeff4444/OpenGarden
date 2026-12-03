// Finding the garden's other members on the network, by mDNS (what Apple calls Bonjour), through
// Windows' own DNS-SD (Windows 10 1809 and later). Windows' DNS Client service does the sending
// and answering, so this works beside the system's own responder and its firewall rules. The same
// commands as the Mac's Bonjour:
//
//   bonjour.announce {name, type, port, txt}  announce this PC, e.g. type "_opengarden._tcp"
//   bonjour.browse {type}                     report every service of that type that is heard
//   -> bonjour.found {name, hosts, port, txt}
//   bonjour.stop {}                           stop both

#include "bridge.h"

#include <windns.h>
#include <winsock2.h>
#include <ws2tcpip.h>

#include <chrono>
#include <map>
#include <mutex>

using namespace bridge;

std::wstring thisComputerName();
std::vector<std::wstring> localAddresses();

namespace {

DNS_SERVICE_REGISTER_REQUEST registration{};
bool announced = false;
// Instances are kept until the process ends: Windows may still be using one after it is withdrawn.
std::vector<PDNS_SERVICE_INSTANCE> instances;

std::wstring browsing; // the full name browsed for, "_opengarden._tcp.local"; empty when not browsing
DNS_SERVICE_CANCEL browseCancel{};
bool browseRunning = false;

struct Resolving {
    std::wstring name;
    DNS_SERVICE_CANCEL cancel{};
};
std::map<std::wstring, std::chrono::steady_clock::time_point> resolvingSince; // main thread only

VOID WINAPI registered(DWORD status, PVOID, PDNS_SERVICE_INSTANCE instance) {
    if (status != ERROR_SUCCESS) log(L"announcing ended: " + std::to_wstring(status));
    if (instance) DnsServiceFreeInstance(instance);
}

VOID WINAPI resolved(DWORD status, PVOID context, PDNS_SERVICE_INSTANCE instance) {
    auto* resolving = static_cast<Resolving*>(context);
    if (status == ERROR_SUCCESS && instance) {
        JsonObject found;
        putText(found, L"name", instance->pszInstanceName ? instance->pszInstanceName : resolving->name);
        JsonArray hosts;
        if (instance->ip4Address) {
            in_addr address{};
            address.S_un.S_addr = *instance->ip4Address;
            wchar_t text[INET_ADDRSTRLEN];
            if (InetNtopW(AF_INET, &address, text, INET_ADDRSTRLEN)) hosts.Append(JsonValue::CreateStringValue(text));
        }
        if (instance->ip6Address) {
            // After IPv4: on some Wi-Fi two devices can't reach each other over IPv4 (no answer
            // to ARP) but still can over IPv6. Link-local (fe80::/10) needs its network named, so
            // it is left out; Java would take the name below to its IPv4 address first anyway.
            const BYTE* bytes = instance->ip6Address->IP6Byte;
            bool linkLocal = bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80;
            bool unset = true;
            for (int i = 0; i < 16; i++) unset = unset && bytes[i] == 0;
            wchar_t text[INET6_ADDRSTRLEN];
            if (!linkLocal && !unset && InetNtopW(AF_INET6, bytes, text, INET6_ADDRSTRLEN)) hosts.Append(JsonValue::CreateStringValue(text));
        }
        if (instance->pszHostName && *instance->pszHostName) {
            // The name too: Windows can look it up again by mDNS if the address changes.
            std::wstring host = instance->pszHostName;
            if (!host.empty() && host.back() == L'.') host.pop_back();
            hosts.Append(JsonValue::CreateStringValue(host));
        }
        putArray(found, L"hosts", hosts);
        putNumber(found, L"port", instance->wPort);
        JsonObject txt;
        for (DWORD i = 0; i < instance->dwPropertyCount; i++) {
            if (instance->keys[i]) putText(txt, instance->keys[i], instance->values[i] ? instance->values[i] : L"");
        }
        putObject(found, L"txt", txt);
        if (hosts.Size() > 0 && instance->wPort != 0) say(L"bonjour.found", found);
    }
    if (instance) DnsServiceFreeInstance(instance);
    std::wstring name = resolving->name;
    delete resolving;
    post([name] { resolvingSince.erase(name); });
}

/** Main thread. Asks where a service that was heard of is, unless that is already being asked. */
void resolve(std::wstring const& name) {
    auto now = std::chrono::steady_clock::now();
    auto found = resolvingSince.find(name);
    if (found != resolvingSince.end() && now - found->second < std::chrono::seconds(10)) return;
    resolvingSince[name] = now;
    auto* resolving = new Resolving{name};
    DNS_SERVICE_RESOLVE_REQUEST request{};
    request.Version = DNS_QUERY_REQUEST_VERSION1;
    request.InterfaceIndex = 0;
    request.QueryName = resolving->name.data();
    request.pResolveCompletionCallback = resolved;
    request.pQueryContext = resolving;
    if (DnsServiceResolve(&request, &resolving->cancel) != DNS_REQUEST_PENDING) {
        resolvingSince.erase(name);
        delete resolving;
    }
}

VOID WINAPI browsed(DWORD status, PVOID, PDNS_RECORD records) {
    std::vector<std::wstring> names;
    if (status == ERROR_SUCCESS) {
        for (PDNS_RECORD record = records; record; record = record->pNext) {
            // A time to live of zero is a service saying goodbye.
            if (record->wType == DNS_TYPE_PTR && record->dwTtl > 0 && record->Data.PTR.pNameHost) names.emplace_back(record->Data.PTR.pNameHost);
        }
    }
    if (records) DnsRecordListFree(records, DnsFreeRecordList);
    if (!names.empty()) post([names] {
        for (auto const& name : names) resolve(name);
    });
}

void startBrowsing() {
    if (browsing.empty() || browseRunning) return;
    DNS_SERVICE_BROWSE_REQUEST request{};
    request.Version = DNS_QUERY_REQUEST_VERSION1;
    request.InterfaceIndex = 0;
    request.QueryName = browsing.c_str();
    request.pBrowseCallback = browsed;
    request.pQueryContext = nullptr;
    browseCancel = {};
    browseRunning = DnsServiceBrowse(&request, &browseCancel) == DNS_REQUEST_PENDING;
    if (!browseRunning) log(L"couldn't browse for " + browsing);
}

void stopBrowsing() {
    if (browseRunning) DnsServiceBrowseCancel(&browseCancel);
    browseRunning = false;
}

void withdraw() {
    if (!announced) return;
    DnsServiceDeRegister(&registration, nullptr);
    announced = false;
}

std::wstring fullName(std::wstring type) {
    if (type.empty()) type = L"_opengarden._tcp";
    if (type.back() == L'.') type.pop_back();
    if (type.size() < 6 || type.compare(type.size() - 6, 6, L".local") != 0) type += L".local";
    return type;
}

} // namespace

void registerDiscovery() {
    on(L"bonjour.announce", [](JsonObject const& ask, Answer const& answer) {
        withdraw();
        std::wstring instanceName = text(ask, L"name") + L"." + fullName(text(ask, L"type"));
        // Under this PC's own name: Windows answers for it on each network with that network's
        // address. The Wi-Fi address is given too, as the one that goes with the service. (A name of
        // OpenGarden's own isn't answered for at all.) Members also link out to the members they
        // find, so a link forms whichever side reaches the other first.
        std::wstring host = thisComputerName() + L".local";
        IP4_ADDRESS address = 0;
        bool hasAddress = false;
        auto addresses = localAddresses();
        if (!addresses.empty() && InetPtonW(AF_INET, addresses.front().c_str(), &address) == 1) hasAddress = true;
        std::vector<std::wstring> keys, values;
        if (ask.HasKey(L"txt")) {
            for (auto const& pair : ask.GetNamedObject(L"txt")) {
                keys.emplace_back(pair.Key());
                values.emplace_back(pair.Value().ValueType() == winrt::Windows::Data::Json::JsonValueType::String ? std::wstring(pair.Value().GetString()) : L"");
            }
        }
        std::vector<PCWSTR> keyPointers, valuePointers;
        for (size_t i = 0; i < keys.size(); i++) {
            keyPointers.push_back(keys[i].c_str());
            valuePointers.push_back(values[i].c_str());
        }
        auto port = static_cast<WORD>(number(ask, L"port"));
        PDNS_SERVICE_INSTANCE instance = DnsServiceConstructInstance(instanceName.c_str(), host.c_str(), hasAddress ? &address : nullptr, nullptr, port, 0, 0,
                                                                     static_cast<DWORD>(keys.size()), keyPointers.data(), valuePointers.data());
        if (!instance) {
            answer(failed(L"couldn't describe the service"));
            return;
        }
        instances.push_back(instance);
        registration = {};
        registration.Version = DNS_QUERY_REQUEST_VERSION1;
        registration.InterfaceIndex = 0;
        registration.pServiceInstance = instance;
        registration.pRegisterCompletionCallback = registered;
        registration.pQueryContext = nullptr;
        registration.hCredentials = nullptr;
        registration.unicastEnabled = FALSE;
        DWORD status = DnsServiceRegister(&registration, nullptr);
        announced = status == DNS_REQUEST_PENDING;
        if (!announced) {
            answer(failed(L"Windows wouldn't announce it (" + std::to_wstring(status) + L")"));
            return;
        }
        answer(JsonObject());
    });
    on(L"bonjour.browse", [](JsonObject const& ask, Answer const& answer) {
        stopBrowsing();
        browsing = fullName(text(ask, L"type"));
        startBrowsing();
        static bool refreshing = false;
        if (!refreshing) {
            refreshing = true;
            // Asking again now and then hears members that came back on a new address or port, and
            // members whose first answer was lost.
            every(20'000, [] {
                if (browsing.empty()) return;
                stopBrowsing();
                resolvingSince.clear();
                startBrowsing();
            });
        }
        JsonObject o;
        putFlag(o, L"ok", browseRunning);
        answer(o);
    });
    on(L"bonjour.stop", [](JsonObject const&, Answer const& answer) {
        withdraw();
        stopBrowsing();
        browsing.clear();
        answer(JsonObject());
    });
    atExit([] {
        stopBrowsing();
        if (announced) {
            withdraw();
            // Let the goodbye go out before the process ends.
            Sleep(200);
        }
    });
}
