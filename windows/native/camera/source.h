// OpenGarden Camera's media source, as Windows' Camera Frame Server loads it for a virtual camera
// (MFCreateVirtualCamera): one colour stream, NV12 at 1280x720 (first, the default) or 1920x1080,
// 30 a second. The pictures are the phone's, as OpenGarden Media puts them in the meeting place
// (shared.h): the newest only, never queued. With none for half a second, the still card, so that
// an app never sees a frozen picture. As the Mac's camera extension (mac/camera/Sources/Camera.swift).

#pragma once

#include "shared.h"

#include <mfapi.h>
#include <mfidl.h>
#include <mfobjects.h>

#include <atomic>
#include <deque>
#include <map>
#include <mutex>
#include <thread>
#include <vector>

#include <ks.h>
#include <ksproxy.h>
#include <winrt/base.h>

namespace camera {

/** COM objects alive in this DLL, for DllCanUnloadNow. */
extern std::atomic<long> objects;

/** The meeting place, from the camera's side: made when the source is, gone with it. */
class Meeting {
public:
    Meeting() = default;
    ~Meeting();
    /**
     * Makes the meeting place of the person whose camera this is: [given] is what the Frame Server
     * gave the source, which leads to the camera's device and so to its owner. Nothing is made
     * when the owner can't be told (the camera shows its still card): it never falls back to a
     * place any other person could open.
     */
    void open(IMFAttributes* given);
    Shared* shared = nullptr;
    /** Media sets it when it has put a picture. */
    HANDLE frame = nullptr;

private:
    HANDLE section = nullptr;
};

class Source;

class Stream final : public IMFMediaStream2, public IKsControl {
public:
    Stream(Source* source, DWORD id);
    HRESULT initialize();

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** out) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;
    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) override;
    STDMETHODIMP EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) override;
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** event) override;
    STDMETHODIMP QueueEvent(MediaEventType type, REFGUID extended, HRESULT status, PROPVARIANT const* value) override;
    // IMFMediaStream
    STDMETHODIMP GetMediaSource(IMFMediaSource** source) override;
    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** descriptor) override;
    STDMETHODIMP RequestSample(IUnknown* token) override;
    // IMFMediaStream2
    STDMETHODIMP SetStreamState(MF_STREAM_STATE state) override;
    STDMETHODIMP GetStreamState(MF_STREAM_STATE* state) override;
    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY property, ULONG propertyLength, LPVOID data, ULONG dataLength, ULONG* returned) override;
    STDMETHODIMP KsMethod(PKSMETHOD method, ULONG methodLength, LPVOID data, ULONG dataLength, ULONG* returned) override;
    STDMETHODIMP KsEvent(PKSEVENT event, ULONG eventLength, LPVOID data, ULONG dataLength, ULONG* returned) override;

    HRESULT start();
    HRESULT stop();
    void shutdown();
    void setAllocator(IUnknown* allocator);
    IMFAttributes* attributes() const { return streamAttributes.get(); }

private:
    ~Stream();
    void deliverLoop();
    bool deliver(std::vector<uint8_t> const* still, Shared* shared, int64_t written);
    void stopThread();

    std::atomic<ULONG> refs{1};
    std::recursive_mutex lock;
    Source* source; // weak: the source owns the stream
    DWORD id;
    winrt::com_ptr<IMFAttributes> streamAttributes;
    winrt::com_ptr<IMFStreamDescriptor> descriptor;
    winrt::com_ptr<IMFMediaEventQueue> events;
    winrt::com_ptr<IMFVideoSampleAllocator> allocator;
    bool allocatorReady = false;
    MF_STREAM_STATE state = MF_STREAM_STATE_STOPPED;
    bool isShutdown = false;
    int width = 1280;
    int height = 720;

    /** The requests not yet answered, each with its token (which may be null). */
    std::deque<winrt::com_ptr<IUnknown>> requests;
    HANDLE requested = nullptr;
    HANDLE stopping = nullptr;
    std::thread thread;
    std::map<int, std::vector<uint8_t>> cards;
};

class Source final : public IMFMediaSourceEx, public IMFGetService, public IKsControl, public IMFSampleAllocatorControl {
public:
    Source();
    HRESULT initialize(IMFAttributes* given);

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** out) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;
    // IMFMediaEventGenerator
    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) override;
    STDMETHODIMP EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) override;
    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** event) override;
    STDMETHODIMP QueueEvent(MediaEventType type, REFGUID extended, HRESULT status, PROPVARIANT const* value) override;
    // IMFMediaSource
    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** descriptor) override;
    STDMETHODIMP GetCharacteristics(DWORD* characteristics) override;
    STDMETHODIMP Pause() override;
    STDMETHODIMP Shutdown() override;
    STDMETHODIMP Start(IMFPresentationDescriptor* descriptor, GUID const* timeFormat, PROPVARIANT const* startAt) override;
    STDMETHODIMP Stop() override;
    // IMFMediaSourceEx
    STDMETHODIMP GetSourceAttributes(IMFAttributes** attributes) override;
    STDMETHODIMP GetStreamAttributes(DWORD streamId, IMFAttributes** attributes) override;
    STDMETHODIMP SetD3DManager(IUnknown* manager) override;
    // IMFGetService
    STDMETHODIMP GetService(REFGUID service, REFIID riid, LPVOID* object) override;
    // IKsControl
    STDMETHODIMP KsProperty(PKSPROPERTY property, ULONG propertyLength, LPVOID data, ULONG dataLength, ULONG* returned) override;
    STDMETHODIMP KsMethod(PKSMETHOD method, ULONG methodLength, LPVOID data, ULONG dataLength, ULONG* returned) override;
    STDMETHODIMP KsEvent(PKSEVENT event, ULONG eventLength, LPVOID data, ULONG dataLength, ULONG* returned) override;
    // IMFSampleAllocatorControl
    STDMETHODIMP SetDefaultAllocator(DWORD outputStreamId, IUnknown* allocator) override;
    STDMETHODIMP GetAllocatorUsage(DWORD outputStreamId, DWORD* inputStreamId, MFSampleAllocatorUsage* usage) override;

    Meeting meeting;

private:
    ~Source();
    std::atomic<ULONG> refs{1};
    std::recursive_mutex lock;
    winrt::com_ptr<IMFAttributes> sourceAttributes;
    winrt::com_ptr<IMFPresentationDescriptor> presentation;
    winrt::com_ptr<IMFMediaEventQueue> events;
    Stream* stream = nullptr; // owned (one reference)
    bool isShutdown = false;
    bool wasSelected = false;
};

/** What the Frame Server makes from the registered class: it makes the source when asked. */
class Activate final : public IMFActivate {
public:
    Activate();
    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void** out) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;
    // IMFAttributes, all kept by an attribute store of Media Foundation's own.
    STDMETHODIMP GetItem(REFGUID key, PROPVARIANT* value) override { return store->GetItem(key, value); }
    STDMETHODIMP GetItemType(REFGUID key, MF_ATTRIBUTE_TYPE* type) override { return store->GetItemType(key, type); }
    STDMETHODIMP CompareItem(REFGUID key, REFPROPVARIANT value, BOOL* result) override { return store->CompareItem(key, value, result); }
    STDMETHODIMP Compare(IMFAttributes* other, MF_ATTRIBUTES_MATCH_TYPE type, BOOL* result) override { return store->Compare(other, type, result); }
    STDMETHODIMP GetUINT32(REFGUID key, UINT32* value) override { return store->GetUINT32(key, value); }
    STDMETHODIMP GetUINT64(REFGUID key, UINT64* value) override { return store->GetUINT64(key, value); }
    STDMETHODIMP GetDouble(REFGUID key, double* value) override { return store->GetDouble(key, value); }
    STDMETHODIMP GetGUID(REFGUID key, GUID* value) override { return store->GetGUID(key, value); }
    STDMETHODIMP GetStringLength(REFGUID key, UINT32* length) override { return store->GetStringLength(key, length); }
    STDMETHODIMP GetString(REFGUID key, LPWSTR value, UINT32 size, UINT32* length) override { return store->GetString(key, value, size, length); }
    STDMETHODIMP GetAllocatedString(REFGUID key, LPWSTR* value, UINT32* length) override { return store->GetAllocatedString(key, value, length); }
    STDMETHODIMP GetBlobSize(REFGUID key, UINT32* size) override { return store->GetBlobSize(key, size); }
    STDMETHODIMP GetBlob(REFGUID key, UINT8* buffer, UINT32 size, UINT32* got) override { return store->GetBlob(key, buffer, size, got); }
    STDMETHODIMP GetAllocatedBlob(REFGUID key, UINT8** buffer, UINT32* size) override { return store->GetAllocatedBlob(key, buffer, size); }
    STDMETHODIMP GetUnknown(REFGUID key, REFIID riid, LPVOID* value) override { return store->GetUnknown(key, riid, value); }
    STDMETHODIMP SetItem(REFGUID key, REFPROPVARIANT value) override { return store->SetItem(key, value); }
    STDMETHODIMP DeleteItem(REFGUID key) override { return store->DeleteItem(key); }
    STDMETHODIMP DeleteAllItems() override { return store->DeleteAllItems(); }
    STDMETHODIMP SetUINT32(REFGUID key, UINT32 value) override { return store->SetUINT32(key, value); }
    STDMETHODIMP SetUINT64(REFGUID key, UINT64 value) override { return store->SetUINT64(key, value); }
    STDMETHODIMP SetDouble(REFGUID key, double value) override { return store->SetDouble(key, value); }
    STDMETHODIMP SetGUID(REFGUID key, REFGUID value) override { return store->SetGUID(key, value); }
    STDMETHODIMP SetString(REFGUID key, LPCWSTR value) override { return store->SetString(key, value); }
    STDMETHODIMP SetBlob(REFGUID key, UINT8 const* buffer, UINT32 size) override { return store->SetBlob(key, buffer, size); }
    STDMETHODIMP SetUnknown(REFGUID key, IUnknown* value) override { return store->SetUnknown(key, value); }
    STDMETHODIMP LockStore() override { return store->LockStore(); }
    STDMETHODIMP UnlockStore() override { return store->UnlockStore(); }
    STDMETHODIMP GetCount(UINT32* count) override { return store->GetCount(count); }
    STDMETHODIMP GetItemByIndex(UINT32 index, GUID* key, PROPVARIANT* value) override { return store->GetItemByIndex(index, key, value); }
    STDMETHODIMP CopyAllItems(IMFAttributes* to) override { return store->CopyAllItems(to); }
    // IMFActivate
    STDMETHODIMP ActivateObject(REFIID riid, void** out) override;
    STDMETHODIMP ShutdownObject() override;
    STDMETHODIMP DetachObject() override;

private:
    ~Activate();
    std::atomic<ULONG> refs{1};
    std::mutex lock;
    winrt::com_ptr<IMFAttributes> store;
    Source* made = nullptr;
};

} // namespace camera
