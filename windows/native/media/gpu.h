// The graphics device a session's picture lives on, from capture to encoder: one Direct3D 11
// device, safe for several threads (capture's, the encoder's), with the video interfaces the
// colour conversion needs, and its Windows Runtime face for Windows.Graphics.Capture.

#pragma once

#include "../src/bridge.h"

#include <d3d11_4.h>
#include <dxgi1_6.h>

#include <memory>

#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>

namespace live {

struct Gpu {
    winrt::com_ptr<ID3D11Device> device;
    winrt::com_ptr<ID3D11DeviceContext> context;
    winrt::Windows::Graphics::DirectX::Direct3D11::IDirect3DDevice runtime{nullptr};
    /** The adapter it is on, to pick the encoder that runs there. */
    LUID adapter{};
    std::wstring adapterName;

    /** The default hardware adapter's device; throws when there is none. */
    static std::shared_ptr<Gpu> make();
};

} // namespace live
