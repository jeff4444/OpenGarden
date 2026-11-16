// OpenGarden Media for Windows: the program that sends and shows live sessions (docs/PROTOCOL.md,
// "Live sessions (channel 17)"). This PC's screen to a phone, and later a phone's screen here. It
// is its own process, as on a Mac (mac/media), so an encoder's or a decoder's trouble never stalls
// the clipboard, the AirPods or the device pages; the app starts it when a session needs it. It
// makes no decisions: the app says what to send and show over the same bridge as the native layer
// (one JSON object a line), and the picture, sound and input go over each session's own
// connection, never through the app.

#include "channel.h"
#include "selftest.h"

int wmain(int argc, wchar_t** argv) {
    for (int i = 1; i < argc; i++) {
        if (std::wstring(argv[i]) == L"--self-test") return live::selfTest(i + 1 < argc ? argv[i + 1] : L"docs\\live-vectors.json");
    }
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    live::startNetwork();

    bridge::on(L"hello", [](bridge::JsonObject const&, bridge::Answer const& answer) {
        bridge::JsonObject o;
        bridge::putNumber(o, L"version", 1);
        bridge::putNumber(o, L"pid", GetCurrentProcessId());
        answer(o);
    });

    return bridge::run();
}
