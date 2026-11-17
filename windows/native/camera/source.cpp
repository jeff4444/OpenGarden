// OpenGarden Camera's media source: see source.h.

#include "source.h"
#include "card.h"

#include <cfgmgr32.h>
#include <devpkey.h>
#include <mferror.h>
#include <sddl.h>

#include <algorithm>
#include <cstring>
#include <vector>

namespace camera {

std::atomic<long> objects{0};

namespace {

/** PINNAME_VIDEO_CAPTURE: what kind of stream it is, for the Frame Server. */
constexpr GUID VIDEO_CAPTURE = {0xFB6C4281, 0x0353, 0x11D1, {0x90, 0x5F, 0x00, 0x00, 0xC0, 0xCC, 0x16, 0xBA}};

/** Half a second without a picture from Media, and the card shows instead. */
constexpr ULONGLONG STILL_AFTER_MS = 500;
constexpr ULONGLONG FRAME_MS = 1000 / FPS;

HRESULT notFound() { return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND); }

winrt::com_ptr<IMFMediaType> nv12(int width, int height) {
    winrt::com_ptr<IMFMediaType> type;
    if (FAILED(MFCreateMediaType(type.put()))) return nullptr;
    type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    type->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12);
    MFSetAttributeSize(type.get(), MF_MT_FRAME_SIZE, static_cast<UINT32>(width), static_cast<UINT32>(height));
    MFSetAttributeRatio(type.get(), MF_MT_FRAME_RATE, FPS, 1);
    MFSetAttributeRatio(type.get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
    type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE);
    type->SetUINT32(MF_MT_DEFAULT_STRIDE, static_cast<UINT32>(width));
    type->SetUINT32(MF_MT_SAMPLE_SIZE, static_cast<UINT32>(width * height * 3 / 2));
    type->SetUINT32(MF_MT_AVG_BITRATE, static_cast<UINT32>(width * height * 12 * FPS));
    type->SetUINT32(MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709);
    type->SetUINT32(MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235);
    return type;
}

/** Copies an NV12 picture into another of a different size, nearest pixel (only if a picture ever comes at the wrong size). */
void scale(uint8_t const* from, int fw, int fh, uint8_t* to, LONG pitch, int tw, int th) {
    // In size_t throughout: a row or column number times a size never overflows.
    size_t const w = static_cast<size_t>(fw), h = static_cast<size_t>(fh), twide = static_cast<size_t>(tw), thigh = static_cast<size_t>(th);
    for (size_t y = 0; y < thigh; y++) {
        uint8_t const* row = from + (y * h / thigh) * w;
        for (size_t x = 0; x < twide; x++) to[y * pitch + x] = row[x * w / twide];
    }
    uint8_t const* fromUv = from + w * h;
    uint8_t* toUv = to + static_cast<size_t>(pitch) * thigh;
    for (size_t y = 0; y < thigh / 2; y++) {
        uint8_t const* row = fromUv + (y * (h / 2) / (thigh / 2)) * w;
        for (size_t x = 0; x < twide / 2; x++) {
            size_t sx = x * (w / 2) / (twide / 2);
            toUv[static_cast<size_t>(y) * pitch + 2 * x] = row[2 * sx];
            toUv[static_cast<size_t>(y) * pitch + 2 * x + 1] = row[2 * sx + 1];
        }
    }
}

/** Copies a tightly packed NV12 picture into a buffer with [pitch], or scales it there if its size differs. */
void place(uint8_t const* from, int fw, int fh, uint8_t* to, LONG pitch, int tw, int th) {
    if (fw != tw || fh != th) {
        scale(from, fw, fh, to, pitch, tw, th);
        return;
    }
    for (int y = 0; y < th; y++) std::memcpy(to + static_cast<size_t>(y) * pitch, from + static_cast<size_t>(y) * tw, static_cast<size_t>(tw));
    uint8_t const* fromUv = from + static_cast<size_t>(tw) * th;
    uint8_t* toUv = to + static_cast<size_t>(pitch) * th;
    for (int y = 0; y < th / 2; y++) std::memcpy(toUv + static_cast<size_t>(y) * pitch, fromUv + static_cast<size_t>(y) * tw, static_cast<size_t>(tw));
}

} // namespace

// ---- Whose camera it is ---------------------------------------------------------------------------

namespace {

/** A line in Windows' Application log, for whoever looks into why the camera shows its card. Never anything private. */
void note(std::wstring const& what, WORD type = EVENTLOG_WARNING_TYPE) {
    HANDLE log = RegisterEventSourceW(nullptr, L"OpenGarden Camera");
    if (!log) return;
    wchar_t const* lines[] = {what.c_str()};
    ReportEventW(log, type, 0, 1, nullptr, 1, 0, lines, nullptr);
    DeregisterEventSource(log);
}

/**
 * Where the device's security descriptor is kept: Windows' documented key first, then the one
 * Windows' camera service writes for a virtual camera made for one person (seen on Windows 11
 * 26100, where the documented one is empty).
 */
constexpr DEVPROPKEY DEVICE_SECURITY_KEYS[] = {
    {{0xa45c254e, 0xdf1c, 0x4efd, {0x80, 0x20, 0x67, 0xd1, 0x46, 0xa8, 0x50, 0xe0}}, 25}, // DEVPKEY_Device_Security
    {{0x8c439ff0, 0x9cf7, 0x43cd, {0x96, 0x1e, 0x92, 0x99, 0xa4, 0xc6, 0xc1, 0x57}}, 100},
};

/** DEVPKEY_Device_InstanceId (devpkey.h declares it; written here, so nothing more is linked). */
constexpr DEVPROPKEY DEVICE_INSTANCE_ID = {{0x78c34fc8, 0x104a, 0x4aca, {0x9e, 0xa4, 0x52, 0x4d, 0x52, 0x99, 0x6e, 0x57}}, 256};

/** The one person a security descriptor lets in (whatever else it lets in), or empty if none or more than one. */
std::wstring personIn(PSECURITY_DESCRIPTOR descriptor) {
    BOOL present = FALSE, defaulted = FALSE;
    PACL dacl = nullptr;
    if (!IsValidSecurityDescriptor(descriptor) || !GetSecurityDescriptorDacl(descriptor, &present, &dacl, &defaulted) || !present || !dacl) return L"";
    std::wstring found;
    for (DWORD i = 0; i < dacl->AceCount; i++) {
        ACE_HEADER* ace = nullptr;
        if (!GetAce(dacl, i, reinterpret_cast<void**>(&ace)) || ace->AceType != ACCESS_ALLOWED_ACE_TYPE) continue;
        PSID sid = &reinterpret_cast<ACCESS_ALLOWED_ACE*>(ace)->SidStart;
        wchar_t* text = nullptr;
        if (!IsValidSid(sid) || !ConvertSidToStringSidW(sid, &text)) continue;
        std::wstring one = text;
        LocalFree(text);
        if (!personSid(one) || one == found) continue;
        if (!found.empty()) return L""; // two people: not one person's camera
        found = one;
    }
    return found;
}

/**
 * The person whose camera this is: from the device the Frame Server made this source for (its
 * symbolic link, in [given]), the security descriptor Windows' camera service put on it when that
 * person's Media made the virtual camera for them alone. Nobody but Windows sets it, so another
 * person can't make their camera claim to be this one's. Empty, with a line in the log, if it
 * can't be told.
 */
std::wstring ownerOf(IMFAttributes* given) {
    wchar_t* link = nullptr;
    UINT32 length = 0;
    if (!given || FAILED(given->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, &link, &length)) || !link) {
        UINT32 count = 0;
        if (given) given->GetCount(&count);
        note(L"OpenGarden Camera: the Frame Server gave no symbolic link (" + std::to_wstring(count) + L" attributes), so whose camera this is can't be told; it shows its card.");
        return L"";
    }
    std::wstring symbolic(link, length);
    CoTaskMemFree(link);
    DEVPROPTYPE type = 0;
    wchar_t instance[512];
    ULONG size = sizeof(instance);
    if (CM_Get_Device_Interface_PropertyW(symbolic.c_str(), &DEVICE_INSTANCE_ID, &type, reinterpret_cast<PBYTE>(instance), &size, 0) != CR_SUCCESS ||
        type != DEVPROP_TYPE_STRING) {
        note(L"OpenGarden Camera: its device couldn't be found from its symbolic link; it shows its card.");
        return L"";
    }
    DEVINST device = 0;
    if (CM_Locate_DevNodeW(&device, instance, CM_LOCATE_DEVNODE_NORMAL) != CR_SUCCESS) {
        note(L"OpenGarden Camera: its device isn't there; it shows its card.");
        return L"";
    }
    for (auto const& key : DEVICE_SECURITY_KEYS) {
        ULONG need = 0;
        if (CM_Get_DevNode_PropertyW(device, &key, &type, nullptr, &need, 0) != CR_BUFFER_SMALL || need == 0 || need > 64 * 1024) continue;
        std::vector<BYTE> buffer(need);
        if (CM_Get_DevNode_PropertyW(device, &key, &type, buffer.data(), &need, 0) != CR_SUCCESS || type != DEVPROP_TYPE_SECURITY_DESCRIPTOR) continue;
        std::wstring person = personIn(buffer.data());
        if (!person.empty()) return person;
    }
    note(L"OpenGarden Camera: its device's security names no one person, so whose camera this is can't be told; it shows its card.");
    return L"";
}

} // namespace

// ---- The meeting place ---------------------------------------------------------------------------

void Meeting::open(IMFAttributes* given) {
    if (section) return;
    // A test (in its own process, under a name of its own) is the person running it; otherwise the
    // camera's device says whose it is.
    auto test = testName();
    std::wstring owner = test.empty() ? ownerOf(given) : processSid();
    if (!personSid(owner)) return;
    PSECURITY_DESCRIPTOR descriptor = nullptr;
    if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(sddlFor(owner).c_str(), SDDL_REVISION_1, &descriptor, nullptr)) return;
    SECURITY_ATTRIBUTES security{sizeof(security), descriptor, FALSE};
    // In the Global namespace, under the person's SID, where their Media finds it from their own
    // session; a test under a name of its own.
    std::wstring sectionName = test.empty() ? camera::sectionName(owner) : test;
    std::wstring eventName = test.empty() ? camera::frameEventName(owner) : test + L"Frame";
    section = CreateFileMappingW(INVALID_HANDLE_VALUE, &security, PAGE_READWRITE, 0, static_cast<DWORD>(sizeof(Shared)), sectionName.c_str());
    if (section) frame = CreateEventW(&security, FALSE, FALSE, eventName.c_str());
    LocalFree(descriptor);
    if (!section) return;
    bool fresh = GetLastError() != ERROR_ALREADY_EXISTS;
    shared = static_cast<Shared*>(MapViewOfFile(section, FILE_MAP_ALL_ACCESS, 0, 0, sizeof(Shared)));
    if (shared && (fresh || shared->magic != MAGIC)) {
        std::memset(shared, 0, offsetof(Shared, slots));
        shared->magic = MAGIC;
        shared->version = VERSION;
    }
    if (shared) InterlockedExchange64(&shared->alive, static_cast<LONG64>(GetTickCount64()));
}

Meeting::~Meeting() {
    if (shared) {
        InterlockedExchange(&shared->readers, 0);
        UnmapViewOfFile(shared);
    }
    if (frame) CloseHandle(frame);
    if (section) CloseHandle(section);
}

// ---- The stream ---------------------------------------------------------------------------------

Stream::Stream(Source* source, DWORD id) : source(source), id(id) {
    objects++;
    requested = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    stopping = CreateEventW(nullptr, TRUE, FALSE, nullptr);
}

Stream::~Stream() {
    stopThread();
    if (requested) CloseHandle(requested);
    if (stopping) CloseHandle(stopping);
    objects--;
}

HRESULT Stream::initialize() {
    HRESULT hr = MFCreateAttributes(streamAttributes.put(), 8);
    if (FAILED(hr)) return hr;
    std::vector<winrt::com_ptr<IMFMediaType>> types;
    std::vector<IMFMediaType*> list;
    for (auto const& size : SIZES) {
        auto type = nv12(size.width, size.height);
        if (!type) return E_OUTOFMEMORY;
        types.push_back(type);
        list.push_back(type.get());
    }
    hr = MFCreateStreamDescriptor(id, static_cast<DWORD>(list.size()), list.data(), descriptor.put());
    if (FAILED(hr)) return hr;
    winrt::com_ptr<IMFMediaTypeHandler> handler;
    if (SUCCEEDED(descriptor->GetMediaTypeHandler(handler.put()))) handler->SetCurrentMediaType(list[0]);
    // What the Frame Server needs to know of it: a colour picture, for capture, shared among apps.
    for (IMFAttributes* attributes : {streamAttributes.get(), static_cast<IMFAttributes*>(descriptor.get())}) {
        attributes->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, VIDEO_CAPTURE);
        attributes->SetUINT32(MF_DEVICESTREAM_STREAM_ID, id);
        attributes->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
        attributes->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);
    }
    return MFCreateEventQueue(events.put());
}

STDMETHODIMP Stream::QueryInterface(REFIID riid, void** out) {
    if (!out) return E_POINTER;
    if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFMediaEventGenerator) || riid == __uuidof(IMFMediaStream) || riid == __uuidof(IMFMediaStream2)) {
        *out = static_cast<IMFMediaStream2*>(this);
    } else if (riid == __uuidof(IKsControl)) {
        *out = static_cast<IKsControl*>(this);
    } else {
        *out = nullptr;
        return E_NOINTERFACE;
    }
    AddRef();
    return S_OK;
}

STDMETHODIMP_(ULONG) Stream::AddRef() { return ++refs; }

STDMETHODIMP_(ULONG) Stream::Release() {
    ULONG left = --refs;
    if (left == 0) delete this;
    return left;
}

STDMETHODIMP Stream::BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->BeginGetEvent(callback, state);
}

STDMETHODIMP Stream::EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->EndGetEvent(result, event);
}

STDMETHODIMP Stream::GetEvent(DWORD flags, IMFMediaEvent** event) {
    winrt::com_ptr<IMFMediaEventQueue> queue;
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (isShutdown) return MF_E_SHUTDOWN;
        queue = events;
    }
    return queue->GetEvent(flags, event);
}

STDMETHODIMP Stream::QueueEvent(MediaEventType type, REFGUID extended, HRESULT status, PROPVARIANT const* value) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->QueueEventParamVar(type, extended, status, value);
}

STDMETHODIMP Stream::GetMediaSource(IMFMediaSource** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown || !source) return MF_E_SHUTDOWN;
    return source->QueryInterface(IID_PPV_ARGS(out));
}

STDMETHODIMP Stream::GetStreamDescriptor(IMFStreamDescriptor** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    descriptor.copy_to(out);
    return S_OK;
}

STDMETHODIMP Stream::RequestSample(IUnknown* token) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    if (state != MF_STREAM_STATE_RUNNING) return MF_E_INVALIDREQUEST;
    winrt::com_ptr<IUnknown> kept;
    kept.copy_from(token);
    requests.push_back(kept);
    SetEvent(requested);
    return S_OK;
}

STDMETHODIMP Stream::SetStreamState(MF_STREAM_STATE wanted) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    if (wanted == state) return S_OK;
    if (wanted == MF_STREAM_STATE_RUNNING) return start();
    if (wanted == MF_STREAM_STATE_STOPPED) return stop();
    state = wanted; // paused: nothing to do but hold the requests
    return S_OK;
}

STDMETHODIMP Stream::GetStreamState(MF_STREAM_STATE* out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    *out = state;
    return S_OK;
}

STDMETHODIMP Stream::KsProperty(PKSPROPERTY, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }
STDMETHODIMP Stream::KsMethod(PKSMETHOD, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }
STDMETHODIMP Stream::KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }

void Stream::setAllocator(IUnknown* given) {
    std::lock_guard<std::recursive_mutex> held(lock);
    allocator = nullptr;
    allocatorReady = false;
    if (given) given->QueryInterface(IID_PPV_ARGS(allocator.put()));
}

/** Running: the size the app chose, said to Media; pictures from now on, as asked for. */
HRESULT Stream::start() {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    winrt::com_ptr<IMFMediaTypeHandler> handler;
    winrt::com_ptr<IMFMediaType> current;
    if (SUCCEEDED(descriptor->GetMediaTypeHandler(handler.put())) && SUCCEEDED(handler->GetCurrentMediaType(current.put()))) {
        UINT32 w = 0, h = 0;
        MFGetAttributeSize(current.get(), MF_MT_FRAME_SIZE, &w, &h);
        if (w && h) {
            width = static_cast<int>(w);
            height = static_cast<int>(h);
        }
    }
    if (allocator && !allocatorReady && current) allocatorReady = SUCCEEDED(allocator->InitializeSampleAllocator(10, current.get()));
    state = MF_STREAM_STATE_RUNNING;
    if (Shared* shared = source ? source->meeting.shared : nullptr) {
        InterlockedExchange(&shared->width, width);
        InterlockedExchange(&shared->height, height);
        InterlockedExchange(&shared->readers, 1);
        InterlockedExchange64(&shared->alive, static_cast<LONG64>(GetTickCount64()));
    }
    if (!thread.joinable()) {
        ResetEvent(stopping);
        AddRef();
        thread = std::thread([this] {
            deliverLoop();
            Release();
        });
    }
    return events->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, nullptr);
}

HRESULT Stream::stop() {
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (isShutdown) return MF_E_SHUTDOWN;
        state = MF_STREAM_STATE_STOPPED;
        requests.clear();
        if (Shared* shared = source ? source->meeting.shared : nullptr) InterlockedExchange(&shared->readers, 0);
    }
    stopThread();
    std::lock_guard<std::recursive_mutex> held(lock);
    if (allocator && allocatorReady) {
        allocator->UninitializeSampleAllocator();
        allocatorReady = false;
    }
    return events->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr);
}

void Stream::stopThread() {
    if (!thread.joinable()) return;
    SetEvent(stopping);
    if (std::this_thread::get_id() == thread.get_id()) thread.detach();
    else thread.join();
}

void Stream::shutdown() {
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (isShutdown) return;
        state = MF_STREAM_STATE_STOPPED;
        requests.clear();
    }
    stopThread();
    std::lock_guard<std::recursive_mutex> held(lock);
    isShutdown = true;
    if (allocator && allocatorReady) allocator->UninitializeSampleAllocator();
    allocator = nullptr;
    if (events) events->Shutdown();
    source = nullptr;
}

/**
 * Answers the requests: with Media's newest picture as it comes, never the same one twice and
 * never a queue of them; with the card, 30 a second, when there has been none for half a second.
 */
void Stream::deliverLoop() {
    int64_t lastWritten = 0;
    // The card's beat: a high-resolution timer, every thirtieth of a second (Windows' ordinary
    // waits round up to its 15.6 ms tick, which would make it 21 a second).
    HANDLE beat = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    if (!beat) beat = CreateWaitableTimerW(nullptr, FALSE, nullptr);
    LARGE_INTEGER due;
    due.QuadPart = -static_cast<LONGLONG>(10'000'000 / FPS);
    SetWaitableTimer(beat, &due, 0, nullptr, nullptr, FALSE);
    while (true) {
        HANDLE frame = nullptr;
        Shared* shared = nullptr;
        {
            std::lock_guard<std::recursive_mutex> held(lock);
            if (source) {
                frame = source->meeting.frame;
                shared = source->meeting.shared;
            }
        }
        HANDLE waits[4] = {stopping, beat, requested, frame};
        DWORD woke = WaitForMultipleObjects(frame ? 4 : 3, waits, FALSE, 1000);
        if (woke == WAIT_OBJECT_0) break;
        bool onBeat = woke == WAIT_OBJECT_0 + 1;
        if (onBeat) SetWaitableTimer(beat, &due, 0, nullptr, nullptr, FALSE);
        ULONGLONG now = GetTickCount64();
        if (shared) InterlockedExchange64(&shared->alive, static_cast<LONG64>(now));
        {
            std::lock_guard<std::recursive_mutex> held(lock);
            if (requests.empty() || state != MF_STREAM_STATE_RUNNING) continue;
        }
        int64_t written = shared ? InterlockedCompareExchange64(&shared->written, 0, 0) : 0;
        ULONGLONG writtenAt = shared ? static_cast<ULONGLONG>(InterlockedCompareExchange64(&shared->writtenAt, 0, 0)) : 0;
        bool fresh = written > 0 && now - writtenAt < STILL_AFTER_MS;
        if (fresh) {
            if (written == lastWritten) continue; // nothing new: the app keeps what it has
            if (deliver(nullptr, shared, written)) lastWritten = written;
            continue;
        }
        // The card, on the beat only.
        if (!onBeat) continue;
        int key = width * 10000 + height;
        auto found = cards.find(key);
        if (found == cards.end()) found = cards.emplace(key, card(width, height)).first;
        if (!found->second.empty()) deliver(&found->second, nullptr, 0);
    }
    CloseHandle(beat);
}

/** One request answered with [still] or with Media's picture number [written]. */
bool Stream::deliver(std::vector<uint8_t> const* still, Shared* shared, int64_t written) {
    winrt::com_ptr<IUnknown> token;
    winrt::com_ptr<IMFSample> sample;
    int w, h;
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (requests.empty() || state != MF_STREAM_STATE_RUNNING || isShutdown) return false;
        w = width;
        h = height;
        if (allocator && allocatorReady) {
            if (FAILED(allocator->AllocateSample(sample.put()))) return false; // all in use: the next time
        }
        token = requests.front();
        requests.pop_front();
    }
    if (!sample) {
        winrt::com_ptr<IMFMediaBuffer> buffer;
        if (FAILED(MFCreateSample(sample.put())) || FAILED(MFCreate2DMediaBuffer(static_cast<DWORD>(w), static_cast<DWORD>(h), MFVideoFormat_NV12.Data1, FALSE, buffer.put()))) {
            return false;
        }
        sample->AddBuffer(buffer.get());
    }
    winrt::com_ptr<IMFMediaBuffer> buffer;
    if (FAILED(sample->GetBufferByIndex(0, buffer.put()))) return false;
    BYTE* scan = nullptr;
    LONG pitch = 0;
    BYTE* start = nullptr;
    DWORD length = 0;
    auto flat2 = buffer.try_as<IMF2DBuffer2>();
    auto flat = buffer.try_as<IMF2DBuffer>();
    bool locked = false;
    if (flat2 && SUCCEEDED(flat2->Lock2DSize(MF2DBuffer_LockFlags_Write, &scan, &pitch, &start, &length))) locked = true;
    else if (flat && SUCCEEDED(flat->Lock2D(&scan, &pitch))) locked = true;
    else if (SUCCEEDED(buffer->Lock(&scan, nullptr, nullptr))) {
        pitch = w;
        locked = true;
    }
    if (!locked) return false;
    if (pitch < 0) pitch = -pitch; // NV12 is never upside down
    if (still) {
        place(still->data(), w, h, scan, pitch, w, h);
    } else {
        // The slot it is in, copied, and copied again if Media began writing over it meanwhile.
        int slot = slotOf(written);
        for (int tries = 0; tries < 3; tries++) {
            LONG64 before = InterlockedCompareExchange64(&shared->slotWriting[slot], 0, 0);
            int fw = InterlockedCompareExchange(&shared->frameWidth, 0, 0);
            int fh = InterlockedCompareExchange(&shared->frameHeight, 0, 0);
            if ((before & 1) || !fits(fw, fh)) continue;
            place(shared->slots[slot], fw, fh, scan, pitch, w, h);
            if (InterlockedCompareExchange64(&shared->slotWriting[slot], 0, 0) == before) break;
        }
    }
    if (flat2 && length) flat2->Unlock2D();
    else if (flat) flat->Unlock2D();
    else buffer->Unlock();
    buffer->SetCurrentLength(static_cast<DWORD>(pitch * h * 3 / 2));
    sample->SetSampleTime(MFGetSystemTime());
    sample->SetSampleDuration(10'000'000 / FPS);
    if (token) sample->SetUnknown(MFSampleExtension_Token, token.get());
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return false;
    return SUCCEEDED(events->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.get()));
}

// ---- The source ---------------------------------------------------------------------------------

Source::Source() { objects++; }

Source::~Source() {
    if (stream) stream->Release();
    objects--;
}

HRESULT Source::initialize(IMFAttributes* given) {
    HRESULT hr = MFCreateAttributes(sourceAttributes.put(), 8);
    if (FAILED(hr)) return hr;
    if (given) given->CopyAllItems(sourceAttributes.get());
    meeting.open(given);
    stream = new Stream(this, 0);
    hr = stream->initialize();
    if (FAILED(hr)) return hr;
    winrt::com_ptr<IMFStreamDescriptor> descriptor;
    stream->GetStreamDescriptor(descriptor.put());
    IMFStreamDescriptor* list[] = {descriptor.get()};
    hr = MFCreatePresentationDescriptor(1, list, presentation.put());
    if (FAILED(hr)) return hr;
    presentation->SelectStream(0);
    return MFCreateEventQueue(events.put());
}

STDMETHODIMP Source::QueryInterface(REFIID riid, void** out) {
    if (!out) return E_POINTER;
    if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFMediaEventGenerator) || riid == __uuidof(IMFMediaSource) || riid == __uuidof(IMFMediaSourceEx)) {
        *out = static_cast<IMFMediaSourceEx*>(this);
    } else if (riid == __uuidof(IMFGetService)) {
        *out = static_cast<IMFGetService*>(this);
    } else if (riid == __uuidof(IKsControl)) {
        *out = static_cast<IKsControl*>(this);
    } else if (riid == __uuidof(IMFSampleAllocatorControl)) {
        *out = static_cast<IMFSampleAllocatorControl*>(this);
    } else {
        *out = nullptr;
        return E_NOINTERFACE;
    }
    AddRef();
    return S_OK;
}

STDMETHODIMP_(ULONG) Source::AddRef() { return ++refs; }

STDMETHODIMP_(ULONG) Source::Release() {
    ULONG left = --refs;
    if (left == 0) delete this;
    return left;
}

STDMETHODIMP Source::BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->BeginGetEvent(callback, state);
}

STDMETHODIMP Source::EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->EndGetEvent(result, event);
}

STDMETHODIMP Source::GetEvent(DWORD flags, IMFMediaEvent** event) {
    winrt::com_ptr<IMFMediaEventQueue> queue;
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (isShutdown) return MF_E_SHUTDOWN;
        queue = events;
    }
    return queue->GetEvent(flags, event);
}

STDMETHODIMP Source::QueueEvent(MediaEventType type, REFGUID extended, HRESULT status, PROPVARIANT const* value) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return events->QueueEventParamVar(type, extended, status, value);
}

STDMETHODIMP Source::CreatePresentationDescriptor(IMFPresentationDescriptor** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    return presentation->Clone(out);
}

STDMETHODIMP Source::GetCharacteristics(DWORD* out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    *out = MFMEDIASOURCE_IS_LIVE;
    return S_OK;
}

STDMETHODIMP Source::Pause() { return MF_E_INVALID_STATE_TRANSITION; }

STDMETHODIMP Source::Shutdown() {
    Stream* ending;
    {
        std::lock_guard<std::recursive_mutex> held(lock);
        if (isShutdown) return MF_E_SHUTDOWN;
        isShutdown = true;
        ending = stream;
        if (events) events->Shutdown();
    }
    if (ending) ending->shutdown();
    return S_OK;
}

STDMETHODIMP Source::Start(IMFPresentationDescriptor* given, GUID const* timeFormat, PROPVARIANT const* startAt) {
    if (!given) return E_INVALIDARG;
    if (timeFormat && *timeFormat != GUID_NULL) return MF_E_UNSUPPORTED_TIME_FORMAT;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    DWORD count = 0;
    HRESULT hr = given->GetStreamDescriptorCount(&count);
    if (FAILED(hr)) return hr;
    for (DWORD i = 0; i < count; i++) {
        BOOL selected = FALSE;
        winrt::com_ptr<IMFStreamDescriptor> descriptor;
        if (FAILED(given->GetStreamDescriptorByIndex(i, &selected, descriptor.put()))) continue;
        DWORD streamId = 0;
        descriptor->GetStreamIdentifier(&streamId);
        if (streamId != 0) continue;
        if (selected) {
            presentation->SelectStream(0);
            // The stream is told about first, then started: it says so on its own events.
            hr = events->QueueEventParamUnk(wasSelected ? MEUpdatedStream : MENewStream, GUID_NULL, S_OK, static_cast<IMFMediaStream*>(stream));
            if (FAILED(hr)) return hr;
            hr = stream->start();
            if (FAILED(hr)) return hr;
            wasSelected = true;
        } else {
            presentation->DeselectStream(0);
            if (wasSelected) stream->stop();
            wasSelected = false;
        }
    }
    PROPVARIANT at;
    PropVariantInit(&at);
    if (startAt) PropVariantCopy(&at, startAt);
    hr = events->QueueEventParamVar(MESourceStarted, GUID_NULL, S_OK, &at);
    PropVariantClear(&at);
    return hr;
}

STDMETHODIMP Source::Stop() {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    if (wasSelected) stream->stop();
    return events->QueueEventParamVar(MESourceStopped, GUID_NULL, S_OK, nullptr);
}

STDMETHODIMP Source::GetSourceAttributes(IMFAttributes** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    sourceAttributes.copy_to(out);
    return S_OK;
}

STDMETHODIMP Source::GetStreamAttributes(DWORD streamId, IMFAttributes** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    if (streamId != 0) return MF_E_INVALIDSTREAMNUMBER;
    *out = stream->attributes();
    (*out)->AddRef();
    return S_OK;
}

STDMETHODIMP Source::SetD3DManager(IUnknown*) { return S_OK; }

STDMETHODIMP Source::GetService(REFGUID, REFIID, LPVOID* out) {
    if (out) *out = nullptr;
    return MF_E_UNSUPPORTED_SERVICE;
}

STDMETHODIMP Source::KsProperty(PKSPROPERTY, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }
STDMETHODIMP Source::KsMethod(PKSMETHOD, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }
STDMETHODIMP Source::KsEvent(PKSEVENT, ULONG, LPVOID, ULONG, ULONG*) { return notFound(); }

STDMETHODIMP Source::SetDefaultAllocator(DWORD outputStreamId, IUnknown* allocator) {
    std::lock_guard<std::recursive_mutex> held(lock);
    if (isShutdown) return MF_E_SHUTDOWN;
    if (outputStreamId != 0) return MF_E_INVALIDSTREAMNUMBER;
    stream->setAllocator(allocator);
    return S_OK;
}

STDMETHODIMP Source::GetAllocatorUsage(DWORD outputStreamId, DWORD* inputStreamId, MFSampleAllocatorUsage* usage) {
    if (!inputStreamId || !usage) return E_POINTER;
    if (outputStreamId != 0) return MF_E_INVALIDSTREAMNUMBER;
    *inputStreamId = outputStreamId;
    *usage = MFSampleAllocatorUsage_UsesProvidedAllocator;
    return S_OK;
}

// ---- The activation object ----------------------------------------------------------------------

Activate::Activate() {
    objects++;
    MFCreateAttributes(store.put(), 4);
}

Activate::~Activate() {
    // Let go of the source, but don't shut it down: the Frame Server lets go of this object once it
    // has the source, and goes on using that. Only ShutdownObject ends it.
    if (made) made->Release();
    objects--;
}

STDMETHODIMP Activate::QueryInterface(REFIID riid, void** out) {
    if (!out) return E_POINTER;
    if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFAttributes) || riid == __uuidof(IMFActivate)) {
        *out = static_cast<IMFActivate*>(this);
        AddRef();
        return S_OK;
    }
    *out = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) Activate::AddRef() { return ++refs; }

STDMETHODIMP_(ULONG) Activate::Release() {
    ULONG left = --refs;
    if (left == 0) delete this;
    return left;
}

STDMETHODIMP Activate::ActivateObject(REFIID riid, void** out) {
    if (!out) return E_POINTER;
    std::lock_guard<std::mutex> held(lock);
    if (!made) {
        auto* source = new Source();
        HRESULT hr = source->initialize(store.get());
        if (FAILED(hr)) {
            source->Release();
            return hr;
        }
        made = source;
    }
    return made->QueryInterface(riid, out);
}

STDMETHODIMP Activate::ShutdownObject() {
    std::lock_guard<std::mutex> held(lock);
    if (made) {
        made->Shutdown();
        made->Release();
        made = nullptr;
    }
    return S_OK;
}

STDMETHODIMP Activate::DetachObject() {
    std::lock_guard<std::mutex> held(lock);
    if (made) {
        made->Release();
        made = nullptr;
    }
    return S_OK;
}

} // namespace camera
