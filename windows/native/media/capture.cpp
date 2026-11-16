// This PC's screen as pictures: see capture.h.

#include "capture.h"

#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>

#include <winrt/Windows.Graphics.DirectX.h>

namespace live {

using namespace winrt::Windows::Graphics::Capture;
using winrt::Windows::Graphics::DirectX::DirectXPixelFormat;

GraphicsCaptureItem displayItem(HMONITOR monitor) {
    auto factory = winrt::get_activation_factory<GraphicsCaptureItem, IGraphicsCaptureItemInterop>();
    GraphicsCaptureItem item{nullptr};
    winrt::check_hresult(factory->CreateForMonitor(monitor, winrt::guid_of<GraphicsCaptureItem>(), winrt::put_abi(item)));
    return item;
}

Capture::Capture(std::shared_ptr<Gpu> gpu, GraphicsCaptureItem const& item, std::function<void(Picture const&)> picture, std::function<void()> closed)
    : gpu(std::move(gpu)), item(item), picture(std::move(picture)), closed(std::move(closed)) {
    poolSize = item.Size();
    // Free-threaded: pictures arrive on a thread of the pool's own, not one with a message loop.
    pool = Direct3D11CaptureFramePool::CreateFreeThreaded(this->gpu->runtime, DirectXPixelFormat::B8G8R8A8UIntNormalized, 2, poolSize);
    arrivedToken = pool.FrameArrived(winrt::auto_revoke, [this](auto const&, auto const&) { arrived(); });
    closedToken = this->item.Closed(winrt::auto_revoke, [this](auto const&, auto const&) {
        if (!stopped && this->closed) this->closed();
    });
    session = pool.CreateCaptureSession(item);
    try {
        session.IsCursorCaptureEnabled(true);
    } catch (...) {
    }
}

Capture::~Capture() { stop(); }

void Capture::start() { session.StartCapture(); }

void Capture::stop() {
    if (stopped.exchange(true)) return;
    std::lock_guard<std::mutex> held(lock);
    arrivedToken.revoke();
    closedToken.revoke();
    try {
        session.Close();
    } catch (...) {
    }
    try {
        pool.Close();
    } catch (...) {
    }
}

void Capture::arrived() {
    std::lock_guard<std::mutex> held(lock);
    if (stopped) return;
    auto frame = pool.TryGetNextFrame();
    if (!frame) return;
    auto size = frame.ContentSize();
    auto access = frame.Surface().as<::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
    winrt::com_ptr<ID3D11Texture2D> texture;
    if (SUCCEEDED(access->GetInterface(IID_PPV_ARGS(texture.put())))) {
        D3D11_TEXTURE2D_DESC description{};
        texture->GetDesc(&description);
        Picture made;
        made.texture = texture.get();
        made.width = std::min<int>(size.Width, static_cast<int>(description.Width));
        made.height = std::min<int>(size.Height, static_cast<int>(description.Height));
        // A TimeSpan is in 100-nanosecond ticks.
        made.pts = frame.SystemRelativeTime().count() / 10;
        if (made.width > 0 && made.height > 0 && picture) picture(made);
    }
    frame.Close();
    // A window that grew or shrank: the pool's buffers are made again at its size, for the next one.
    if (size.Width != poolSize.Width || size.Height != poolSize.Height) {
        poolSize = size;
        pool.Recreate(gpu->runtime, DirectXPixelFormat::B8G8R8A8UIntNormalized, 2, size);
    }
}

} // namespace live
