// A watched session's sound, played here: see play.h.

#include "play.h"

#include <audioclient.h>
#include <mmdeviceapi.h>

#include <algorithm>
#include <cstring>

namespace live {

namespace {

constexpr int RING_SECONDS = 2;
/** The output's own buffer: as short as Windows' shared mode lets it be, near enough. */
constexpr REFERENCE_TIME OUTPUT_BUFFER = 200000; // 20 ms

std::wstring defaultOutput(IMMDeviceEnumerator* devices) {
    winrt::com_ptr<IMMDevice> device;
    if (FAILED(devices->GetDefaultAudioEndpoint(eRender, eConsole, device.put()))) return L"";
    wchar_t* id = nullptr;
    if (FAILED(device->GetId(&id))) return L"";
    std::wstring out = id;
    CoTaskMemFree(id);
    return out;
}

} // namespace

Player::Player(int targetMs) : targetMs(targetMs), ring(static_cast<size_t>(48000 * RING_SECONDS * 2)) {
    thread = std::thread([this] { run(); });
}

Player::~Player() { stop(); }

void Player::stop() {
    if (stopping.exchange(true)) return;
    changed.notify_all();
    if (thread.joinable()) thread.join();
}

bool Player::configure(std::wstring const& codec, int rate, int channels) {
    if (codec == L"opus") {
        // Opus is decoded at 48 kHz whatever was recorded.
        rate = 48000;
        opus.reset();
        opusFailed = false;
    }
    std::lock_guard<std::mutex> held(lock);
    rate = rate > 0 ? rate : 48000;
    channels = std::clamp(channels, 1, 2);
    if (codec != this->codec || rate != this->rate || channels != this->channels) {
        this->codec = codec;
        this->rate = rate;
        this->channels = channels;
        ring.assign(static_cast<size_t>(rate * RING_SECONDS * 2), 0);
        readAt = 0;
        filled = 0;
        priming = true;
        reopen = true;
        changed.notify_all();
    }
    return codec == L"pcm" || (codec == L"opus" && OpusDecoder::can());
}

std::wstring Player::tally() {
    std::lock_guard<std::mutex> held(lock);
    std::wstring out = std::to_wstring(packets) + L" " + codec + L" packets";
    if (undecoded) out += L" (" + std::to_wstring(undecoded) + L" not decoded)";
    out += opened ? L", " + std::to_wstring(framesPlayed * 1000 / std::max(rate, 1)) + L" ms played, ran dry " + std::to_wstring(dry) + L" times"
                  : std::wstring(L", no output opened");
    out += L", " + std::to_wstring(targetMs.load()) + L" ms behind at the end";
    if (muted) out += L", quiet here";
    return out;
}

void Player::packet(Bytes const& data, bool config) {
    std::wstring now;
    int count;
    {
        std::lock_guard<std::mutex> held(lock);
        now = codec;
        count = channels;
        if (!config) packets++;
    }
    if (now == L"pcm") {
        if (!config) write(reinterpret_cast<int16_t const*>(data.data()), data.size() / (2 * static_cast<size_t>(count)), count);
        return;
    }
    if (now != L"opus") return;
    if (config) {
        // The stream's OpusHead: the decoder is made again with it.
        auto head = OpusDecoder::findHead(data);
        if (!head.empty()) {
            opusHead = head;
            opus.reset();
            opusFailed = false;
        }
        return;
    }
    if (!opus && !opusFailed) {
        try {
            opus = std::make_unique<OpusDecoder>(count, opusHead);
        } catch (...) {
            opusFailed = true;
        }
    }
    decoded.clear();
    if (opus && opus->decode(data, decoded)) {
        write(decoded.data(), decoded.size() / static_cast<size_t>(opus->channels()), opus->channels());
    } else {
        std::lock_guard<std::mutex> held(lock);
        undecoded++;
    }
}

void Player::write(int16_t const* samples, size_t frames, int channels) {
    std::lock_guard<std::mutex> held(lock);
    size_t capacity = ring.size() / 2;
    size_t target = static_cast<size_t>(rate) * static_cast<size_t>(targetMs) / 1000;
    for (size_t i = 0; i < frames; i++) {
        int16_t left = samples[i * channels];
        int16_t right = channels == 2 ? samples[i * channels + 1] : left;
        size_t at = (readAt + filled) % capacity;
        ring[at * 2] = left;
        ring[at * 2 + 1] = right;
        if (filled < capacity) filled++;
        else readAt = (readAt + 1) % capacity; // full: the oldest goes
    }
    // Far behind (the network held it up, then let it all go): back to the target at once.
    if (filled > target * 3) {
        size_t drop = filled - target;
        readAt = (readAt + drop) % capacity;
        filled -= drop;
    }
}

int64_t Player::latency() const { return static_cast<int64_t>(targetMs) * 1000 + outputDelay.load(); }

void Player::run() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    winrt::com_ptr<IMMDeviceEnumerator> devices;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(devices.put())))) return;
    HANDLE ready = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    while (!stopping) {
        // The output, opened for what the session sends now.
        int openRate, openChannels;
        {
            std::lock_guard<std::mutex> held(lock);
            openRate = rate;
            openChannels = 2;
            reopen = false;
        }
        std::wstring device = defaultOutput(devices.get());
        winrt::com_ptr<IMMDevice> endpoint;
        winrt::com_ptr<IAudioClient> client;
        winrt::com_ptr<IAudioRenderClient> render;
        WAVEFORMATEX format{};
        format.wFormatTag = WAVE_FORMAT_PCM;
        format.nChannels = static_cast<WORD>(openChannels);
        format.nSamplesPerSec = static_cast<DWORD>(openRate);
        format.wBitsPerSample = 16;
        format.nBlockAlign = static_cast<WORD>(openChannels * 2);
        format.nAvgBytesPerSec = format.nSamplesPerSec * format.nBlockAlign;
        UINT32 bufferFrames = 0;
        bool open = SUCCEEDED(devices->GetDefaultAudioEndpoint(eRender, eConsole, endpoint.put())) &&
                    SUCCEEDED(endpoint->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void())) &&
                    SUCCEEDED(client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                                 AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
                                                 OUTPUT_BUFFER, 0, &format, nullptr)) &&
                    SUCCEEDED(client->SetEventHandle(ready)) && SUCCEEDED(client->GetBufferSize(&bufferFrames)) &&
                    SUCCEEDED(client->GetService(IID_PPV_ARGS(render.put()))) && SUCCEEDED(client->Start());
        if (!open) {
            // No output (none plugged in, or it is busy): try again in a moment.
            std::unique_lock<std::mutex> held(lock);
            changed.wait_for(held, std::chrono::seconds(1), [this] { return stopping.load() || reopen; });
            continue;
        }
        {
            std::lock_guard<std::mutex> held(lock);
            opened = true;
        }
        REFERENCE_TIME streamLatency = 0;
        client->GetStreamLatency(&streamLatency);
        outputDelay = streamLatency / 10 + static_cast<int64_t>(bufferFrames) * 1'000'000 / openRate;
        auto lastCheck = std::chrono::steady_clock::now();
        while (!stopping) {
            DWORD waited = WaitForSingleObject(ready, 200);
            {
                std::lock_guard<std::mutex> held(lock);
                if (reopen) break;
            }
            // The default output changed (headphones plugged in, say): it follows.
            if (std::chrono::steady_clock::now() - lastCheck > std::chrono::seconds(2)) {
                lastCheck = std::chrono::steady_clock::now();
                if (defaultOutput(devices.get()) != device) break;
            }
            if (waited != WAIT_OBJECT_0) continue;
            UINT32 padding = 0;
            if (FAILED(client->GetCurrentPadding(&padding))) break; // the output went
            UINT32 room = bufferFrames - padding;
            if (room == 0) continue;
            BYTE* into = nullptr;
            if (FAILED(render->GetBuffer(room, &into))) break;
            auto* out = reinterpret_cast<int16_t*>(into);
            {
                std::lock_guard<std::mutex> held(lock);
                size_t capacity = ring.size() / 2;
                size_t target = static_cast<size_t>(rate) * static_cast<size_t>(targetMs) / 1000;
                if (priming && filled >= target) priming = false;
                for (UINT32 i = 0; i < room; i++) {
                    if (priming || filled == 0) {
                        // Ran dry: silence until it has its target again.
                        if (wasPlaying) {
                            dry++;
                            wasPlaying = false;
                            targetMs = std::min(targetMs + 20, static_cast<int>(MAX_TARGET_MS));
                            target = static_cast<size_t>(rate) * static_cast<size_t>(targetMs) / 1000;
                        }
                        priming = true;
                        out[i * 2] = 0;
                        out[i * 2 + 1] = 0;
                        continue;
                    }
                    // Just behind: one frame in 500 left out, which nobody hears, until it is back.
                    if (filled > target * 3 / 2 && ++played % 500 == 0 && filled > 1) {
                        readAt = (readAt + 1) % capacity;
                        filled--;
                    }
                    wasPlaying = true;
                    framesPlayed++;
                    bool quiet = muted.load();
                    out[i * 2] = quiet ? 0 : ring[readAt * 2];
                    out[i * 2 + 1] = quiet ? 0 : ring[readAt * 2 + 1];
                    readAt = (readAt + 1) % capacity;
                    filled--;
                }
            }
            render->ReleaseBuffer(room, 0);
        }
        client->Stop();
    }
    CloseHandle(ready);
}

} // namespace live
