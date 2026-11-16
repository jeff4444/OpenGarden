// BGRA to NV12 on the graphics card: see convert.h.

#include "convert.h"

#include <stdexcept>

namespace live {

namespace {

/** Enough that a texture the encoder still reads is never drawn over. */
constexpr size_t RING = 8;

} // namespace

Converter::Converter(std::shared_ptr<Gpu> gpu, int width, int height) : gpu(std::move(gpu)), outWidth(width & ~1), outHeight(height & ~1) {
    video = this->gpu->device.as<ID3D11VideoDevice>();
    videoContext = this->gpu->context.as<ID3D11VideoContext>();
    for (size_t i = 0; i < RING; i++) {
        D3D11_TEXTURE2D_DESC description{};
        description.Width = static_cast<UINT>(outWidth);
        description.Height = static_cast<UINT>(outHeight);
        description.MipLevels = 1;
        description.ArraySize = 1;
        description.Format = DXGI_FORMAT_NV12;
        description.SampleDesc.Count = 1;
        description.Usage = D3D11_USAGE_DEFAULT;
        description.BindFlags = D3D11_BIND_RENDER_TARGET;
        winrt::com_ptr<ID3D11Texture2D> texture;
        winrt::check_hresult(this->gpu->device->CreateTexture2D(&description, nullptr, texture.put()));
        ring.push_back(texture);
    }
}

void Converter::prepare(int width, int height) {
    if (processor && width == inWidth && height == inHeight) return;
    inWidth = width;
    inHeight = height;
    inputs.clear();
    outputs.clear();
    D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
    content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    content.InputWidth = static_cast<UINT>(width);
    content.InputHeight = static_cast<UINT>(height);
    content.OutputWidth = static_cast<UINT>(outWidth);
    content.OutputHeight = static_cast<UINT>(outHeight);
    content.InputFrameRate = {60, 1};
    content.OutputFrameRate = {60, 1};
    content.Usage = D3D11_VIDEO_USAGE_OPTIMAL_SPEED;
    enumerator = nullptr;
    processor = nullptr;
    winrt::check_hresult(video->CreateVideoProcessorEnumerator(&content, enumerator.put()));
    UINT support = 0;
    if (FAILED(enumerator->CheckVideoProcessorFormat(DXGI_FORMAT_NV12, &support)) || !(support & D3D11_VIDEO_PROCESSOR_FORMAT_SUPPORT_OUTPUT)) {
        throw std::runtime_error("the graphics card can't make NV12");
    }
    winrt::check_hresult(video->CreateVideoProcessor(enumerator.get(), 0, processor.put()));
    for (auto const& texture : ring) {
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC view{};
        view.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        winrt::com_ptr<ID3D11VideoProcessorOutputView> output;
        winrt::check_hresult(video->CreateVideoProcessorOutputView(texture.get(), enumerator.get(), &view, output.put()));
        outputs.push_back(output);
    }
    // RGB as the screen has it, in; BT.709 studio range, out.
    if (auto context1 = videoContext.try_as<ID3D11VideoContext1>()) {
        context1->VideoProcessorSetStreamColorSpace1(processor.get(), 0, DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709);
        context1->VideoProcessorSetOutputColorSpace1(processor.get(), DXGI_COLOR_SPACE_YCBCR_STUDIO_G22_LEFT_P709);
    } else {
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE in{};
        in.RGB_Range = 0;
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE out{};
        out.YCbCr_Matrix = 1;
        out.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        videoContext->VideoProcessorSetStreamColorSpace(processor.get(), 0, &in);
        videoContext->VideoProcessorSetOutputColorSpace(processor.get(), &out);
    }
    // Black around a picture of another shape: Y 16, Cb and Cr 128, as the studio range has it.
    D3D11_VIDEO_COLOR black{};
    black.YCbCr = {16.0f / 255, 128.0f / 255, 128.0f / 255, 1.0f};
    videoContext->VideoProcessorSetOutputBackgroundColor(processor.get(), TRUE, &black);
    videoContext->VideoProcessorSetStreamFrameFormat(processor.get(), 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
    videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.get(), 0, FALSE);
}

winrt::com_ptr<ID3D11Texture2D> Converter::convert(ID3D11Texture2D* source, int contentWidth, int contentHeight) {
    D3D11_TEXTURE2D_DESC description{};
    source->GetDesc(&description);
    prepare(static_cast<int>(description.Width), static_cast<int>(description.Height));

    auto found = inputs.find(source);
    if (found == inputs.end()) {
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC view{};
        view.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        winrt::com_ptr<ID3D11VideoProcessorInputView> input;
        winrt::check_hresult(video->CreateVideoProcessorInputView(source, enumerator.get(), &view, input.put()));
        // Capture reuses a few textures; a window that changed size brings new ones.
        if (inputs.size() > 8) inputs.clear();
        found = inputs.emplace(source, input).first;
    }

    // The content, fitted inside the picture and centred.
    RECT sourceRect{0, 0, contentWidth, contentHeight};
    double scale = std::min(static_cast<double>(outWidth) / contentWidth, static_cast<double>(outHeight) / contentHeight);
    int drawnWidth = std::max(2, static_cast<int>(contentWidth * scale)) & ~1;
    int drawnHeight = std::max(2, static_cast<int>(contentHeight * scale)) & ~1;
    int left = ((outWidth - drawnWidth) / 2) & ~1;
    int top = ((outHeight - drawnHeight) / 2) & ~1;
    RECT target{left, top, left + drawnWidth, top + drawnHeight};
    videoContext->VideoProcessorSetStreamSourceRect(processor.get(), 0, TRUE, &sourceRect);
    videoContext->VideoProcessorSetStreamDestRect(processor.get(), 0, TRUE, &target);

    size_t at = next;
    next = (next + 1) % ring.size();
    D3D11_VIDEO_PROCESSOR_STREAM stream{};
    stream.Enable = TRUE;
    stream.pInputSurface = found->second.get();
    winrt::check_hresult(videoContext->VideoProcessorBlt(processor.get(), outputs[at].get(), 0, 1, &stream));
    return ring[at];
}

} // namespace live
