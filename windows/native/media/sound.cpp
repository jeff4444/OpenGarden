// This PC's sound by loopback: see sound.h.

#include "sound.h"

#include <audioclient.h>
#include <mmdeviceapi.h>

#include <cmath>
#include <cstring>

namespace live {

namespace {

constexpr int RATE = 48000;
constexpr int CHANNELS = 2;
constexpr size_t PACKET_BYTES = Loopback::PACKET_FRAMES * CHANNELS * 2;

/** What the output gives, made into 16-bit 48 kHz stereo. */
struct Shape {
    int rate = RATE;
    int channels = CHANNELS;
    bool floats = false;
    int bits = 16;
};

int16_t clip(float value) {
    float scaled = value * 32767.0f;
    if (scaled > 32767.0f) return 32767;
    if (scaled < -32768.0f) return -32768;
    return static_cast<int16_t>(std::lrintf(scaled));
}

} // namespace

int64_t nowMicroseconds() {
    static LARGE_INTEGER frequency = [] {
        LARGE_INTEGER f;
        QueryPerformanceFrequency(&f);
        return f;
    }();
    LARGE_INTEGER now;
    QueryPerformanceCounter(&now);
    return static_cast<int64_t>(now.QuadPart / frequency.QuadPart * 1'000'000 + now.QuadPart % frequency.QuadPart * 1'000'000 / frequency.QuadPart);
}

Loopback::Loopback(std::function<void(Bytes&&, int64_t)> packet) : packet(std::move(packet)) {}

Loopback::~Loopback() { stop(); }

void Loopback::start() {
    if (thread.joinable()) return;
    thread = std::thread([this] { run(); });
}

void Loopback::stop() {
    stopping = true;
    if (thread.joinable()) thread.join();
}

void Loopback::run() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    // The sound's own clock: where the next packet starts, in microseconds.
    int64_t clock = nowMicroseconds();
    Bytes held;
    // Fractional position when making 48 kHz from another rate.
    double step = 1.0, position = 0.0;

    // Packets go out on the sound's own clock, 60 ms behind the system's: what loopback gave by
    // then, and silence for the rest (nothing playing, or a moment's gap between its bursts).
    auto pace = [&] {
        int64_t due = nowMicroseconds() - 60'000;
        while (clock + 20'000 <= due) {
            Bytes out(PACKET_BYTES, 0);
            size_t have = std::min(held.size(), PACKET_BYTES);
            std::copy(held.begin(), held.begin() + static_cast<ptrdiff_t>(have), out.begin());
            held.erase(held.begin(), held.begin() + static_cast<ptrdiff_t>(have));
            packet(std::move(out), clock);
            clock += 20'000;
        }
        // More waiting than a few packets (the output's clock runs a little fast): the oldest goes,
        // so the delay stays short.
        size_t most = PACKET_BYTES * 5;
        if (held.size() > most) held.erase(held.begin(), held.end() - static_cast<ptrdiff_t>(most));
    };

    while (!stopping) {
        winrt::com_ptr<IMMDeviceEnumerator> devices;
        winrt::com_ptr<IMMDevice> output;
        winrt::com_ptr<IAudioClient> client;
        winrt::com_ptr<IAudioCaptureClient> capture;
        Shape shape;
        try {
            winrt::check_hresult(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(devices.put())));
            winrt::check_hresult(devices->GetDefaultAudioEndpoint(eRender, eConsole, output.put()));
            winrt::check_hresult(output->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void()));
            // Asked for as the protocol wants it, which Windows converts to; else the output's own
            // mix (usually 32-bit float), converted here.
            WAVEFORMATEX want{};
            want.wFormatTag = WAVE_FORMAT_PCM;
            want.nChannels = CHANNELS;
            want.nSamplesPerSec = RATE;
            want.wBitsPerSample = 16;
            want.nBlockAlign = CHANNELS * 2;
            want.nAvgBytesPerSec = RATE * want.nBlockAlign;
            DWORD flags = AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            if (FAILED(client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, 2'000'000, 0, &want, nullptr))) {
                client = nullptr;
                winrt::check_hresult(output->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, client.put_void()));
                WAVEFORMATEX* mix = nullptr;
                winrt::check_hresult(client->GetMixFormat(&mix));
                shape.rate = static_cast<int>(mix->nSamplesPerSec);
                shape.channels = mix->nChannels;
                shape.bits = mix->wBitsPerSample;
                shape.floats = mix->wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
                               (mix->wFormatTag == WAVE_FORMAT_EXTENSIBLE && reinterpret_cast<WAVEFORMATEXTENSIBLE*>(mix)->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT);
                HRESULT made = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 2'000'000, 0, mix, nullptr);
                CoTaskMemFree(mix);
                winrt::check_hresult(made);
            }
            step = static_cast<double>(shape.rate) / RATE;
            winrt::check_hresult(client->GetService(IID_PPV_ARGS(capture.put())));
            winrt::check_hresult(client->Start());
        } catch (...) {
            // No output now (none at all, or changing): silence, and try again shortly.
            for (int i = 0; i < 25 && !stopping; i++) {
                Sleep(20);
                pace();
            }
            continue;
        }

        bool lost = false;
        while (!stopping && !lost) {
            Sleep(10);
            UINT32 waiting = 0;
            bool heard = false;
            while (true) {
                HRESULT next = capture->GetNextPacketSize(&waiting);
                if (FAILED(next)) {
                    lost = true;
                    break;
                }
                if (waiting == 0) break;
                BYTE* data = nullptr;
                UINT32 frames = 0;
                DWORD state = 0;
                if (FAILED(capture->GetBuffer(&data, &frames, &state, nullptr, nullptr))) {
                    lost = true;
                    break;
                }
                heard = true;
                bool silent = state & AUDCLNT_BUFFERFLAGS_SILENT;
                if (!shape.floats && shape.bits == 16 && shape.rate == RATE && shape.channels == CHANNELS) {
                    size_t size = static_cast<size_t>(frames) * CHANNELS * 2;
                    if (silent) held.resize(held.size() + size, 0);
                    else held.insert(held.end(), data, data + size);
                } else {
                    // Another shape: to stereo floats, then to 48 kHz by straight-line steps, then to 16 bits.
                    std::vector<float> in(static_cast<size_t>(frames) * CHANNELS, 0.0f);
                    if (!silent) {
                        for (UINT32 f = 0; f < frames; f++) {
                            for (int c = 0; c < CHANNELS; c++) {
                                int from = std::min(c, shape.channels - 1);
                                size_t at = static_cast<size_t>(f) * shape.channels + from;
                                float v = 0.0f;
                                if (shape.floats && shape.bits == 32) v = reinterpret_cast<float const*>(data)[at];
                                else if (shape.bits == 16) v = reinterpret_cast<int16_t const*>(data)[at] / 32768.0f;
                                else if (shape.bits == 32) v = reinterpret_cast<int32_t const*>(data)[at] / 2147483648.0f;
                                in[static_cast<size_t>(f) * CHANNELS + c] = v;
                            }
                        }
                    }
                    while (frames > 0 && position < frames) {
                        size_t base = static_cast<size_t>(position);
                        double fraction = position - static_cast<double>(base);
                        for (int c = 0; c < CHANNELS; c++) {
                            float a = in[base * CHANNELS + c];
                            float b = base + 1 < frames ? in[(base + 1) * CHANNELS + c] : a;
                            int16_t s = clip(static_cast<float>(a + (b - a) * fraction));
                            held.push_back(static_cast<uint8_t>(s & 0xFF));
                            held.push_back(static_cast<uint8_t>((s >> 8) & 0xFF));
                        }
                        position += step;
                    }
                    position = std::max(0.0, position - frames);
                }
                capture->ReleaseBuffer(frames);
            }
            (void)heard;
            pace();
        }
        if (client) client->Stop();
    }
}

} // namespace live
