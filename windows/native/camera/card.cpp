// OpenGarden Camera's still card: see card.h. Drawn by Direct2D on a WIC bitmap, in memory (the
// camera runs inside a service, with no screen), then made NV12.

#include "card.h"

#include <d2d1.h>
#include <dwrite.h>
#include <wincodec.h>
#include <winrt/base.h>

#include <algorithm>
#include <cmath>
#include <string>

namespace camera {

namespace {

D2D1_COLOR_F srgb(float r, float g, float b, float a = 1.0f) { return D2D1::ColorF(r, g, b, a); }

uint8_t clampByte(double value) { return static_cast<uint8_t>(std::clamp(std::lround(value), 0L, 255L)); }

} // namespace

std::vector<uint8_t> card(int width, int height) {
    try {
        auto wic = winrt::create_instance<IWICImagingFactory>(CLSID_WICImagingFactory);
        winrt::com_ptr<IWICBitmap> bitmap;
        winrt::check_hresult(wic->CreateBitmap(static_cast<UINT>(width), static_cast<UINT>(height), GUID_WICPixelFormat32bppPBGRA, WICBitmapCacheOnDemand,
                                               bitmap.put()));
        winrt::com_ptr<ID2D1Factory> d2d;
        winrt::check_hresult(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, d2d.put()));
        auto props = D2D1::RenderTargetProperties(D2D1_RENDER_TARGET_TYPE_SOFTWARE, D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_PREMULTIPLIED),
                                                  96, 96);
        winrt::com_ptr<ID2D1RenderTarget> target;
        winrt::check_hresult(d2d->CreateWicBitmapRenderTarget(bitmap.get(), props, target.put()));
        winrt::com_ptr<IDWriteFactory> writer;
        winrt::check_hresult(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory), reinterpret_cast<IUnknown**>(writer.put())));

        float w = static_cast<float>(width), h = static_cast<float>(height), unit = h / 720.0f;
        target->BeginDraw();
        // OpenGarden's green, deeper at the foot.
        D2D1_GRADIENT_STOP stops[] = {{0.0f, srgb(0.10f, 0.50f, 0.27f)}, {1.0f, srgb(0.06f, 0.30f, 0.16f)}};
        winrt::com_ptr<ID2D1GradientStopCollection> collection;
        target->CreateGradientStopCollection(stops, 2, collection.put());
        winrt::com_ptr<ID2D1LinearGradientBrush> ground;
        target->CreateLinearGradientBrush(D2D1::LinearGradientBrushProperties(D2D1::Point2F(0, 0), D2D1::Point2F(0, h)), collection.get(), ground.put());
        target->FillRectangle(D2D1::RectF(0, 0, w, h), ground.get());

        // The mark: three dots joined, a triangle on its base, above the middle.
        float cx = w / 2, cy = h * 0.40f, size = 120 * unit;
        D2D1_POINT_2F top = D2D1::Point2F(cx, cy - size * 0.42f);
        D2D1_POINT_2F left = D2D1::Point2F(cx - size * 0.42f, cy + size * 0.36f);
        D2D1_POINT_2F right = D2D1::Point2F(cx + size * 0.42f, cy + size * 0.36f);
        winrt::com_ptr<ID2D1SolidColorBrush> white;
        target->CreateSolidColorBrush(srgb(1, 1, 1, 0.95f), white.put());
        winrt::com_ptr<ID2D1StrokeStyle> round;
        d2d->CreateStrokeStyle(D2D1::StrokeStyleProperties(D2D1_CAP_STYLE_ROUND, D2D1_CAP_STYLE_ROUND, D2D1_CAP_STYLE_ROUND, D2D1_LINE_JOIN_ROUND), nullptr, 0,
                               round.put());
        target->DrawLine(top, left, white.get(), 10 * unit, round.get());
        target->DrawLine(left, right, white.get(), 10 * unit, round.get());
        target->DrawLine(right, top, white.get(), 10 * unit, round.get());
        white->SetOpacity(1.0f);
        for (auto dot : {top, left, right}) target->FillEllipse(D2D1::Ellipse(dot, 17 * unit, 17 * unit), white.get());

        // The words: what it is, and what to do.
        auto line = [&](std::wstring const& text, float points, DWRITE_FONT_WEIGHT weight, float baselineFraction, float opacity) {
            winrt::com_ptr<IDWriteTextFormat> format;
            if (FAILED(writer->CreateTextFormat(L"Segoe UI", nullptr, weight, DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, points, L"en-us",
                                                format.put()))) {
                return;
            }
            format->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
            format->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);
            float baseline = h * baselineFraction;
            white->SetOpacity(opacity);
            target->DrawTextW(text.c_str(), static_cast<UINT32>(text.size()), format.get(), D2D1::RectF(0, baseline - points * 1.05f, w, baseline + points * 0.4f),
                              white.get());
        };
        line(L"OpenGarden Camera", 44 * unit, DWRITE_FONT_WEIGHT_SEMI_BOLD, 0.64f, 1.0f);
        line(L"Choose a phone in OpenGarden’s tray panel to use its camera here.", 24 * unit, DWRITE_FONT_WEIGHT_NORMAL, 0.71f, 0.85f);
        winrt::check_hresult(target->EndDraw());

        // NV12, BT.709 video range, as the camera says it gives.
        WICRect all{0, 0, width, height};
        winrt::com_ptr<IWICBitmapLock> lock;
        winrt::check_hresult(bitmap->Lock(&all, WICBitmapLockRead, lock.put()));
        UINT stride = 0, bufferSize = 0;
        BYTE* pixels = nullptr;
        lock->GetStride(&stride);
        lock->GetDataPointer(&bufferSize, &pixels);
        std::vector<uint8_t> out(static_cast<size_t>(width) * height * 3 / 2);
        uint8_t* luma = out.data();
        uint8_t* chroma = out.data() + static_cast<size_t>(width) * height;
        auto rgbAt = [&](int x, int y, double& r, double& g, double& b) {
            BYTE const* p = pixels + static_cast<size_t>(y) * stride + static_cast<size_t>(x) * 4;
            b = p[0] / 255.0;
            g = p[1] / 255.0;
            r = p[2] / 255.0;
        };
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double r, g, b;
                rgbAt(x, y, r, g, b);
                luma[static_cast<size_t>(y) * width + x] = clampByte(16 + 219 * (0.2126 * r + 0.7152 * g + 0.0722 * b));
            }
        }
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                double r = 0, g = 0, b = 0;
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        double pr, pg, pb;
                        rgbAt(std::min(x + dx, width - 1), std::min(y + dy, height - 1), pr, pg, pb);
                        r += pr / 4;
                        g += pg / 4;
                        b += pb / 4;
                    }
                }
                double yy = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                size_t at = static_cast<size_t>(y / 2) * width + x;
                chroma[at] = clampByte(128 + 224 * (b - yy) / 1.8556);
                chroma[at + 1] = clampByte(128 + 224 * (r - yy) / 1.5748);
            }
        }
        return out;
    } catch (...) {
        return {};
    }
}

} // namespace camera
