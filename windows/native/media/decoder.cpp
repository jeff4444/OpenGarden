// A phone's picture decoded on the graphics card: see decoder.h.

#include "decoder.h"
#include "encoder.h"

#include <codecapi.h>
#include <mfapi.h>
#include <mferror.h>

#include <stdexcept>

namespace live {

namespace {

GUID subtypeOf(VideoCodec codec) { return codec == VideoCodec::H264 ? MFVideoFormat_H264 : MFVideoFormat_HEVC; }

/**
 * The decoders registered for [codec], best first. Only synchronous ones: Microsoft's own use the
 * graphics card through DXVA when given the device, and every PC has the H.264 one.
 */
std::vector<winrt::com_ptr<IMFActivate>> decoders(VideoCodec codec) {
    startMediaFoundation();
    MFT_REGISTER_TYPE_INFO in{MFMediaType_Video, subtypeOf(codec)};
    IMFActivate** found = nullptr;
    UINT32 count = 0;
    std::vector<winrt::com_ptr<IMFActivate>> out;
    if (SUCCEEDED(MFTEnumEx(MFT_CATEGORY_VIDEO_DECODER, MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER, &in, nullptr,
                            &found, &count))) {
        for (UINT32 i = 0; i < count; i++) {
            winrt::com_ptr<IMFActivate> one;
            one.attach(found[i]);
            out.push_back(one);
        }
        CoTaskMemFree(found);
    }
    return out;
}

} // namespace

bool VideoDecoder::can(VideoCodec codec) {
    try {
        return !decoders(codec).empty();
    } catch (...) {
        return false;
    }
}

VideoDecoder::VideoDecoder(std::shared_ptr<Gpu> gpu, VideoCodec codec, int width, int height) : gpu(std::move(gpu)) {
    for (auto const& activate : decoders(codec)) {
        if (FAILED(activate->ActivateObject(IID_PPV_ARGS(transform.put())))) continue;
        wchar_t* friendly = nullptr;
        UINT32 length = 0;
        if (SUCCEEDED(activate->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &friendly, &length))) {
            name = friendly;
            CoTaskMemFree(friendly);
        }
        break;
    }
    if (!transform) throw std::runtime_error(codec == VideoCodec::H264 ? "this PC has no H.264 decoder" : "this PC has no H.265 decoder");

    winrt::com_ptr<IMFAttributes> attributes;
    UINT32 aware = 0;
    if (SUCCEEDED(transform->GetAttributes(attributes.put()))) {
        attributes->SetUINT32(MF_LOW_LATENCY, TRUE);
        // Microsoft's decoder takes its low-latency mode as an attribute too (as Chromium sets it):
        // without it, each picture waits for the next to come in before it comes out.
        attributes->SetUINT32(CODECAPI_AVLowLatencyMode, TRUE);
        attributes->GetUINT32(MF_SA_D3D11_AWARE, &aware);
    }
    if (auto api = transform.try_as<ICodecAPI>()) {
        VARIANT on;
        VariantInit(&on);
        on.vt = VT_BOOL;
        on.boolVal = VARIANT_TRUE;
        api->SetValue(&CODECAPI_AVLowLatencyMode, &on);
    }
    // On the graphics card where it can: pictures stay there, for the window.
    if (aware) {
        UINT token = 0;
        if (SUCCEEDED(MFCreateDXGIDeviceManager(&token, manager.put())) && SUCCEEDED(manager->ResetDevice(this->gpu->device.get(), token)) &&
            SUCCEEDED(transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(manager.get())))) {
            onGpu = true;
        } else {
            manager = nullptr;
        }
    }

    winrt::com_ptr<IMFMediaType> input;
    winrt::check_hresult(MFCreateMediaType(input.put()));
    input->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    input->SetGUID(MF_MT_SUBTYPE, subtypeOf(codec));
    input->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (width > 0 && height > 0) MFSetAttributeSize(input.get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    winrt::check_hresult(transform->SetInputType(0, input.get(), 0));
    // H.265's says what it gives only once it has the stream's setup: then, at the first picture.
    outputPending = !chooseOutput();
    transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
}

VideoDecoder::~VideoDecoder() {
    if (transform) {
        transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        transform->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, 0);
    }
    if (auto shutdown = transform.try_as<IMFShutdown>()) shutdown->Shutdown();
}

/** NV12 out, and the picture's size as the decoder now has it. */
bool VideoDecoder::chooseOutput() {
    for (DWORD i = 0;; i++) {
        winrt::com_ptr<IMFMediaType> offered;
        if (FAILED(transform->GetOutputAvailableType(0, i, offered.put()))) return false;
        GUID subtype{};
        if (FAILED(offered->GetGUID(MF_MT_SUBTYPE, &subtype)) || subtype != MFVideoFormat_NV12) continue;
        UINT32 offeredWidth = 0, offeredHeight = 0;
        MFGetAttributeSize(offered.get(), MF_MT_FRAME_SIZE, &offeredWidth, &offeredHeight);
        if (FAILED(transform->SetOutputType(0, offered.get(), 0))) return false;
        UINT32 w = 0, h = 0;
        MFGetAttributeSize(offered.get(), MF_MT_FRAME_SIZE, &w, &h);
        codedWidth = static_cast<int>(w);
        codedHeight = static_cast<int>(h);
        width = codedWidth;
        height = codedHeight;
        MFVideoArea area{};
        if (SUCCEEDED(offered->GetBlob(MF_MT_MINIMUM_DISPLAY_APERTURE, reinterpret_cast<UINT8*>(&area), sizeof(area), nullptr)) && area.Area.cx > 0 &&
            area.Area.cy > 0) {
            width = area.Area.cx;
            height = area.Area.cy;
        }
        UINT32 pitch = 0;
        stride = SUCCEEDED(offered->GetUINT32(MF_MT_DEFAULT_STRIDE, &pitch)) ? static_cast<LONG>(pitch) : codedWidth;
        MFT_OUTPUT_STREAM_INFO info{};
        transform->GetOutputStreamInfo(0, &info);
        providesSamples = (info.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
        sampleSize = info.cbSize;
        upload = nullptr;
        return true;
    }
}

bool VideoDecoder::decode(Bytes const& data, int64_t pts, std::function<void(Picture const&)> const& decoded) {
    if (data.empty()) return true;
    winrt::com_ptr<IMFMediaBuffer> buffer;
    if (FAILED(MFCreateMemoryBuffer(static_cast<DWORD>(data.size()), buffer.put()))) return false;
    BYTE* into = nullptr;
    buffer->Lock(&into, nullptr, nullptr);
    std::memcpy(into, data.data(), data.size());
    buffer->Unlock();
    buffer->SetCurrentLength(static_cast<DWORD>(data.size()));
    winrt::com_ptr<IMFSample> sample;
    if (FAILED(MFCreateSample(sample.put()))) return false;
    sample->AddBuffer(buffer.get());
    sample->SetSampleTime(pts * 10);
    HRESULT given = transform->ProcessInput(0, sample.get(), 0);
    if (given == MF_E_NOTACCEPTING) {
        // Full: what is ready comes out first.
        if (!drain(decoded)) return false;
        given = transform->ProcessInput(0, sample.get(), 0);
    }
    if (FAILED(given)) return false;
    return drain(decoded);
}

bool VideoDecoder::drain(std::function<void(Picture const&)> const& decoded) {
    if (outputPending) {
        if (!chooseOutput()) return true;
        outputPending = false;
    }
    while (true) {
        winrt::com_ptr<IMFSample> ours;
        MFT_OUTPUT_DATA_BUFFER out{};
        if (!providesSamples) {
            winrt::com_ptr<IMFMediaBuffer> buffer;
            if (FAILED(MFCreateSample(ours.put())) || FAILED(MFCreateMemoryBuffer(sampleSize, buffer.put()))) return false;
            ours->AddBuffer(buffer.get());
            out.pSample = ours.get();
        }
        DWORD status = 0;
        HRESULT hr = transform->ProcessOutput(0, 1, &out, &status);
        if (out.pEvents) out.pEvents->Release();
        winrt::com_ptr<IMFSample> given;
        if (providesSamples && out.pSample) given.attach(out.pSample);
        if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return true;
        if (hr == MF_E_TRANSFORM_STREAM_CHANGE || hr == MF_E_TRANSFORM_TYPE_NOT_SET) {
            // The setup said the picture's size: the output is set again.
            if (!chooseOutput()) return false;
            continue;
        }
        if (FAILED(hr)) return false;
        deliver(providesSamples ? given.get() : ours.get(), decoded);
    }
}

void VideoDecoder::deliver(IMFSample* sample, std::function<void(Picture const&)> const& decoded) {
    if (!sample) return;
    LONGLONG time = 0;
    sample->GetSampleTime(&time);
    winrt::com_ptr<IMFMediaBuffer> buffer;
    if (FAILED(sample->GetBufferByIndex(0, buffer.put()))) return;
    Picture picture;
    picture.width = width;
    picture.height = height;
    picture.pts = time / 10;
    if (auto dxgi = buffer.try_as<IMFDXGIBuffer>()) {
        winrt::com_ptr<ID3D11Texture2D> texture;
        if (FAILED(dxgi->GetResource(IID_PPV_ARGS(texture.put())))) return;
        dxgi->GetSubresourceIndex(&picture.subresource);
        picture.texture = texture.get();
        decoded(picture);
        return;
    }
    // Decoded in memory: copied up to a texture of its own.
    if (!upload) {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = static_cast<UINT>(codedWidth);
        desc.Height = static_cast<UINT>(codedHeight);
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_NV12;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        if (FAILED(gpu->device->CreateTexture2D(&desc, nullptr, upload.put()))) return;
    }
    BYTE* bytes = nullptr;
    LONG pitch = stride;
    auto flat = buffer.try_as<IMF2DBuffer>();
    if (flat) {
        if (FAILED(flat->Lock2D(&bytes, &pitch))) return;
    } else if (FAILED(buffer->Lock(&bytes, nullptr, nullptr))) {
        return;
    }
    gpu->context->UpdateSubresource(upload.get(), 0, nullptr, bytes, static_cast<UINT>(pitch), static_cast<UINT>(pitch * codedHeight));
    if (flat) flat->Unlock2D();
    else buffer->Unlock();
    picture.texture = upload.get();
    picture.subresource = 0;
    decoded(picture);
}

void VideoDecoder::flush() {
    if (transform) transform->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
}

} // namespace live
