// H.264 by the graphics card's own encoder: see encoder.h.

#include "encoder.h"

#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>

#include <stdexcept>

namespace live {

namespace {
std::atomic<int> opened{0};
std::atomic<uint64_t> lastUsed{0};
} // namespace

VideoEncoder::Open::Open() {
    opened++;
    lastUsed = GetTickCount64();
}

VideoEncoder::Open::~Open() {
    opened--;
    lastUsed = GetTickCount64();
}

int encodersOpen() { return opened.load(); }
uint64_t encoderLastUsed() { return lastUsed.load(); }

void startMediaFoundation() {
    static bool started = SUCCEEDED(MFStartup(MF_VERSION, MFSTARTUP_NOSOCKET));
    if (!started) throw std::runtime_error("Media Foundation didn't start");
}

namespace {

void setValue(ICodecAPI* codec, GUID const& what, VARTYPE type, ULONG value) {
    VARIANT v;
    VariantInit(&v);
    v.vt = type;
    if (type == VT_BOOL) v.boolVal = value ? VARIANT_TRUE : VARIANT_FALSE;
    else v.ulVal = value;
    codec->SetValue(&what, &v);
}

/** The NAL units of an Annex-B access unit: their start (after the start code) and length. */
std::vector<std::pair<size_t, size_t>> units(Bytes const& data) {
    std::vector<size_t> starts;
    size_t n = data.size();
    for (size_t i = 0; i + 3 <= n; i++) {
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            starts.push_back(i + 3);
            i += 2;
        }
    }
    std::vector<std::pair<size_t, size_t>> out;
    for (size_t k = 0; k < starts.size(); k++) {
        size_t end = k + 1 < starts.size() ? starts[k + 1] - 3 : n;
        // A four-byte start code's leading zero belongs to it, not to the unit before.
        while (end > starts[k] && data[end - 1] == 0 && k + 1 < starts.size()) end--;
        out.emplace_back(starts[k], end - starts[k]);
    }
    return out;
}

void append(Bytes& out, Bytes const& data, size_t at, size_t length) {
    static uint8_t const code[4] = {0, 0, 0, 1};
    out.insert(out.end(), code, code + 4);
    out.insert(out.end(), data.begin() + static_cast<ptrdiff_t>(at), data.begin() + static_cast<ptrdiff_t>(at + length));
}

} // namespace

VideoEncoder::VideoEncoder(std::shared_ptr<Gpu> gpu, int width, int height, int fps, int bitrate, std::function<void(Unit&&)> encoded)
    : gpu(std::move(gpu)), width(width), height(height), fps(fps), encoded(std::move(encoded)) {
    startMediaFoundation();
    MFT_REGISTER_TYPE_INFO in{MFMediaType_Video, MFVideoFormat_NV12};
    MFT_REGISTER_TYPE_INFO out{MFMediaType_Video, MFVideoFormat_H264};
    IMFActivate** found = nullptr;
    UINT32 count = 0;
    MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER, &in, &out, &found, &count);
    // The one on the adapter the picture is on: an encoder elsewhere can't read its textures.
    IMFActivate* chosen = nullptr;
    for (UINT32 i = 0; i < count && !chosen; i++) {
        LUID luid{};
        UINT32 size = 0;
        if (SUCCEEDED(found[i]->GetBlob(MFT_ENUM_ADAPTER_LUID, reinterpret_cast<UINT8*>(&luid), sizeof(luid), &size)) &&
            luid.LowPart == this->gpu->adapter.LowPart && luid.HighPart == this->gpu->adapter.HighPart) {
            chosen = found[i];
        }
    }
    if (!chosen && count > 0) chosen = found[0];
    if (chosen) {
        wchar_t* friendly = nullptr;
        UINT32 length = 0;
        if (SUCCEEDED(chosen->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &friendly, &length))) {
            name = friendly;
            CoTaskMemFree(friendly);
        }
        chosen->ActivateObject(IID_PPV_ARGS(transform.put()));
    }
    for (UINT32 i = 0; i < count; i++) found[i]->Release();
    CoTaskMemFree(found);
    if (!transform) throw std::runtime_error("this PC has no hardware H.264 encoder");

    winrt::com_ptr<IMFAttributes> attributes;
    if (SUCCEEDED(transform->GetAttributes(attributes.put()))) {
        attributes->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE);
        attributes->SetUINT32(MF_LOW_LATENCY, TRUE);
    }
    generator = transform.as<IMFMediaEventGenerator>();

    UINT token = 0;
    winrt::check_hresult(MFCreateDXGIDeviceManager(&token, manager.put()));
    winrt::check_hresult(manager->ResetDevice(this->gpu->device.get(), token));
    winrt::check_hresult(transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(manager.get())));

    codec = transform.try_as<ICodecAPI>();
    if (codec) {
        setValue(codec.get(), CODECAPI_AVLowLatencyMode, VT_BOOL, TRUE);
        VARIANT mode;
        VariantInit(&mode);
        mode.vt = VT_UI4;
        mode.ulVal = eAVEncCommonRateControlMode_LowDelayVBR;
        if (FAILED(codec->SetValue(&CODECAPI_AVEncCommonRateControlMode, &mode))) {
            mode.ulVal = eAVEncCommonRateControlMode_CBR;
            codec->SetValue(&CODECAPI_AVEncCommonRateControlMode, &mode);
        }
        setValue(codec.get(), CODECAPI_AVEncCommonMeanBitRate, VT_UI4, static_cast<ULONG>(bitrate));
        setValue(codec.get(), CODECAPI_AVEncMPVDefaultBPictureCount, VT_UI4, 0);
        // A long GOP: key frames come when the watcher asks, or a minute apart.
        setValue(codec.get(), CODECAPI_AVEncMPVGOPSize, VT_UI4, static_cast<ULONG>(fps * 60));
    }

    winrt::com_ptr<IMFMediaType> outputType;
    winrt::check_hresult(MFCreateMediaType(outputType.put()));
    outputType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    outputType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
    outputType->SetUINT32(MF_MT_AVG_BITRATE, static_cast<UINT32>(bitrate));
    MFSetAttributeSize(outputType.get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    MFSetAttributeRatio(outputType.get(), MF_MT_FRAME_RATE, static_cast<UINT32>(fps), 1);
    MFSetAttributeRatio(outputType.get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    outputType->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    outputType->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Main);
    winrt::check_hresult(transform->SetOutputType(0, outputType.get(), 0));

    winrt::com_ptr<IMFMediaType> inputType;
    for (DWORD i = 0;; i++) {
        winrt::com_ptr<IMFMediaType> offered;
        if (FAILED(transform->GetInputAvailableType(0, i, offered.put()))) break;
        GUID subtype{};
        if (SUCCEEDED(offered->GetGUID(MF_MT_SUBTYPE, &subtype)) && subtype == MFVideoFormat_NV12) {
            inputType = offered;
            break;
        }
    }
    if (!inputType) throw std::runtime_error("the encoder doesn't take NV12");
    MFSetAttributeSize(inputType.get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    MFSetAttributeRatio(inputType.get(), MF_MT_FRAME_RATE, static_cast<UINT32>(fps), 1);
    winrt::check_hresult(transform->SetInputType(0, inputType.get(), 0));

    // What it says ahead, where it says it: the SPS and PPS for the first key frame.
    winrt::com_ptr<IMFMediaType> current;
    if (SUCCEEDED(transform->GetOutputCurrentType(0, current.put()))) {
        UINT32 size = 0;
        if (SUCCEEDED(current->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &size)) && size > 0) {
            Bytes header(size);
            if (SUCCEEDED(current->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, header.data(), size, nullptr))) {
                for (auto [at, length] : units(header)) {
                    int type = header[at] & 0x1F;
                    if (type == 7) sps.assign(header.begin() + static_cast<ptrdiff_t>(at), header.begin() + static_cast<ptrdiff_t>(at + length));
                    if (type == 8) pps.assign(header.begin() + static_cast<ptrdiff_t>(at), header.begin() + static_cast<ptrdiff_t>(at + length));
                }
            }
        }
    }

    winrt::check_hresult(transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0));
    winrt::check_hresult(transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0));
    eventThread = std::thread([this] { events(); });
}

VideoEncoder::~VideoEncoder() { close(); }

void VideoEncoder::close() {
    if (closing.exchange(true)) return;
    if (transform) {
        transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        // The event thread waits on the encoder; shutting it down ends that wait.
        if (auto shutdown = transform.try_as<IMFShutdown>()) shutdown->Shutdown();
    }
    if (eventThread.joinable()) eventThread.join();
    std::lock_guard<std::mutex> held(lock);
    pending = nullptr;
    transform = nullptr;
    generator = nullptr;
    codec = nullptr;
}

void VideoEncoder::keyFrame() { wantKey = true; }

void VideoEncoder::bitrate(int bps) {
    std::lock_guard<std::mutex> held(lock);
    if (codec && !closing) setValue(codec.get(), CODECAPI_AVEncCommonMeanBitRate, VT_UI4, static_cast<ULONG>(bps));
}

void VideoEncoder::encode(winrt::com_ptr<ID3D11Texture2D> const& picture, int64_t pts) {
    std::lock_guard<std::mutex> held(lock);
    if (closing) return;
    if (credits > 0) {
        credits--;
        feed(picture, pts);
    } else {
        // Busy: this picture waits, in place of any older one.
        pending = picture;
        pendingPts = pts;
        hasPending = true;
    }
}

/** Under the lock. */
void VideoEncoder::feed(winrt::com_ptr<ID3D11Texture2D> const& picture, int64_t pts) {
    // Times must go forward, even for a picture sent again (a key frame of a still screen).
    if (pts <= lastPts) pts = lastPts + 1;
    lastPts = pts;
    winrt::com_ptr<IMFMediaBuffer> buffer;
    if (FAILED(MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), picture.get(), 0, FALSE, buffer.put()))) return;
    if (auto plane = buffer.try_as<IMF2DBuffer>()) {
        DWORD length = 0;
        if (SUCCEEDED(plane->GetContiguousLength(&length))) buffer->SetCurrentLength(length);
    }
    winrt::com_ptr<IMFSample> sample;
    if (FAILED(MFCreateSample(sample.put()))) return;
    sample->AddBuffer(buffer.get());
    sample->SetSampleTime(pts * 10);
    sample->SetSampleDuration(10'000'000 / fps);
    if (wantKey.exchange(false) && codec) setValue(codec.get(), CODECAPI_AVEncVideoForceKeyFrame, VT_UI4, 1);
    transform->ProcessInput(0, sample.get(), 0);
}

void VideoEncoder::events() {
    winrt::init_apartment(winrt::apartment_type::multi_threaded);
    while (!closing) {
        winrt::com_ptr<IMFMediaEvent> event;
        if (FAILED(generator->GetEvent(0, event.put())) || !event) break;
        MediaEventType type = MEUnknown;
        event->GetType(&type);
        if (type == METransformNeedInput) {
            std::lock_guard<std::mutex> held(lock);
            if (closing) break;
            if (hasPending) {
                hasPending = false;
                auto picture = pending;
                pending = nullptr;
                feed(picture, pendingPts);
            } else {
                credits++;
            }
        } else if (type == METransformHaveOutput) {
            output();
        }
    }
}

void VideoEncoder::output() {
    winrt::com_ptr<IMFSample> sample;
    {
        std::lock_guard<std::mutex> held(lock);
        if (closing || !transform) return;
        MFT_OUTPUT_STREAM_INFO info{};
        transform->GetOutputStreamInfo(0, &info);
        MFT_OUTPUT_DATA_BUFFER buffer{};
        bool provides = info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES);
        if (!provides) {
            winrt::com_ptr<IMFMediaBuffer> memory;
            MFCreateMemoryBuffer(std::max<DWORD>(info.cbSize, 4 * 1024 * 1024), memory.put());
            MFCreateSample(sample.put());
            sample->AddBuffer(memory.get());
            buffer.pSample = sample.get();
        }
        DWORD status = 0;
        HRESULT made = transform->ProcessOutput(0, 1, &buffer, &status);
        if (buffer.pEvents) buffer.pEvents->Release();
        if (made == MF_E_TRANSFORM_STREAM_CHANGE) {
            winrt::com_ptr<IMFMediaType> type;
            if (SUCCEEDED(transform->GetOutputAvailableType(0, 0, type.put()))) transform->SetOutputType(0, type.get(), 0);
            return;
        }
        if (FAILED(made) || !buffer.pSample) return;
        if (provides) sample.attach(buffer.pSample);
    }
    winrt::com_ptr<IMFMediaBuffer> contiguous;
    if (FAILED(sample->ConvertToContiguousBuffer(contiguous.put()))) return;
    BYTE* bytes = nullptr;
    DWORD length = 0;
    if (FAILED(contiguous->Lock(&bytes, nullptr, &length))) return;
    Bytes data(bytes, bytes + length);
    contiguous->Unlock();
    LONGLONG time = 0;
    sample->GetSampleTime(&time);
    UINT32 clean = 0;
    sample->GetUINT32(MFSampleExtension_CleanPoint, &clean);

    // SPS and PPS go first as the codec setup; the rest is the picture. An access unit delimiter is left out.
    Unit unit;
    unit.pts = time / 10;
    bool idr = false;
    for (auto [at, size] : units(data)) {
        if (size == 0) continue;
        int type = data[at] & 0x1F;
        if (type == 7) sps.assign(data.begin() + static_cast<ptrdiff_t>(at), data.begin() + static_cast<ptrdiff_t>(at + size));
        else if (type == 8) pps.assign(data.begin() + static_cast<ptrdiff_t>(at), data.begin() + static_cast<ptrdiff_t>(at + size));
        else if (type != 9) {
            if (type == 5) idr = true;
            append(unit.data, data, at, size);
        }
    }
    unit.key = idr || clean;
    if (unit.key && !sps.empty() && !pps.empty()) {
        append(unit.config, sps, 0, sps.size());
        append(unit.config, pps, 0, pps.size());
    }
    if (!unit.data.empty() && encoded) encoded(std::move(unit));
}

} // namespace live
