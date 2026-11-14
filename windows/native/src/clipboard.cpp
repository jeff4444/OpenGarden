// This PC's clipboard, for the shared clipboard. Watching, reading and writing only; which copy goes
// where is decided in the shared core. Same commands and reports as the Mac's pasteboard:
//
//   pasteboard.watch {folder, inbox, max} start reporting copies; their contents are put in files
//                                         under folder, at most max bytes for one copy. Files
//                                         received from other devices are kept under inbox
//   -> pasteboard.copied {sensitive, items: [{kind, mime, name, path}]}
//   pasteboard.write {sensitive, items: [{kind, mime, name, path}]}
//                                         put a copy from another device on the clipboard
//   pasteboard.info {}                    for tests: the clipboard's formats now, never its contents
//
// Windows' conventions, as password managers and clipboard tools use them: a copy marked
// "ExcludeClipboardContentFromMonitorProcessing", "Clipboard Viewer Ignore", or with
// "CanIncludeInClipboardHistory" / "CanUploadToCloudClipboard" set to 0 is a password: it is shared,
// marked sensitive, as the Mac shares what is marked concealed. What the garden puts on the
// clipboard is kept out of Windows' own cloud clipboard (it would hand it on to another PC a
// second time), and a sensitive copy out of clipboard history too.

#include "bridge.h"

#include <shellapi.h>
#include <shlobj.h>
#include <wincodec.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <filesystem>
#include <fstream>
#include <map>

using namespace bridge;
namespace fs = std::filesystem;

namespace {

UINT cfHtml, cfPng, cfJfif, cfGif, cfExclude, cfHistory, cfCloud, cfViewerIgnore, cfGarden, cfDropEffect;

fs::path folder = fs::temp_directory_path() / L"opengarden-out";
fs::path inbox = fs::temp_directory_path() / L"opengarden-inbox";
long long maxBytes = 100LL * 1024 * 1024;
bool watching = false;
bool pending = false;
DWORD lastWritten = 0;
std::atomic<int> copies{0};

/** One thing on the clipboard on its way to the app: its bytes, or the file they are in. */
struct Found {
    std::wstring kind, mime, name;
    std::string data;
    fs::path file;
    bool dib = false; // data is a device-independent bitmap, to be made a PNG
};

bool openClipboard() {
    // Another app may hold it for a moment.
    for (int i = 0; i < 10; i++) {
        if (OpenClipboard(window())) return true;
        Sleep(15);
    }
    return false;
}

std::string bytesOf(UINT format) {
    HANDLE handle = GetClipboardData(format);
    if (!handle) return {};
    void* at = GlobalLock(handle);
    if (!at) return {};
    std::string bytes(static_cast<char const*>(at), GlobalSize(handle));
    GlobalUnlock(handle);
    return bytes;
}

bool dwordIsZero(UINT format) {
    if (!IsClipboardFormatAvailable(format)) return false;
    std::string bytes = bytesOf(format);
    return bytes.size() >= 4 && *reinterpret_cast<DWORD const*>(bytes.data()) == 0;
}

std::wstring lower(std::wstring text) {
    for (auto& c : text) c = towlower(c);
    return text;
}

std::wstring mimeOf(fs::path const& file) {
    static const std::map<std::wstring, std::wstring> known = {
        {L".png", L"image/png"}, {L".jpg", L"image/jpeg"}, {L".jpeg", L"image/jpeg"}, {L".gif", L"image/gif"},
        {L".webp", L"image/webp"}, {L".heic", L"image/heic"}, {L".bmp", L"image/bmp"}, {L".tif", L"image/tiff"},
        {L".tiff", L"image/tiff"}, {L".svg", L"image/svg+xml"}, {L".pdf", L"application/pdf"}, {L".txt", L"text/plain"},
        {L".html", L"text/html"}, {L".htm", L"text/html"}, {L".csv", L"text/csv"}, {L".json", L"application/json"},
        {L".zip", L"application/zip"}, {L".mp4", L"video/mp4"}, {L".mov", L"video/quicktime"}, {L".mp3", L"audio/mpeg"},
        {L".m4a", L"audio/mp4"}, {L".doc", L"application/msword"},
        {L".docx", L"application/vnd.openxmlformats-officedocument.wordprocessingml.document"},
        {L".xlsx", L"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"},
        {L".pptx", L"application/vnd.openxmlformats-officedocument.presentationml.presentation"},
    };
    std::wstring ext = lower(file.extension().wstring());
    auto found = known.find(ext);
    if (found != known.end()) return found->second;
    wchar_t type[128];
    DWORD size = sizeof(type);
    if (!ext.empty() && RegGetValueW(HKEY_CLASSES_ROOT, ext.c_str(), L"Content Type", RRF_RT_REG_SZ, nullptr, type, &size) == ERROR_SUCCESS) return type;
    return L"application/octet-stream";
}

/** Spreadsheet cells, documents and the like put a picture of the text on the clipboard too.
 *  Only treat a copy as an image when there is no real text beside it, or the text is its address. */
bool prefersImage(std::wstring const& text) {
    bool image = IsClipboardFormatAvailable(cfPng) || IsClipboardFormatAvailable(cfJfif) || IsClipboardFormatAvailable(cfGif) ||
                 IsClipboardFormatAvailable(CF_DIB) || IsClipboardFormatAvailable(CF_DIBV5);
    if (!image) return false;
    std::wstring trimmed = text;
    while (!trimmed.empty() && iswspace(trimmed.back())) trimmed.pop_back();
    while (!trimmed.empty() && iswspace(trimmed.front())) trimmed.erase(trimmed.begin());
    if (trimmed.empty()) return true;
    bool oneWord = trimmed.find_first_of(L" \r\n\t") == std::wstring::npos;
    return oneWord && (trimmed.rfind(L"http://", 0) == 0 || trimmed.rfind(L"https://", 0) == 0);
}

/** The HTML of a "HTML Format" copy, from its header's offsets: the whole document, or failing that the fragment. */
std::string htmlOf(std::string const& cf) {
    auto offset = [&](char const* name) -> long long {
        size_t at = cf.find(name);
        if (at == std::string::npos || at > 400) return -1;
        return _atoi64(cf.c_str() + at + strlen(name));
    };
    long long start = offset("StartHTML:"), end = offset("EndHTML:");
    if (start < 0 || end <= start) {
        start = offset("StartFragment:");
        end = offset("EndFragment:");
    }
    if (start < 0 || end <= start || static_cast<size_t>(end) > cf.size()) return {};
    return cf.substr(static_cast<size_t>(start), static_cast<size_t>(end - start));
}

// ---- Images, through Windows Imaging Component ----

winrt::com_ptr<IWICImagingFactory> imaging() {
    winrt::com_ptr<IWICImagingFactory> factory;
    winrt::check_hresult(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(factory.put())));
    return factory;
}

winrt::com_ptr<IWICBitmapFrameDecode> decode(IWICImagingFactory* factory, std::string const& bytes) {
    winrt::com_ptr<IWICStream> stream;
    winrt::check_hresult(factory->CreateStream(stream.put()));
    winrt::check_hresult(stream->InitializeFromMemory(reinterpret_cast<BYTE*>(const_cast<char*>(bytes.data())), static_cast<DWORD>(bytes.size())));
    winrt::com_ptr<IWICBitmapDecoder> decoder;
    winrt::check_hresult(factory->CreateDecoderFromStream(stream.get(), nullptr, WICDecodeMetadataCacheOnDemand, decoder.put()));
    winrt::com_ptr<IWICBitmapFrameDecode> frame;
    winrt::check_hresult(decoder->GetFrame(0, frame.put()));
    return frame;
}

std::string encodePng(IWICImagingFactory* factory, IWICBitmapSource* source) {
    winrt::com_ptr<IStream> memory;
    winrt::check_hresult(CreateStreamOnHGlobal(nullptr, TRUE, memory.put()));
    winrt::com_ptr<IWICBitmapEncoder> encoder;
    winrt::check_hresult(factory->CreateEncoder(GUID_ContainerFormatPng, nullptr, encoder.put()));
    winrt::check_hresult(encoder->Initialize(memory.get(), WICBitmapEncoderNoCache));
    winrt::com_ptr<IWICBitmapFrameEncode> frame;
    winrt::check_hresult(encoder->CreateNewFrame(frame.put(), nullptr));
    winrt::check_hresult(frame->Initialize(nullptr));
    UINT width, height;
    winrt::check_hresult(source->GetSize(&width, &height));
    winrt::check_hresult(frame->SetSize(width, height));
    WICPixelFormatGUID format = GUID_WICPixelFormat32bppBGRA;
    winrt::check_hresult(frame->SetPixelFormat(&format));
    winrt::check_hresult(frame->WriteSource(source, nullptr));
    winrt::check_hresult(frame->Commit());
    winrt::check_hresult(encoder->Commit());
    HGLOBAL global;
    winrt::check_hresult(GetHGlobalFromStream(memory.get(), &global));
    STATSTG stat{};
    winrt::check_hresult(memory->Stat(&stat, STATFLAG_NONAME));
    void* at = GlobalLock(global);
    std::string png(static_cast<char const*>(at), static_cast<size_t>(stat.cbSize.QuadPart));
    GlobalUnlock(global);
    return png;
}

winrt::com_ptr<IWICBitmapSource> converted(IWICImagingFactory* factory, IWICBitmapSource* source, WICPixelFormatGUID const& to) {
    winrt::com_ptr<IWICFormatConverter> converter;
    winrt::check_hresult(factory->CreateFormatConverter(converter.put()));
    winrt::check_hresult(converter->Initialize(source, to, WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom));
    return converter.as<IWICBitmapSource>();
}

/** A clipboard bitmap (CF_DIB or CF_DIBV5) as a PNG. Screenshots and many image editors copy only these. */
std::string dibToPng(std::string const& dib) {
    if (dib.size() < sizeof(BITMAPINFOHEADER)) return {};
    auto const* header = reinterpret_cast<BITMAPINFOHEADER const*>(dib.data());
    size_t colours = header->biClrUsed ? header->biClrUsed : (header->biBitCount <= 8 ? (1u << header->biBitCount) : 0);
    size_t masks = (header->biSize == sizeof(BITMAPINFOHEADER) && header->biCompression == BI_BITFIELDS) ? 12 : 0;
    BITMAPFILEHEADER file{};
    file.bfType = 0x4D42;
    file.bfSize = static_cast<DWORD>(sizeof(file) + dib.size());
    file.bfOffBits = static_cast<DWORD>(sizeof(file) + header->biSize + masks + colours * 4);
    std::string bmp(reinterpret_cast<char const*>(&file), sizeof(file));
    bmp += dib;
    auto factory = imaging();
    auto frame = decode(factory.get(), bmp);
    // A clipboard bitmap's fourth byte is seldom a real alpha: leave it out, so it isn't see-through.
    auto opaque = converted(factory.get(), frame.get(), GUID_WICPixelFormat32bppBGR);
    return encodePng(factory.get(), converted(factory.get(), opaque.get(), GUID_WICPixelFormat32bppBGRA).get());
}

/** An image file's pixels as a CF_DIBV5 bitmap (bottom-up, with alpha), for apps that only paste bitmaps. */
std::string imageToDibV5(std::string const& bytes, std::string* png) {
    auto factory = imaging();
    auto frame = decode(factory.get(), bytes);
    auto pixels = converted(factory.get(), frame.get(), GUID_WICPixelFormat32bppBGRA);
    UINT width, height;
    winrt::check_hresult(pixels->GetSize(&width, &height));
    UINT stride = width * 4;
    std::string rows(static_cast<size_t>(stride) * height, '\0');
    WICRect all{0, 0, static_cast<INT>(width), static_cast<INT>(height)};
    winrt::check_hresult(pixels->CopyPixels(&all, stride, static_cast<UINT>(rows.size()), reinterpret_cast<BYTE*>(rows.data())));
    if (png) *png = encodePng(factory.get(), pixels.get());
    BITMAPV5HEADER header{};
    header.bV5Size = sizeof(header);
    header.bV5Width = static_cast<LONG>(width);
    header.bV5Height = static_cast<LONG>(height);
    header.bV5Planes = 1;
    header.bV5BitCount = 32;
    header.bV5Compression = BI_BITFIELDS;
    header.bV5SizeImage = static_cast<DWORD>(rows.size());
    header.bV5RedMask = 0x00FF0000;
    header.bV5GreenMask = 0x0000FF00;
    header.bV5BlueMask = 0x000000FF;
    header.bV5AlphaMask = 0xFF000000;
    header.bV5CSType = LCS_sRGB;
    header.bV5Intent = LCS_GM_IMAGES;
    std::string dib(reinterpret_cast<char const*>(&header), sizeof(header));
    dib.reserve(sizeof(header) + rows.size());
    for (UINT y = 0; y < height; y++) dib.append(rows, static_cast<size_t>(height - 1 - y) * stride, stride);
    return dib;
}

// ---- Reading ----

/** Background. Puts each item's bytes in a file of the app's and tells the app. */
void report(int copy, std::vector<Found> found, bool sensitive) {
    if (found.empty() || copies.load() != copy) return;
    std::error_code error;
    fs::create_directories(folder, error);
    JsonArray items;
    for (size_t index = 0; index < found.size(); index++) {
        auto& item = found[index];
        fs::path out = folder / (L"out-" + std::to_wstring(GetCurrentProcessId()) + L"-" + std::to_wstring(copy) + L"-" + std::to_wstring(index));
        fs::remove(out, error);
        try {
            if (item.dib) {
                item.data = dibToPng(item.data);
                if (item.data.empty()) return;
            }
            if (!item.file.empty()) {
                // A copied file goes as it is now: if it changes after, that is a new copy.
                if (!CopyFileW(item.file.c_str(), out.c_str(), FALSE)) return;
            } else {
                if (static_cast<long long>(item.data.size()) > maxBytes) return;
                std::ofstream file(out, std::ios::binary);
                file.write(item.data.data(), static_cast<std::streamsize>(item.data.size()));
                if (!file) return;
            }
        } catch (...) {
            return;
        }
        JsonObject described;
        putText(described, L"kind", item.kind);
        putText(described, L"mime", item.mime);
        putText(described, L"name", item.name);
        putText(described, L"path", out.wstring());
        items.Append(described);
        if (copies.load() != copy) return;
    }
    JsonObject said;
    putFlag(said, L"sensitive", sensitive);
    putArray(said, L"items", items);
    say(L"pasteboard.copied", said);
}

/** Main thread. Looks at what was copied, takes what it needs from the clipboard quickly, and
 *  leaves the rest (making a PNG, copying files) to the background. */
void copied() {
    if (!watching || GetClipboardSequenceNumber() == lastWritten) return;
    if (!openClipboard()) return;
    struct Closer {
        ~Closer() { CloseClipboard(); }
    } closer;
    if (IsClipboardFormatAvailable(cfGarden)) return;
    bool sensitive = IsClipboardFormatAvailable(cfExclude) || IsClipboardFormatAvailable(cfViewerIgnore) || dwordIsZero(cfHistory) ||
                     dwordIsZero(cfCloud);
    int copy = ++copies;

    // 1. Files copied in Explorer (or any app that puts file paths on the clipboard).
    if (IsClipboardFormatAvailable(CF_HDROP)) {
        HDROP drop = static_cast<HDROP>(GetClipboardData(CF_HDROP));
        if (drop) {
            std::vector<Found> found;
            long long total = 0;
            UINT count = DragQueryFileW(drop, 0xFFFFFFFF, nullptr, 0);
            for (UINT i = 0; i < count && found.size() < 20; i++) {
                UINT length = DragQueryFileW(drop, i, nullptr, 0);
                std::wstring path(length, L'\0');
                DragQueryFileW(drop, i, path.data(), length + 1);
                std::error_code error;
                if (!fs::is_regular_file(path, error)) continue;
                auto size = static_cast<long long>(fs::file_size(path, error));
                if (error || size <= 0) continue;
                total += size;
                Found item{L"FILE", mimeOf(path), fs::path(path).filename().wstring()};
                item.file = path;
                found.push_back(std::move(item));
            }
            if (!found.empty() && total <= maxBytes) background([copy, found, sensitive] { report(copy, found, sensitive); });
            return;
        }
    }

    std::wstring text;
    if (IsClipboardFormatAvailable(CF_UNICODETEXT)) {
        std::string raw = bytesOf(CF_UNICODETEXT);
        text.assign(reinterpret_cast<wchar_t const*>(raw.data()), raw.size() / sizeof(wchar_t));
        text = text.c_str(); // up to the first null
    }

    // 2. Images (screenshots, "Copy image" in a browser, image editors).
    if (prefersImage(text)) {
        struct Kind {
            UINT format;
            wchar_t const* mime;
            wchar_t const* name;
        };
        for (Kind kind : {Kind{cfPng, L"image/png", L"image.png"}, Kind{cfJfif, L"image/jpeg", L"image.jpg"}, Kind{cfGif, L"image/gif", L"image.gif"}}) {
            if (!IsClipboardFormatAvailable(kind.format)) continue;
            std::string data = bytesOf(kind.format);
            if (data.empty() || static_cast<long long>(data.size()) > maxBytes) continue;
            Found item{L"FILE", kind.mime, kind.name, std::move(data)};
            background([copy, found = std::vector<Found>{std::move(item)}, sensitive] { report(copy, found, sensitive); });
            return;
        }
        UINT format = IsClipboardFormatAvailable(CF_DIB) ? CF_DIB : CF_DIBV5;
        std::string dib = bytesOf(format);
        if (!dib.empty() && static_cast<long long>(dib.size()) <= maxBytes * 2) {
            Found item{L"FILE", L"image/png", L"image.png", std::move(dib)};
            item.dib = true;
            background([copy, found = std::vector<Found>{std::move(item)}, sensitive] { report(copy, found, sensitive); });
            return;
        }
    }

    // 3. Text, with HTML alongside when the app that was copied from gave it.
    if (text.empty()) return;
    std::string utf = utf8(text);
    if (static_cast<long long>(utf.size()) > maxBytes) return;
    std::vector<Found> found;
    found.push_back(Found{L"TEXT", L"text/plain", L"", std::move(utf)});
    if (IsClipboardFormatAvailable(cfHtml)) {
        std::string html = htmlOf(bytesOf(cfHtml));
        if (!html.empty() && html.size() < 2'000'000) found.push_back(Found{L"HTML", L"text/html", L"", std::move(html)});
    }
    background([copy, found, sensitive] { report(copy, found, sensitive); });
}

// ---- Writing ----

std::string readFile(fs::path const& path) {
    std::ifstream file(path, std::ios::binary);
    return std::string(std::istreambuf_iterator<char>(file), std::istreambuf_iterator<char>());
}

HGLOBAL global(void const* data, size_t size) {
    HGLOBAL handle = GlobalAlloc(GMEM_MOVEABLE, size);
    if (!handle) return nullptr;
    void* at = GlobalLock(handle);
    memcpy(at, data, size);
    GlobalUnlock(handle);
    return handle;
}

void put(UINT format, void const* data, size_t size) {
    HGLOBAL handle = global(data, size);
    if (handle && !SetClipboardData(format, handle)) GlobalFree(handle);
}

void putDword(UINT format, DWORD value) { put(format, &value, sizeof(value)); }

/** HTML as Windows wants it on the clipboard: a header saying where the document and the fragment are. */
std::string cfHtmlOf(std::string html) {
    // A whole document keeps only what is inside its body: that is what was copied.
    auto lowered = html;
    for (auto& c : lowered) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
    size_t body = lowered.find("<body");
    if (body != std::string::npos) {
        size_t open = lowered.find('>', body);
        size_t close = lowered.rfind("</body");
        if (open != std::string::npos && close != std::string::npos && close > open) html = html.substr(open + 1, close - open - 1);
    }
    const char* header = "Version:0.9\r\nStartHTML:0000000000\r\nEndHTML:0000000000\r\nStartFragment:0000000000\r\nEndFragment:0000000000\r\n";
    std::string before = "<html><body>\r\n<!--StartFragment-->";
    std::string after = "<!--EndFragment-->\r\n</body></html>";
    size_t startHtml = strlen(header);
    size_t startFragment = startHtml + before.size();
    size_t endFragment = startFragment + html.size();
    size_t endHtml = endFragment + after.size();
    char filled[160];
    snprintf(filled, sizeof(filled), "Version:0.9\r\nStartHTML:%010zu\r\nEndHTML:%010zu\r\nStartFragment:%010zu\r\nEndFragment:%010zu\r\n", startHtml, endHtml,
             startFragment, endFragment);
    return std::string(filled) + before + html + after;
}

std::wstring safeName(std::wstring name) {
    for (auto& c : name) {
        if (wcschr(L"\\/:*?\"<>|", c) || c < 32) c = L'_';
    }
    while (!name.empty() && (name.back() == L'.' || name.back() == L' ')) name.pop_back();
    if (name.empty() || name == L"." || name == L"..") name = L"clipboard";
    return name;
}

/** Keeps the last few received sets of files, so something pasted a while ago still opens. */
void tidy(fs::path const& keeping) {
    std::error_code error;
    std::vector<fs::path> all;
    for (auto const& entry : fs::directory_iterator(inbox, error)) all.push_back(entry.path());
    std::sort(all.begin(), all.end(), [](auto const& a, auto const& b) { return a.filename().wstring() > b.filename().wstring(); });
    for (size_t i = 5; i < all.size(); i++) {
        if (all[i] != keeping) fs::remove_all(all[i], error);
    }
}

bool write(JsonArray const& items, bool sensitive) {
    struct Item {
        std::wstring kind, mime, name;
        fs::path path;
    };
    std::vector<Item> all;
    for (auto const& value : items) {
        auto item = value.GetObject();
        all.push_back(Item{text(item, L"kind"), text(item, L"mime"), text(item, L"name"), text(item, L"path")});
    }
    if (all.empty()) return false;

    // What goes on the clipboard, made ready before it is opened: it is held as briefly as possible.
    std::wstring plain;
    std::string html, png, dib;
    std::vector<fs::path> files;
    if (all[0].kind == L"TEXT") {
        plain = wide(readFile(all[0].path));
        for (auto const& item : all) {
            if (item.kind == L"HTML") html = cfHtmlOf(readFile(item.path));
        }
    } else {
        std::vector<Item> received;
        for (auto const& item : all) {
            if (item.kind == L"FILE") received.push_back(item);
        }
        if (received.empty()) return false;
        // A single still image is pasted as an image, like a screenshot would be.
        if (received.size() == 1 && received[0].mime.rfind(L"image/", 0) == 0 && received[0].mime != L"image/gif") {
            try {
                std::string bytes = readFile(received[0].path);
                dib = imageToDibV5(bytes, received[0].mime == L"image/png" ? nullptr : &png);
                if (received[0].mime == L"image/png") png = std::move(bytes);
            } catch (...) {
                dib.clear(); // Windows can't read this kind of image: paste it as a file.
            }
        }
        if (dib.empty()) {
            // Anything else is pasted as files, as if copied in Explorer. They are put somewhere that
            // lasts, under their own names, so pasting still works after the app has quit.
            auto now = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::system_clock::now().time_since_epoch()).count();
            fs::path batch = inbox / std::to_wstring(now);
            std::error_code error;
            for (size_t index = 0; index < received.size(); index++) {
                fs::path home = batch / std::to_wstring(index);
                fs::create_directories(home, error);
                fs::path to = home / safeName(fs::path(received[index].name).filename().wstring());
                if (!CopyFileW(received[index].path.c_str(), to.c_str(), FALSE)) return false;
                files.push_back(to);
            }
            tidy(batch);
        }
    }

    if (!openClipboard()) return false;
    EmptyClipboard();
    if (!plain.empty() || all[0].kind == L"TEXT") put(CF_UNICODETEXT, plain.c_str(), (plain.size() + 1) * sizeof(wchar_t));
    if (!html.empty()) put(cfHtml, html.c_str(), html.size() + 1);
    if (!dib.empty()) put(CF_DIBV5, dib.data(), dib.size());
    if (!png.empty()) put(cfPng, png.data(), png.size());
    if (!files.empty()) {
        std::wstring list;
        for (auto const& file : files) list += file.wstring() + L'\0';
        list += L'\0';
        std::string drop(sizeof(DROPFILES), '\0');
        auto* header = reinterpret_cast<DROPFILES*>(drop.data());
        header->pFiles = sizeof(DROPFILES);
        header->fWide = TRUE;
        drop.append(reinterpret_cast<char const*>(list.data()), list.size() * sizeof(wchar_t));
        put(CF_HDROP, drop.data(), drop.size());
        putDword(cfDropEffect, DROPEFFECT_COPY);
    }
    put(cfGarden, "1", 1);
    putDword(cfCloud, 0);
    if (sensitive) {
        putDword(cfHistory, 0);
        put(cfExclude, "", 1);
    }
    CloseClipboard();
    // Step past the change just made, so it is not reported as a copy.
    lastWritten = GetClipboardSequenceNumber();
    return true;
}

} // namespace

void registerClipboard() {
    cfHtml = RegisterClipboardFormatW(L"HTML Format");
    cfPng = RegisterClipboardFormatW(L"PNG");
    cfJfif = RegisterClipboardFormatW(L"JFIF");
    cfGif = RegisterClipboardFormatW(L"GIF");
    cfExclude = RegisterClipboardFormatW(L"ExcludeClipboardContentFromMonitorProcessing");
    cfHistory = RegisterClipboardFormatW(L"CanIncludeInClipboardHistory");
    cfCloud = RegisterClipboardFormatW(L"CanUploadToCloudClipboard");
    cfViewerIgnore = RegisterClipboardFormatW(L"Clipboard Viewer Ignore");
    cfGarden = RegisterClipboardFormatW(L"dev.opengarden.remote");
    cfDropEffect = RegisterClipboardFormatW(CFSTR_PREFERREDDROPEFFECT);

    on(L"pasteboard.watch", [](JsonObject const& ask, Answer const& answer) {
        if (ask.HasKey(L"folder")) folder = text(ask, L"folder");
        if (ask.HasKey(L"inbox")) inbox = text(ask, L"inbox");
        if (ask.HasKey(L"max")) maxBytes = static_cast<long long>(number(ask, L"max"));
        if (!watching) {
            watching = true;
            // Windows says when the clipboard changes. Some apps fill it in several steps; give them a moment.
            onMessage(WM_CLIPBOARDUPDATE, [](WPARAM, LPARAM) {
                if (pending) return;
                pending = true;
                after(60, [] {
                    pending = false;
                    copied();
                });
            });
            AddClipboardFormatListener(window());
        }
        answer(JsonObject());
    });
    on(L"pasteboard.write", [](JsonObject const& ask, Answer const& answer) {
        JsonArray items = ask.HasKey(L"items") ? ask.GetNamedArray(L"items") : JsonArray();
        JsonObject o;
        putFlag(o, L"ok", write(items, flag(ask, L"sensitive")));
        answer(o);
    });
    on(L"pasteboard.info", [](JsonObject const&, Answer const& answer) {
        JsonObject o;
        JsonArray formats;
        if (openClipboard()) {
            for (UINT format = EnumClipboardFormats(0); format; format = EnumClipboardFormats(format)) {
                wchar_t name[256];
                if (GetClipboardFormatNameW(format, name, 256) > 0) formats.Append(JsonValue::CreateStringValue(name));
                else formats.Append(JsonValue::CreateStringValue(std::to_wstring(format)));
            }
            CloseClipboard();
        }
        putNumber(o, L"count", GetClipboardSequenceNumber());
        putArray(o, L"types", formats);
        answer(o);
    });
    atExit([] {
        if (watching) RemoveClipboardFormatListener(window());
    });
}
