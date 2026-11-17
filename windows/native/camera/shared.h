// OpenGarden Camera's meeting place: a section of memory that the camera (opengarden-camera.dll,
// which Windows' Camera Frame Server loads, as LOCAL SERVICE) makes and that OpenGarden Media
// (the signed-in person's) opens. The camera says there who reads it and at what size; Media
// puts the phone's pictures there, the newest only, and says so on an event.
//
// The camera makes both in the Global namespace (a service may; a person's program, unelevated,
// may only open them), with a DACL and a low mandatory label that let the person's program in.

#pragma once

#include <windows.h>

#include <cstdint>
#include <string>

namespace camera {

/** The media source's class, registered in HKLM by `opengarden-camera-setup.exe --install`. */
inline constexpr wchar_t const CLSID_TEXT[] = L"{03BBECD7-5DE5-4043-BB94-429894E63469}";
inline constexpr GUID CLSID_SOURCE = {0x03BBECD7, 0x5DE5, 0x4043, {0xBB, 0x94, 0x42, 0x98, 0x94, 0xE6, 0x34, 0x69}};

/** What apps see it as. */
inline constexpr wchar_t const NAME[] = L"OpenGarden Camera";

inline constexpr wchar_t const SECTION[] = L"Global\\OpenGardenCamera";
inline constexpr wchar_t const FRAME_EVENT[] = L"Global\\OpenGardenCameraFrame";

/**
 * Tests (--test-camera) meet under a name of their own, OPENGARDEN_CAMERA_TEST's, in their own
 * session, apart from the camera Windows runs: empty when it isn't set.
 */
inline std::wstring testName() {
    wchar_t name[64];
    DWORD got = GetEnvironmentVariableW(L"OPENGARDEN_CAMERA_TEST", name, 64);
    return got > 0 && got < 64 ? std::wstring(L"Local\\") + name : std::wstring();
}

/**
 * Who may open it: SYSTEM and LOCAL SERVICE (the Frame Server), and programs of the person signed
 * in at the PC (interactive users), at medium integrity or above: a sandboxed, low-integrity
 * program can neither read the phone's pictures nor put its own in, which would get round
 * Windows' camera privacy switch; nor can a service or a batch job of another account.
 */
inline constexpr wchar_t const SDDL[] = L"D:(A;;GA;;;SY)(A;;GA;;;LS)(A;;GRGW;;;IU)S:(ML;;NWNR;;;ME)";

inline constexpr uint32_t MAGIC = 0x4D43474F; // "OGCM"
inline constexpr uint32_t VERSION = 1;

/** The largest picture it offers: 1920x1080, NV12. */
inline constexpr int MAX_WIDTH = 1920;
inline constexpr int MAX_HEIGHT = 1080;
inline constexpr size_t MAX_FRAME = static_cast<size_t>(MAX_WIDTH) * MAX_HEIGHT * 3 / 2;

/**
 * Whether a picture of [width] by [height] (NV12, rows tightly packed) is one the slots hold and the
 * camera can copy and scale without reading past it: both even, 2 to 4096 pixels, and fitting a
 * slot. Media writes only such pictures, and the camera reads only such: the section is written by
 * a program that isn't the camera, and a size made up there must not make either step off its end.
 */
inline bool fits(long width, long height) {
    return width >= 2 && height >= 2 && width <= 4096 && height <= 4096 && width % 2 == 0 && height % 2 == 0 &&
           static_cast<size_t>(width) * static_cast<size_t>(height) * 3 / 2 <= MAX_FRAME;
}

/** The slot picture number [written] is in: 0 or 1, whatever number is there. */
inline int slotOf(int64_t written) { return static_cast<int>(static_cast<uint64_t>(written) & 1); }

/** The sizes it offers, the first the default. */
struct Size {
    int width;
    int height;
};
inline constexpr Size SIZES[] = {{1280, 720}, {1920, 1080}};
inline constexpr int FPS = 30;

struct Shared {
    uint32_t magic;
    uint32_t version;

    // The camera's side.
    /** Apps reading it now (the Frame Server shares one reading among all apps: 0 or 1). */
    volatile LONG readers;
    /** The size they read. */
    volatile LONG width;
    volatile LONG height;
    /** GetTickCount64 when the camera last said it is there. */
    volatile LONG64 alive;

    // Media's side.
    /** Pictures put here so far; the newest is in slots[written % 2]. */
    volatile LONG64 written;
    /** The newest picture's size (NV12, rows tightly packed) and GetTickCount64 when it was put. */
    volatile LONG frameWidth;
    volatile LONG frameHeight;
    volatile LONG64 writtenAt;
    /** Each slot's own count, odd while it is being written: a reader that sees it change copies again. */
    volatile LONG64 slotWriting[2];

    uint8_t reserved[64];
    uint8_t slots[2][MAX_FRAME];
};

} // namespace camera
