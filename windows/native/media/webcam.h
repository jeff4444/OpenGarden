// OpenGarden Camera from Media's side: the virtual camera made while Media runs (where the camera
// is installed), who reads it, and the phone's pictures put where the camera takes them
// (windows/native/camera/shared.h).

#pragma once

#include "gpu.h"
#include "../camera/shared.h"

#include <mfvirtualcamera.h>

#include <atomic>
#include <mutex>
#include <string>

namespace live {

/** Whether OpenGarden Camera is installed: its class registered machine-wide, its DLL where it says. */
bool cameraInstalled();

/** Whether the installed camera is the one this copy of OpenGarden carries (beside Media); false when it is older, or none. */
bool cameraCurrent();

/** Installs it (elevated): [dll] copied where a service may read it, and registered. 0 when done. */
int installCamera(std::wstring const& dll);

/** Uninstalls it (elevated). 0 when done. */
int uninstallCamera();

/** The virtual camera, there while Media runs: "OpenGarden Camera" in every app's list. */
class VirtualCamera {
public:
    /** Makes it, where the camera is installed; [why] says why not otherwise. */
    bool start(std::wstring& why);
    void stop();
    bool on() const;

private:
    winrt::com_ptr<IMFVirtualCamera> camera;
    std::atomic<bool> made{false};
};

/** The meeting place, from Media's side. */
class CameraMeeting {
public:
    ~CameraMeeting() { close(); }

    struct Readers {
        int count = 0;
        int width = 0;
        int height = 0;
        bool operator==(Readers const&) const = default;
    };

    /** How many apps read the camera, and at what size: none while the camera isn't there. */
    Readers readers();

    /** A picture for the camera: NV12, rows tightly packed. */
    void put(uint8_t const* nv12, int width, int height);

    /** A picture for the camera from the graphics card: [subresource] of an NV12 texture, its top-left [width] x [height]. */
    void put(Gpu& gpu, ID3D11Texture2D* texture, UINT subresource, int width, int height);

    void close();

private:
    bool open();

    std::mutex lock;
    HANDLE section = nullptr;
    HANDLE frame = nullptr;
    camera::Shared* shared = nullptr;
    ULONGLONG triedAt = 0;
    winrt::com_ptr<ID3D11Texture2D> staging;
};

/** The one meeting place this Media has with the camera. */
CameraMeeting& cameraMeeting();

/** The one virtual camera this Media makes. */
VirtualCamera& virtualCamera();

} // namespace live
