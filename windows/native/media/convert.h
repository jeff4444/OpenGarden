// A captured picture (BGRA, any size) made into what the encoder takes (NV12, the session's size)
// by the graphics card's own video processor: scaled to fit, on black where the shape differs (a
// window that changed shape), in BT.709's studio range, as phones' decoders expect.

#pragma once

#include "gpu.h"

#include <map>
#include <vector>

namespace live {

class Converter {
public:
    /** [width] and [height] are the encoder's, both even. */
    Converter(std::shared_ptr<Gpu> gpu, int width, int height);

    /**
     * [source]'s first [contentWidth] by [contentHeight] pixels, fitted into the next of a ring of
     * NV12 textures, which stays as it is until the ring comes round to it again.
     */
    winrt::com_ptr<ID3D11Texture2D> convert(ID3D11Texture2D* source, int contentWidth, int contentHeight);

    int width() const { return outWidth; }
    int height() const { return outHeight; }

private:
    void prepare(int inWidth, int inHeight);

    std::shared_ptr<Gpu> gpu;
    int outWidth;
    int outHeight;
    int inWidth = 0;
    int inHeight = 0;
    winrt::com_ptr<ID3D11VideoDevice> video;
    winrt::com_ptr<ID3D11VideoContext> videoContext;
    winrt::com_ptr<ID3D11VideoProcessorEnumerator> enumerator;
    winrt::com_ptr<ID3D11VideoProcessor> processor;
    std::vector<winrt::com_ptr<ID3D11Texture2D>> ring;
    std::vector<winrt::com_ptr<ID3D11VideoProcessorOutputView>> outputs;
    std::map<ID3D11Texture2D*, winrt::com_ptr<ID3D11VideoProcessorInputView>> inputs;
    size_t next = 0;
};

} // namespace live
