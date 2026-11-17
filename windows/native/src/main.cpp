// The native layer's program: the bridge (bridge.cpp), and every part's commands. OpenGarden
// Media (windows/native/media) is a program of its own on the same bridge.

#include "bridge.h"

int wmain() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    bridge::on(L"hello", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putNumber(o, L"version", 1);
        bridge::putNumber(o, L"pid", GetCurrentProcessId());
        answer(o);
    });
    registerSystem();
    registerClipboard();
    registerDiscovery();
    registerEarbuds();
    registerPages();
    registerNotify();
    return bridge::run();
}
