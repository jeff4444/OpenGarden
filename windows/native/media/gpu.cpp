// The session's graphics device: see gpu.h.

#include "gpu.h"

#include <windows.graphics.directx.direct3d11.interop.h>

#include <stdexcept>

namespace live {

std::shared_ptr<Gpu> Gpu::make() {
    auto gpu = std::make_shared<Gpu>();
    D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_1};
    // BGRA for Windows.Graphics.Capture's frames, video support for the colour conversion.
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
    HRESULT made = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags, levels, ARRAYSIZE(levels), D3D11_SDK_VERSION,
                                     gpu->device.put(), nullptr, gpu->context.put());
    if (FAILED(made)) throw std::runtime_error("no graphics device");
    // Capture's thread and the encoder's both use it.
    if (auto multithread = gpu->device.try_as<ID3D10Multithread>()) multithread->SetMultithreadProtected(TRUE);
    auto dxgi = gpu->device.as<IDXGIDevice>();
    winrt::com_ptr<IDXGIAdapter> adapter;
    if (SUCCEEDED(dxgi->GetAdapter(adapter.put()))) {
        DXGI_ADAPTER_DESC description{};
        if (SUCCEEDED(adapter->GetDesc(&description))) {
            gpu->adapter = description.AdapterLuid;
            gpu->adapterName = description.Description;
        }
    }
    winrt::com_ptr<::IInspectable> inspectable;
    winrt::check_hresult(CreateDirect3D11DeviceFromDXGIDevice(dxgi.get(), inspectable.put()));
    gpu->runtime = inspectable.as<winrt::Windows::Graphics::DirectX::Direct3D11::IDirect3DDevice>();
    return gpu;
}

} // namespace live
