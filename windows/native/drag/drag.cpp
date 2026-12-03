/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

/*
 * Dragging files out of OpenGarden's window into Explorer (or onto the desktop) when they are on
 * another device: virtual files. Explorer is shown their names and sizes while they are dragged;
 * where they are dropped it asks for each one's bytes, on a thread of its own and with its own
 * copy progress, and this hands them over as the app fetches them. A library the app (Java) loads
 * into itself, since a drag must start on the thread that owns the window the pointer is in
 * (windows/src/.../WindowsDragOut.kt):
 *
 *   og_drag_set_fetcher(fn)                    who fetches: fn(token, index) once one is wanted,
 *                                              and fn(token, -1) once the drag is over
 *   og_drag_begin(token, count, names, sizes)  starts dragging these from where the pointer is
 *   og_drag_done(token, index, ok, path)       that one is here now, at path (or couldn't be)
 *
 * How: the window under the pointer (the app's) gets a message of ours, through a window
 * procedure put in front of its own, so the drag starts on its thread (Java's toolkit thread, an
 * OLE apartment already), with SHDoDragDrop for the system's drag picture. The data object says
 * it can be used asynchronously, so Explorer copies after the drop without holding the drag up.
 * Each file's stream is made on a thread of the multithreaded apartment: Explorer's reads then
 * arrive on COM's own threads, and one that waits for a file still on its way never holds up the
 * window. The app's own windows are never handed the files: while the drag is under way, a window
 * of this process under the pointer is refused them (the app also stops its windows taking drops
 * for that time; WindowsDragOut.kt).
 */

#include <windows.h>
#include <ole2.h>
#include <shlobj.h>
#include <shlwapi.h>
#include <shobjidl.h>

#include <atomic>
#include <condition_variable>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "shlwapi.lib")
#pragma comment(lib, "user32.lib")
#pragma comment(lib, "uuid.lib")

typedef void(__cdecl *OGFetch)(int token, int index);

namespace {

OGFetch fetcher = nullptr;
const UINT WM_OG_DRAG = WM_APP + 0x4f47;

/** Drags of ours whose loop is running: the button is still held, or the drop is being made. */
std::atomic<int> looping{0};

/**
 * Whether one of our drags is under way with the pointer over a window of this app. Explorer
 * (or the desktop) asks for the bytes with the pointer over itself, or, asynchronously, once the
 * loop is over; only the app's own window asks while over itself.
 */
bool overOwnWindow() {
    if (looping.load() <= 0) return false;
    POINT at;
    if (!GetCursorPos(&at)) return false;
    HWND window = WindowFromPoint(at);
    if (!window) return false;
    DWORD process = 0;
    GetWindowThreadProcessId(GetAncestor(window, GA_ROOT), &process);
    return process == GetCurrentProcessId();
}

/** One file being fetched for a drag: where it will be, and whether it is there yet. */
struct Item {
    std::wstring name;
    long long size = -1;
    std::mutex lock;
    std::condition_variable changed;
    bool asked = false;
    bool settled = false;
    bool ok = false;
    std::wstring path;
};

/** One drag: its files, by token. */
struct Drag {
    int token = 0;
    std::vector<std::shared_ptr<Item>> items;
};

std::mutex dragsLock;
std::map<int, std::shared_ptr<Drag>> drags;
std::map<HWND, WNDPROC> before;

/** Asks the app for [item] once, then waits until it is here (or never will be). */
bool await(int token, int index, const std::shared_ptr<Item> &item) {
    bool ask = false;
    {
        std::lock_guard<std::mutex> hold(item->lock);
        if (!item->asked) {
            item->asked = true;
            ask = true;
        }
    }
    if (ask) {
        if (fetcher) fetcher(token, index);
        else {
            std::lock_guard<std::mutex> hold(item->lock);
            item->settled = true;
        }
    }
    std::unique_lock<std::mutex> hold(item->lock);
    item->changed.wait(hold, [&] { return item->settled; });
    return item->ok;
}

/** A file's bytes for Explorer: waits for the fetch, then reads the file the app put in place. */
class ItemStream : public IStream {
    std::atomic<ULONG> refs{1};
    int token;
    int index;
    std::shared_ptr<Item> item;
    HANDLE file = INVALID_HANDLE_VALUE;

    HRESULT open() {
        if (file != INVALID_HANDLE_VALUE) return S_OK;
        if (!await(token, index, item)) return E_FAIL;
        file = CreateFileW(item->path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING, FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
        return file == INVALID_HANDLE_VALUE ? HRESULT_FROM_WIN32(GetLastError()) : S_OK;
    }

public:
    ItemStream(int token, int index, std::shared_ptr<Item> item) : token(token), index(index), item(std::move(item)) {}
    virtual ~ItemStream() {
        if (file != INVALID_HANDLE_VALUE) CloseHandle(file);
    }

    STDMETHODIMP QueryInterface(REFIID riid, void **out) override {
        if (riid == IID_IUnknown || riid == IID_IStream || riid == IID_ISequentialStream) {
            *out = static_cast<IStream *>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++refs; }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG left = --refs;
        if (left == 0) delete this;
        return left;
    }

    STDMETHODIMP Read(void *into, ULONG wanted, ULONG *got) override {
        HRESULT opened = open();
        if (FAILED(opened)) return opened;
        DWORD read = 0;
        if (!ReadFile(file, into, wanted, &read, nullptr)) return HRESULT_FROM_WIN32(GetLastError());
        if (got) *got = read;
        return read < wanted ? S_FALSE : S_OK;
    }
    STDMETHODIMP Write(const void *, ULONG, ULONG *) override { return STG_E_ACCESSDENIED; }
    STDMETHODIMP Seek(LARGE_INTEGER move, DWORD origin, ULARGE_INTEGER *now) override {
        HRESULT opened = open();
        if (FAILED(opened)) return opened;
        LARGE_INTEGER at;
        if (!SetFilePointerEx(file, move, &at, origin)) return HRESULT_FROM_WIN32(GetLastError());
        if (now) now->QuadPart = at.QuadPart;
        return S_OK;
    }
    STDMETHODIMP SetSize(ULARGE_INTEGER) override { return E_NOTIMPL; }
    STDMETHODIMP CopyTo(IStream *, ULARGE_INTEGER, ULARGE_INTEGER *, ULARGE_INTEGER *) override { return E_NOTIMPL; }
    STDMETHODIMP Commit(DWORD) override { return S_OK; }
    STDMETHODIMP Revert() override { return E_NOTIMPL; }
    STDMETHODIMP LockRegion(ULARGE_INTEGER, ULARGE_INTEGER, DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP UnlockRegion(ULARGE_INTEGER, ULARGE_INTEGER, DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP Stat(STATSTG *stat, DWORD) override {
        HRESULT opened = open();
        if (FAILED(opened)) return opened;
        ZeroMemory(stat, sizeof(*stat));
        stat->type = STGTY_STREAM;
        LARGE_INTEGER size;
        if (GetFileSizeEx(file, &size)) stat->cbSize.QuadPart = size.QuadPart;
        stat->grfMode = STGM_READ;
        return S_OK;
    }
    STDMETHODIMP Clone(IStream **) override { return E_NOTIMPL; }
};

/**
 * The multithreaded apartment's thread: streams are made here, so that what Explorer asks of
 * them is answered on COM's own threads and never waits on the window's.
 */
class Apartment {
    std::thread thread;
    std::mutex lock;
    std::condition_variable wake;
    struct Job {
        int token;
        int index;
        std::shared_ptr<Item> item;
        IStream *marshalled = nullptr;
        bool done = false;
    };
    std::vector<Job *> jobs;

public:
    Apartment() {
        thread = std::thread([this] {
            CoInitializeEx(nullptr, COINIT_MULTITHREADED);
            for (;;) {
                Job *job;
                {
                    std::unique_lock<std::mutex> hold(lock);
                    wake.wait(hold, [this] { return !jobs.empty(); });
                    job = jobs.front();
                    jobs.erase(jobs.begin());
                }
                auto *stream = new ItemStream(job->token, job->index, job->item);
                CoMarshalInterThreadInterfaceInStream(IID_IStream, stream, &job->marshalled);
                stream->Release();
                {
                    std::lock_guard<std::mutex> hold(lock);
                    job->done = true;
                }
                wake.notify_all();
            }
        });
        thread.detach();
    }

    /** A stream for [item], usable from the calling apartment, living in the multithreaded one. */
    IStream *make(int token, int index, std::shared_ptr<Item> item) {
        Job job{token, index, std::move(item)};
        {
            std::lock_guard<std::mutex> hold(lock);
            jobs.push_back(&job);
        }
        wake.notify_all();
        std::unique_lock<std::mutex> hold(lock);
        wake.wait(hold, [&] { return job.done; });
        hold.unlock();
        IStream *stream = nullptr;
        if (job.marshalled) CoGetInterfaceAndReleaseStream(job.marshalled, IID_IStream, reinterpret_cast<void **>(&stream));
        return stream;
    }
};

Apartment &apartment() {
    static Apartment one;
    return one;
}

/** What the drag carries: the files' names and sizes, their bytes, and what the shell adds. */
class Data : public IDataObject, public IDataObjectAsyncCapability {
    std::atomic<ULONG> refs{1};
    std::shared_ptr<Drag> drag;
    CLIPFORMAT descriptor = static_cast<CLIPFORMAT>(RegisterClipboardFormatW(CFSTR_FILEDESCRIPTORW));
    CLIPFORMAT contents = static_cast<CLIPFORMAT>(RegisterClipboardFormatW(CFSTR_FILECONTENTS));
    CLIPFORMAT effect = static_cast<CLIPFORMAT>(RegisterClipboardFormatW(CFSTR_PREFERREDDROPEFFECT));
    /** What the shell set on it (its drag picture and such), handed back when asked. */
    std::vector<std::pair<FORMATETC, STGMEDIUM>> extra;
    BOOL async = TRUE;
    BOOL inOperation = FALSE;

    HGLOBAL descriptors() const {
        size_t bytes = sizeof(FILEGROUPDESCRIPTORW) + (drag->items.size() - 1) * sizeof(FILEDESCRIPTORW);
        HGLOBAL global = GlobalAlloc(GHND, bytes);
        auto *group = static_cast<FILEGROUPDESCRIPTORW *>(GlobalLock(global));
        group->cItems = static_cast<UINT>(drag->items.size());
        for (size_t i = 0; i < drag->items.size(); i++) {
            FILEDESCRIPTORW &file = group->fgd[i];
            file.dwFlags = FD_PROGRESSUI | FD_UNICODE;
            long long size = drag->items[i]->size;
            if (size > 0) {
                file.dwFlags |= FD_FILESIZE;
                file.nFileSizeHigh = static_cast<DWORD>(size >> 32);
                file.nFileSizeLow = static_cast<DWORD>(size & 0xFFFFFFFF);
            }
            lstrcpynW(file.cFileName, drag->items[i]->name.c_str(), MAX_PATH);
        }
        GlobalUnlock(global);
        return global;
    }

public:
    explicit Data(std::shared_ptr<Drag> drag) : drag(std::move(drag)) {}
    virtual ~Data() {
        for (auto &held : extra) ReleaseStgMedium(&held.second);
    }

    STDMETHODIMP QueryInterface(REFIID riid, void **out) override {
        if (riid == IID_IUnknown || riid == IID_IDataObject) *out = static_cast<IDataObject *>(this);
        else if (riid == IID_IDataObjectAsyncCapability) *out = static_cast<IDataObjectAsyncCapability *>(this);
        else {
            *out = nullptr;
            return E_NOINTERFACE;
        }
        AddRef();
        return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return ++refs; }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG left = --refs;
        if (left == 0) delete this;
        return left;
    }

    STDMETHODIMP GetData(FORMATETC *format, STGMEDIUM *medium) override {
        ZeroMemory(medium, sizeof(*medium));
        // Never to the app itself: let go over its own window, Java's drop handling would take
        // the files into %TEMP%, fetching every byte from the other device (finding 18).
        if ((format->cfFormat == descriptor || format->cfFormat == contents) && overOwnWindow()) return DV_E_FORMATETC;
        if (format->cfFormat == descriptor && (format->tymed & TYMED_HGLOBAL)) {
            medium->tymed = TYMED_HGLOBAL;
            medium->hGlobal = descriptors();
            return S_OK;
        }
        if (format->cfFormat == contents && (format->tymed & TYMED_ISTREAM)) {
            LONG index = format->lindex;
            if (index < 0 || index >= static_cast<LONG>(drag->items.size())) return DV_E_LINDEX;
            IStream *stream = apartment().make(drag->token, index, drag->items[index]);
            if (!stream) return E_OUTOFMEMORY;
            medium->tymed = TYMED_ISTREAM;
            medium->pstm = stream;
            return S_OK;
        }
        if (format->cfFormat == effect && (format->tymed & TYMED_HGLOBAL)) {
            HGLOBAL global = GlobalAlloc(GHND, sizeof(DWORD));
            *static_cast<DWORD *>(GlobalLock(global)) = DROPEFFECT_COPY;
            GlobalUnlock(global);
            medium->tymed = TYMED_HGLOBAL;
            medium->hGlobal = global;
            return S_OK;
        }
        for (auto &held : extra) {
            if (held.first.cfFormat == format->cfFormat && (held.first.tymed & format->tymed) && held.first.lindex == format->lindex) {
                medium->tymed = held.second.tymed;
                if (held.second.tymed == TYMED_HGLOBAL) {
                    medium->hGlobal = static_cast<HGLOBAL>(OleDuplicateData(held.second.hGlobal, format->cfFormat, 0));
                    return medium->hGlobal ? S_OK : E_OUTOFMEMORY;
                }
                if (held.second.tymed == TYMED_ISTREAM) {
                    medium->pstm = held.second.pstm;
                    medium->pstm->AddRef();
                    return S_OK;
                }
                if (held.second.tymed == TYMED_GDI) {
                    medium->hBitmap = static_cast<HBITMAP>(OleDuplicateData(held.second.hBitmap, CF_BITMAP, 0));
                    return medium->hBitmap ? S_OK : E_OUTOFMEMORY;
                }
                return DV_E_TYMED;
            }
        }
        return DV_E_FORMATETC;
    }
    STDMETHODIMP GetDataHere(FORMATETC *, STGMEDIUM *) override { return E_NOTIMPL; }
    STDMETHODIMP QueryGetData(FORMATETC *format) override {
        if (format->cfFormat == descriptor || format->cfFormat == contents || format->cfFormat == effect) return S_OK;
        for (auto &held : extra)
            if (held.first.cfFormat == format->cfFormat) return S_OK;
        return DV_E_FORMATETC;
    }
    STDMETHODIMP GetCanonicalFormatEtc(FORMATETC *, FORMATETC *out) override {
        out->ptd = nullptr;
        return E_NOTIMPL;
    }
    STDMETHODIMP SetData(FORMATETC *format, STGMEDIUM *medium, BOOL release) override {
        // The shell keeps its drag picture and drop words here; anything else isn't ours to take.
        if (medium->tymed != TYMED_HGLOBAL && medium->tymed != TYMED_ISTREAM && medium->tymed != TYMED_GDI) return E_NOTIMPL;
        for (auto it = extra.begin(); it != extra.end(); ++it) {
            if (it->first.cfFormat == format->cfFormat) {
                ReleaseStgMedium(&it->second);
                extra.erase(it);
                break;
            }
        }
        STGMEDIUM kept = *medium;
        if (!release) {
            if (medium->tymed == TYMED_HGLOBAL) kept.hGlobal = static_cast<HGLOBAL>(OleDuplicateData(medium->hGlobal, format->cfFormat, 0));
            else if (medium->tymed == TYMED_ISTREAM) medium->pstm->AddRef();
            else kept.hBitmap = static_cast<HBITMAP>(OleDuplicateData(medium->hBitmap, CF_BITMAP, 0));
            kept.pUnkForRelease = nullptr;
        }
        extra.emplace_back(*format, kept);
        return S_OK;
    }
    STDMETHODIMP EnumFormatEtc(DWORD direction, IEnumFORMATETC **out) override {
        if (direction != DATADIR_GET) return E_NOTIMPL;
        std::vector<FORMATETC> formats = {
            {descriptor, nullptr, DVASPECT_CONTENT, -1, TYMED_HGLOBAL},
            {contents, nullptr, DVASPECT_CONTENT, -1, TYMED_ISTREAM},
            {effect, nullptr, DVASPECT_CONTENT, -1, TYMED_HGLOBAL},
        };
        for (auto &held : extra) formats.push_back(held.first);
        return SHCreateStdEnumFmtEtc(static_cast<UINT>(formats.size()), formats.data(), out);
    }
    STDMETHODIMP DAdvise(FORMATETC *, DWORD, IAdviseSink *, DWORD *) override { return OLE_E_ADVISENOTSUPPORTED; }
    STDMETHODIMP DUnadvise(DWORD) override { return OLE_E_ADVISENOTSUPPORTED; }
    STDMETHODIMP EnumDAdvise(IEnumSTATDATA **) override { return OLE_E_ADVISENOTSUPPORTED; }

    // Asynchronous: Explorer takes the files after the drop, on a thread of its own.
    STDMETHODIMP SetAsyncMode(BOOL on) override {
        async = on;
        return S_OK;
    }
    STDMETHODIMP GetAsyncMode(BOOL *on) override {
        *on = async;
        return S_OK;
    }
    STDMETHODIMP StartOperation(IBindCtx *) override {
        inOperation = TRUE;
        return S_OK;
    }
    STDMETHODIMP InOperation(BOOL *on) override {
        *on = inOperation;
        return S_OK;
    }
    STDMETHODIMP EndOperation(HRESULT, IBindCtx *, DWORD) override {
        inOperation = FALSE;
        return S_OK;
    }
};

/** Runs the drag on the window's own thread, when the message of ours reaches it. */
LRESULT CALLBACK windowProcedure(HWND window, UINT message, WPARAM wParam, LPARAM lParam) {
    WNDPROC previous;
    {
        std::lock_guard<std::mutex> hold(dragsLock);
        previous = before[window];
    }
    if (message == WM_OG_DRAG) {
        std::shared_ptr<Drag> drag;
        {
            std::lock_guard<std::mutex> hold(dragsLock);
            auto found = drags.find(static_cast<int>(wParam));
            if (found != drags.end()) drag = found->second;
        }
        // Only while the button is still held: a press that ended already is no drag.
        if (drag && (GetAsyncKeyState(GetSystemMetrics(SM_SWAPBUTTON) ? VK_RBUTTON : VK_LBUTTON) & 0x8000)) {
            auto *data = new Data(drag);
            DWORD done = DROPEFFECT_NONE;
            ++looping;
            SHDoDragDrop(window, data, nullptr, DROPEFFECT_COPY, &done);
            --looping;
            data->Release();
        }
        // Let go (or never begun): the app's window may take drops again. Explorer may still be
        // asking for the files' bytes, which go on as before.
        if (fetcher) fetcher(static_cast<int>(wParam), -1);
        return 0;
    }
    return CallWindowProcW(previous, window, message, wParam, lParam);
}

/** The app's top window the pointer is over (or the one in front, if it's the app's). */
HWND appWindowUnderPointer() {
    POINT at;
    GetCursorPos(&at);
    HWND window = WindowFromPoint(at);
    if (window) window = GetAncestor(window, GA_ROOT);
    DWORD process = 0;
    if (window) GetWindowThreadProcessId(window, &process);
    if (process != GetCurrentProcessId()) {
        window = GetForegroundWindow();
        process = 0;
        if (window) GetWindowThreadProcessId(window, &process);
        if (process != GetCurrentProcessId()) return nullptr;
    }
    return window;
}

}  // namespace

extern "C" {

__declspec(dllexport) void __cdecl og_drag_set_fetcher(OGFetch fn) { fetcher = fn; }

/** Starts dragging [count] files named [names] (UTF-16), [sizes] bytes each (0 when not known). 1 if asked. */
__declspec(dllexport) int __cdecl og_drag_begin(int token, int count, const wchar_t **names, const long long *sizes) {
    if (count <= 0) return 0;
    HWND window = appWindowUnderPointer();
    if (!window) return 0;
    auto drag = std::make_shared<Drag>();
    drag->token = token;
    for (int i = 0; i < count; i++) {
        auto item = std::make_shared<Item>();
        item->name = names[i] ? names[i] : L"File";
        item->size = sizes ? sizes[i] : 0;
        drag->items.push_back(item);
    }
    {
        std::lock_guard<std::mutex> hold(dragsLock);
        drags[token] = drag;
        if (before.find(window) == before.end()) {
            before[window] = reinterpret_cast<WNDPROC>(SetWindowLongPtrW(window, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(windowProcedure)));
        }
    }
    return PostMessageW(window, WM_OG_DRAG, static_cast<WPARAM>(token), 0) ? 1 : 0;
}

/** That file of that drag is here now, at [path] (UTF-16), or [ok] is 0: it couldn't be fetched. */
__declspec(dllexport) void __cdecl og_drag_done(int token, int index, int ok, const wchar_t *path) {
    std::shared_ptr<Item> item;
    {
        std::lock_guard<std::mutex> hold(dragsLock);
        auto found = drags.find(token);
        if (found == drags.end() || index < 0 || index >= static_cast<int>(found->second->items.size())) return;
        item = found->second->items[index];
    }
    {
        std::lock_guard<std::mutex> hold(item->lock);
        item->ok = ok != 0 && path != nullptr;
        if (path) item->path = path;
        item->settled = true;
    }
    item->changed.notify_all();
}

}  // extern "C"
