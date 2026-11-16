// Small pictures of a watched session: see preview.h.

#include "preview.h"
#include "sound.h"

#include <shlwapi.h>
#include <wincodec.h>

#include <algorithm>

namespace live {

namespace {

std::string base64(uint8_t const* data, size_t size) {
    static char const letters[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve((size + 2) / 3 * 4);
    for (size_t i = 0; i < size; i += 3) {
        uint32_t n = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < size) n |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < size) n |= data[i + 2];
        out += letters[(n >> 18) & 63];
        out += letters[(n >> 12) & 63];
        out += i + 1 < size ? letters[(n >> 6) & 63] : '=';
        out += i + 2 < size ? letters[n & 63] : '=';
    }
    return out;
}

} // namespace

Previewer::Previewer(std::shared_ptr<Gpu> gpu, int everyMs, std::function<void(std::string const& jpeg)> sent)
    : gpu(std::move(gpu)), everyMs(everyMs), sent(std::move(sent)) {
    videoDevice = this->gpu->device.as<ID3D11VideoDevice>();
    videoContext = this->gpu->context.as<ID3D11VideoContext>();
}

void Previewer::format(int rotation, bool mirrored) {
    this->rotation = ((rotation % 360) + 360) % 360;
    this->mirrored = mirrored;
}

void Previewer::offer(VideoDecoder::Picture const& picture) {
    int64_t now = nowMicroseconds();
    if (lastAt && now - lastAt < static_cast<int64_t>(everyMs) * 1000) return;
    lastAt = now;
    std::string jpeg;
    if (encode(picture, jpeg)) sent(jpeg);
}

/** The picture turned upright and made small by the video processor, read back, and made a JPEG by WIC. */
bool Previewer::encode(VideoDecoder::Picture const& picture, std::string& out) {
    int w = picture.width, h = picture.height;
    int uw = (rotation == 90 || rotation == 270) ? h : w;
    int uh = (rotation == 90 || rotation == 270) ? w : h;
    double fit = std::min(1.0, 640.0 / std::max(uw, uh));
    int ow = std::max(2, static_cast<int>(uw * fit) & ~1), oh = std::max(2, static_cast<int>(uh * fit) & ~1);
    D3D11_TEXTURE2D_DESC from{};
    picture.texture->GetDesc(&from);
    if (!processor || madeFor[0] != static_cast<int>(from.Width) || madeFor[1] != static_cast<int>(from.Height) || madeFor[2] != ow || madeFor[3] != oh) {
        processor = nullptr;
        enumerator = nullptr;
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
        content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        content.InputWidth = from.Width;
        content.InputHeight = from.Height;
        content.OutputWidth = static_cast<UINT>(ow);
        content.OutputHeight = static_cast<UINT>(oh);
        content.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        if (FAILED(videoDevice->CreateVideoProcessorEnumerator(&content, enumerator.put())) ||
            FAILED(videoDevice->CreateVideoProcessor(enumerator.get(), 0, processor.put()))) {
            return false;
        }
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE in{};
        in.YCbCr_Matrix = 1;
        in.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        videoContext->VideoProcessorSetStreamColorSpace(processor.get(), 0, &in);
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE outSpace{};
        outSpace.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
        videoContext->VideoProcessorSetOutputColorSpace(processor.get(), &outSpace);
        videoContext->VideoProcessorSetStreamFrameFormat(processor.get(), 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.get(), 0, FALSE);
        // A copy of the decoder's picture the processor may read (its own texture array may not be),
        // the target it draws in, and where it is read back.
        D3D11_TEXTURE2D_DESC desc = from;
        desc.ArraySize = 1;
        desc.MipLevels = 1;
        desc.MiscFlags = 0;
        desc.CPUAccessFlags = 0;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = from.BindFlags & (D3D11_BIND_DECODER | D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET);
        if (!desc.BindFlags) desc.BindFlags = D3D11_BIND_DECODER;
        input = nullptr;
        if (FAILED(gpu->device->CreateTexture2D(&desc, nullptr, input.put()))) return false;
        D3D11_TEXTURE2D_DESC drawn{};
        drawn.Width = static_cast<UINT>(ow);
        drawn.Height = static_cast<UINT>(oh);
        drawn.MipLevels = 1;
        drawn.ArraySize = 1;
        drawn.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        drawn.SampleDesc.Count = 1;
        drawn.Usage = D3D11_USAGE_DEFAULT;
        drawn.BindFlags = D3D11_BIND_RENDER_TARGET;
        target = nullptr;
        if (FAILED(gpu->device->CreateTexture2D(&drawn, nullptr, target.put()))) return false;
        drawn.Usage = D3D11_USAGE_STAGING;
        drawn.BindFlags = 0;
        drawn.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        staging = nullptr;
        if (FAILED(gpu->device->CreateTexture2D(&drawn, nullptr, staging.put()))) return false;
        madeFor[0] = static_cast<int>(from.Width);
        madeFor[1] = static_cast<int>(from.Height);
        madeFor[2] = ow;
        madeFor[3] = oh;
    }
    gpu->context->CopySubresourceRegion(input.get(), 0, 0, 0, 0, picture.texture, picture.subresource, nullptr);
    D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inView{};
    inView.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
    winrt::com_ptr<ID3D11VideoProcessorInputView> inputView;
    if (FAILED(videoDevice->CreateVideoProcessorInputView(input.get(), enumerator.get(), &inView, inputView.put()))) return false;
    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outView{};
    outView.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    winrt::com_ptr<ID3D11VideoProcessorOutputView> outputView;
    if (FAILED(videoDevice->CreateVideoProcessorOutputView(target.get(), enumerator.get(), &outView, outputView.put()))) return false;
    RECT source{0, 0, w, h};
    RECT dest{0, 0, ow, oh};
    videoContext->VideoProcessorSetStreamSourceRect(processor.get(), 0, TRUE, &source);
    videoContext->VideoProcessorSetStreamDestRect(processor.get(), 0, TRUE, &dest);
    videoContext->VideoProcessorSetOutputTargetRect(processor.get(), TRUE, &dest);
    videoContext->VideoProcessorSetStreamRotation(processor.get(), 0, rotation != 0, static_cast<D3D11_VIDEO_PROCESSOR_ROTATION>(rotation / 90));
    if (auto mirroring = videoContext.try_as<ID3D11VideoContext1>()) mirroring->VideoProcessorSetStreamMirror(processor.get(), 0, mirrored, TRUE, FALSE);
    D3D11_VIDEO_PROCESSOR_STREAM stream{};
    stream.Enable = TRUE;
    stream.pInputSurface = inputView.get();
    if (FAILED(videoContext->VideoProcessorBlt(processor.get(), outputView.get(), 0, 1, &stream))) return false;
    gpu->context->CopyResource(staging.get(), target.get());
    D3D11_MAPPED_SUBRESOURCE mapped{};
    if (FAILED(gpu->context->Map(staging.get(), 0, D3D11_MAP_READ, 0, &mapped))) return false;
    bool done = false;
    try {
        auto wic = winrt::create_instance<IWICImagingFactory>(CLSID_WICImagingFactory);
        winrt::com_ptr<IStream> memory;
        memory.attach(SHCreateMemStream(nullptr, 0));
        winrt::com_ptr<IWICBitmapEncoder> encoder;
        winrt::check_hresult(wic->CreateEncoder(GUID_ContainerFormatJpeg, nullptr, encoder.put()));
        winrt::check_hresult(encoder->Initialize(memory.get(), WICBitmapEncoderNoCache));
        winrt::com_ptr<IWICBitmapFrameEncode> frame;
        winrt::com_ptr<IPropertyBag2> options;
        winrt::check_hresult(encoder->CreateNewFrame(frame.put(), options.put()));
        PROPBAG2 quality{};
        quality.pstrName = const_cast<LPOLESTR>(L"ImageQuality");
        VARIANT value;
        VariantInit(&value);
        value.vt = VT_R4;
        value.fltVal = 0.6f;
        options->Write(1, &quality, &value);
        winrt::check_hresult(frame->Initialize(options.get()));
        winrt::check_hresult(frame->SetSize(static_cast<UINT>(ow), static_cast<UINT>(oh)));
        WICPixelFormatGUID format = GUID_WICPixelFormat32bppBGRA;
        winrt::check_hresult(frame->SetPixelFormat(&format));
        if (format == GUID_WICPixelFormat32bppBGRA) {
            winrt::check_hresult(frame->WritePixels(static_cast<UINT>(oh), mapped.RowPitch, mapped.RowPitch * static_cast<UINT>(oh), static_cast<BYTE*>(mapped.pData)));
        } else {
            // It wants another layout (24-bit, say): converted from a bitmap of ours.
            winrt::com_ptr<IWICBitmap> bitmap;
            winrt::check_hresult(wic->CreateBitmapFromMemory(static_cast<UINT>(ow), static_cast<UINT>(oh), GUID_WICPixelFormat32bppBGRA, mapped.RowPitch,
                                                             mapped.RowPitch * static_cast<UINT>(oh), static_cast<BYTE*>(mapped.pData), bitmap.put()));
            winrt::check_hresult(frame->WriteSource(bitmap.get(), nullptr));
        }
        winrt::check_hresult(frame->Commit());
        winrt::check_hresult(encoder->Commit());
        STATSTG stat{};
        memory->Stat(&stat, STATFLAG_NONAME);
        std::vector<uint8_t> bytes(static_cast<size_t>(stat.cbSize.QuadPart));
        LARGE_INTEGER zero{};
        memory->Seek(zero, STREAM_SEEK_SET, nullptr);
        ULONG got = 0;
        memory->Read(bytes.data(), static_cast<ULONG>(bytes.size()), &got);
        out = base64(bytes.data(), got);
        done = got > 0;
    } catch (...) {
    }
    gpu->context->Unmap(staging.get(), 0);
    return done;
}

} // namespace live
