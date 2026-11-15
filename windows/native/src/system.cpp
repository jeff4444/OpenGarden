// What this PC says about itself: its name, its model, which Windows, whether it is a laptop or a
// desktop, and its addresses on the local network.
//
//   system.info {}        -> {name, model, maker, system, build, form}
//   net.addresses {}      -> {addresses: [...], network}  IPv4 on Wi-Fi and Ethernet with a way out, Wi-Fi
//                            first; network is what the first is on: "wifi", "ethernet" or "none"

#include "bridge.h"

#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <powrprof.h>

#include <algorithm>

using namespace bridge;

namespace {

std::wstring registryText(HKEY root, wchar_t const* path, wchar_t const* name) {
    wchar_t value[512];
    DWORD size = sizeof(value);
    if (RegGetValueW(root, path, name, RRF_RT_REG_SZ, nullptr, value, &size) != ERROR_SUCCESS) return L"";
    std::wstring text(value);
    while (!text.empty() && iswspace(text.back())) text.pop_back();
    return text;
}

/** What makers write when they have nothing to say. */
bool meaningless(std::wstring const& text) {
    std::wstring lower = text;
    std::transform(lower.begin(), lower.end(), lower.begin(), ::towlower);
    return lower.empty() || lower.find(L"to be filled") != std::wstring::npos || lower == L"system product name" ||
           lower == L"system manufacturer" || lower == L"default string" || lower == L"not applicable" || lower == L"o.e.m.";
}

std::wstring computerName() {
    wchar_t name[256];
    DWORD size = 256;
    if (GetComputerNameExW(ComputerNamePhysicalDnsHostname, name, &size)) return name;
    size = 256;
    if (GetComputerNameW(name, &size)) return name;
    return L"PC";
}

bool isPrivate(ULONG address /* network order */) {
    unsigned char const* b = reinterpret_cast<unsigned char const*>(&address);
    return b[0] == 10 || (b[0] == 172 && (b[1] & 0xF0) == 16) || (b[0] == 192 && b[1] == 168);
}

bool contains(std::wstring const& text, wchar_t const* part) {
    std::wstring lower = text;
    std::transform(lower.begin(), lower.end(), lower.begin(), ::towlower);
    return lower.find(part) != std::wstring::npos;
}

} // namespace

/** This PC's IPv4 addresses on real local networks: Wi-Fi first (0), then Ethernet (1). Virtual
 *  adapters (WSL, Hyper-V, VPNs) and adapters with no gateway are left out: a phone can't reach those. */
std::vector<std::pair<int, std::wstring>> rankedAddresses() {
    std::vector<std::pair<int, std::wstring>> found;
    ULONG size = 32 * 1024;
    std::vector<unsigned char> buffer(size);
    ULONG flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    ULONG result = GetAdaptersAddresses(AF_INET, flags, nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buffer.data()), &size);
    if (result == ERROR_BUFFER_OVERFLOW) {
        buffer.resize(size);
        result = GetAdaptersAddresses(AF_INET, flags, nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buffer.data()), &size);
    }
    if (result != NO_ERROR) return {};
    for (auto* adapter = reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buffer.data()); adapter; adapter = adapter->Next) {
        if (adapter->OperStatus != IfOperStatusUp || !adapter->FirstGatewayAddress) continue;
        bool wifi = adapter->IfType == IF_TYPE_IEEE80211;
        if (!wifi && adapter->IfType != IF_TYPE_ETHERNET_CSMACD) continue;
        std::wstring description = adapter->Description ? adapter->Description : L"";
        std::wstring friendly = adapter->FriendlyName ? adapter->FriendlyName : L"";
        if (contains(description, L"virtual") || contains(description, L"hyper-v") || contains(description, L"vpn") ||
            contains(description, L"tap-") || contains(friendly, L"vethernet") || contains(friendly, L"wsl")) continue;
        for (auto* unicast = adapter->FirstUnicastAddress; unicast; unicast = unicast->Next) {
            auto* ip = reinterpret_cast<sockaddr_in*>(unicast->Address.lpSockaddr);
            if (ip->sin_family != AF_INET || !isPrivate(ip->sin_addr.S_un.S_addr)) continue;
            wchar_t text[INET_ADDRSTRLEN];
            if (InetNtopW(AF_INET, &ip->sin_addr, text, INET_ADDRSTRLEN)) found.emplace_back(wifi ? 0 : 1, text);
        }
    }
    std::stable_sort(found.begin(), found.end(), [](auto const& a, auto const& b) { return a.first < b.first; });
    return found;
}

std::vector<std::wstring> localAddresses() {
    std::vector<std::wstring> addresses;
    for (auto& [rank, address] : rankedAddresses()) addresses.push_back(address);
    return addresses;
}

std::wstring thisComputerName() { return computerName(); }

void registerSystem() {
    on(L"system.info", [](JsonObject const&, Answer const& answer) {
        JsonObject o;
        putText(o, L"name", computerName());
        wchar_t const* bios = L"HARDWARE\\DESCRIPTION\\System\\BIOS";
        std::wstring model = registryText(HKEY_LOCAL_MACHINE, bios, L"SystemProductName");
        std::wstring family = registryText(HKEY_LOCAL_MACHINE, bios, L"SystemFamily");
        std::wstring maker = registryText(HKEY_LOCAL_MACHINE, bios, L"SystemManufacturer");
        // Some makers put the friendly name in the family ("Surface Laptop 5") and a code in the product.
        if (meaningless(model)) model = meaningless(family) ? L"" : family;
        putText(o, L"model", model);
        putText(o, L"maker", meaningless(maker) ? L"" : maker);
        wchar_t const* version = L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";
        std::wstring build = registryText(HKEY_LOCAL_MACHINE, version, L"CurrentBuildNumber");
        int number = _wtoi(build.c_str());
        putText(o, L"system", number >= 22000 ? L"Windows 11" : L"Windows 10");
        putText(o, L"build", build);
        // Laptops and tablets are what Windows calls mobile; anything else stands on a desk.
        POWER_PLATFORM_ROLE role = PowerDeterminePlatformRoleEx(POWER_PLATFORM_ROLE_V2);
        putText(o, L"form", role == PlatformRoleMobile || role == PlatformRoleSlate ? L"laptop" : L"desktop");
        answer(o);
    });
    on(L"net.addresses", [](JsonObject const&, Answer const& answer) {
        JsonObject o;
        JsonArray list;
        auto ranked = rankedAddresses();
        for (auto const& [rank, address] : ranked) list.Append(JsonValue::CreateStringValue(address));
        putArray(o, L"addresses", list);
        putText(o, L"network", ranked.empty() ? L"none" : ranked.front().first == 0 ? L"wifi" : L"ethernet");
        answer(o);
    });
}
