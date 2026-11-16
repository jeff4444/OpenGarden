// A session's Opus sound decoded to PCM: see opus.h.

#include "opus.h"
#include "encoder.h"

#include <mfapi.h>
#include <mferror.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>

namespace live {

namespace {

winrt::com_ptr<IMFTransform> make() {
    startMediaFoundation();
    MFT_REGISTER_TYPE_INFO in{MFMediaType_Audio, MFAudioFormat_Opus};
    IMFActivate** found = nullptr;
    UINT32 count = 0;
    winrt::com_ptr<IMFTransform> made;
    if (SUCCEEDED(MFTEnumEx(MFT_CATEGORY_AUDIO_DECODER, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER, &in, nullptr,
                            &found, &count))) {
        for (UINT32 i = 0; i < count; i++) {
            if (!made) found[i]->ActivateObject(IID_PPV_ARGS(made.put()));
            found[i]->Release();
        }
        CoTaskMemFree(found);
    }
    return made;
}

/** The OpusHead for a plain stream at 48 kHz: version 1, [channels], 312 samples' pre-skip, no gain, mapping family 0. */
Bytes usualHead(int channels) {
    Bytes head = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, static_cast<uint8_t>(channels), 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0};
    return head;
}

} // namespace

bool OpusDecoder::can() {
    try {
        return make() != nullptr;
    } catch (...) {
        return false;
    }
}

Bytes OpusDecoder::findHead(Bytes const& setup) {
    static char const magic[] = "OpusHead";
    auto at = std::search(setup.begin(), setup.end(), magic, magic + 8);
    if (at == setup.end() || setup.end() - at < 19) return {};
    return Bytes(at, at + 19);
}

OpusDecoder::OpusDecoder(int channels, Bytes const& head) {
    transform = make();
    if (!transform) throw std::runtime_error("this PC has no Opus decoder");
    Bytes said = head.size() >= 19 ? head : usualHead(std::clamp(channels, 1, 2));
    int streamChannels = std::clamp(static_cast<int>(said[9]), 1, 2);

    winrt::com_ptr<IMFMediaType> input;
    winrt::check_hresult(MFCreateMediaType(input.put()));
    input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
    input->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_Opus);
    input->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
    input->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(streamChannels));
    input->SetBlob(MF_MT_USER_DATA, said.data(), static_cast<UINT32>(said.size()));
    winrt::check_hresult(transform->SetInputType(0, input.get(), 0));

    // 16-bit PCM out where it gives it; else floats, made 16-bit here.
    winrt::com_ptr<IMFMediaType> chosen;
    for (DWORD i = 0;; i++) {
        winrt::com_ptr<IMFMediaType> offered;
        if (FAILED(transform->GetOutputAvailableType(0, i, offered.put()))) break;
        GUID subtype{};
        UINT32 bits = 0;
        offered->GetGUID(MF_MT_SUBTYPE, &subtype);
        offered->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
        if (subtype == MFAudioFormat_PCM && bits == 16) {
            chosen = offered;
            floats = false;
            break;
        }
        if (subtype == MFAudioFormat_Float && !chosen) {
            chosen = offered;
            floats = true;
        }
    }
    if (!chosen) throw std::runtime_error("the Opus decoder gives no PCM");
    winrt::check_hresult(transform->SetOutputType(0, chosen.get(), 0));
    UINT32 had = 2;
    chosen->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &had);
    outChannels = static_cast<int>(had);
    MFT_OUTPUT_STREAM_INFO info{};
    transform->GetOutputStreamInfo(0, &info);
    // Room for the longest packet Opus has: 120 ms.
    outputSize = std::max<DWORD>(info.cbSize, static_cast<DWORD>(5760 * outChannels * (floats ? 4 : 2)));
    transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
}

OpusDecoder::~OpusDecoder() {
    if (transform) transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
}

bool OpusDecoder::decode(Bytes const& packet, std::vector<int16_t>& out) {
    if (packet.empty()) return true;
    winrt::com_ptr<IMFMediaBuffer> buffer;
    if (FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(packet.size()), buffer.put()))) return false;
    BYTE* into = nullptr;
    buffer->Lock(&into, nullptr, nullptr);
    std::memcpy(into, packet.data(), packet.size());
    buffer->Unlock();
    buffer->SetCurrentLength(static_cast<DWORD>(packet.size()));
    winrt::com_ptr<IMFSample> sample;
    MFCreateSample(sample.put());
    sample->AddBuffer(buffer.get());
    sample->SetSampleTime(time);
    sample->SetSampleDuration(200000);
    time += 200000;
    if (FAILED(transform->ProcessInput(0, sample.get(), 0))) return false;
    while (true) {
        winrt::com_ptr<IMFSample> made;
        winrt::com_ptr<IMFMediaBuffer> room;
        MFCreateSample(made.put());
        MFCreateMemoryBuffer(outputSize, room.put());
        made->AddBuffer(room.get());
        MFT_OUTPUT_DATA_BUFFER output{};
        output.pSample = made.get();
        DWORD status = 0;
        HRESULT hr = transform->ProcessOutput(0, 1, &output, &status);
        if (output.pEvents) output.pEvents->Release();
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return true;
        if (FAILED(hr)) return false;
        winrt::com_ptr<IMFMediaBuffer> whole;
        if (FAILED(made->ConvertToContiguousBuffer(whole.put()))) return false;
        BYTE* bytes = nullptr;
        DWORD length = 0;
        whole->Lock(&bytes, nullptr, &length);
        if (floats) {
            auto const* values = reinterpret_cast<float const*>(bytes);
            size_t n = length / sizeof(float);
            for (size_t i = 0; i < n; i++) out.push_back(static_cast<int16_t>(std::lround(std::clamp(values[i], -1.0f, 1.0f) * 32767.0f)));
        } else {
            auto const* values = reinterpret_cast<int16_t const*>(bytes);
            out.insert(out.end(), values, values + length / sizeof(int16_t));
        }
        whole->Unlock();
    }
}

} // namespace live
