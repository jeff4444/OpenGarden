// OpenGarden Camera's meeting place: a section of memory that the camera (opengarden-camera.dll,
// which Windows' Camera Frame Server loads, as LOCAL SERVICE) makes and that OpenGarden Media
// (the signed-in person's) opens. The camera says there who reads it and at what size; Media
// puts the phone's pictures there, the newest only, and says so on an event.
//
// Each person's camera has its own (security #8). Media makes the virtual camera for the person
// alone (MFVirtualCameraAccess_CurrentUser), and Windows' camera service gives the device a
// security descriptor naming that person; the camera reads the person from there (a person can't
// change it, unlike a property Media would set, which anyone's Media could set to someone else)
// and makes both in the Global namespace (a service may; a person's program, unelevated, may only
// open them) under that person's SID, with a DACL letting only that person in. So another person
// signed in at the same PC can neither see the phone's pictures nor put theirs into the calls.

#pragma once

#include <windows.h>
#include <sddl.h>

#include <cstdint>
#include <string>

namespace camera {

/** The media source's class, registered in HKLM by `opengarden-camera-setup.exe --install`. */
inline constexpr wchar_t const CLSID_TEXT[] = L"{03BBECD7-5DE5-4043-BB94-429894E63469}";
inline constexpr GUID CLSID_SOURCE = {0x03BBECD7, 0x5DE5, 0x4043, {0xBB, 0x94, 0x42, 0x98, 0x94, 0xE6, 0x34, 0x69}};

/** What apps see it as. */
inline constexpr wchar_t const NAME[] = L"OpenGarden Camera";

/** The meeting place of [owner]'s camera ([owner] a SID, as text), and the event Media sets on it. */
inline std::wstring sectionName(std::wstring const& owner) { return L"Global\\OpenGardenCamera-" + owner; }
inline std::wstring frameEventName(std::wstring const& owner) { return L"Global\\OpenGardenCameraFrame-" + owner; }

/**
 * Whether [sid] is a person's account (on this PC, a domain's, a Microsoft account or Entra ID:
 * S-1-5-21-..., S-1-12-1-...), not a service, a group, a capability or SYSTEM: only such may own
 * a camera's pictures. Only digits and dashes after, so it is safe in an object's name and an SDDL.
 */
inline bool personSid(std::wstring const& sid) {
    bool person = sid.rfind(L"S-1-5-21-", 0) == 0 || sid.rfind(L"S-1-12-1-", 0) == 0;
    return person && sid.size() < 200 && sid.find_first_not_of(L"S0123456789-") == std::wstring::npos;
}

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
 * Who may open [owner]'s: SYSTEM and LOCAL SERVICE (the Frame Server), and that person's own
 * programs alone, at medium integrity or above: no other person signed in at the PC; and no
 * sandboxed, low-integrity program, even the person's, which could otherwise read the phone's
 * pictures or put its own in, getting round Windows' camera privacy switch.
 */
inline std::wstring sddlFor(std::wstring const& owner) { return L"D:(A;;GA;;;SY)(A;;GA;;;LS)(A;;GRGW;;;" + owner + L")S:(ML;;NWNR;;;ME)"; }

/** The SID of the account this process runs as, as text; empty if it can't be read. */
inline std::wstring processSid() {
    HANDLE token = nullptr;
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token)) return L"";
    std::wstring out;
    DWORD size = 0;
    GetTokenInformation(token, TokenUser, nullptr, 0, &size);
    std::string buffer(size, '\0');
    if (size && GetTokenInformation(token, TokenUser, buffer.data(), size, &size)) {
        wchar_t* text = nullptr;
        if (ConvertSidToStringSidW(reinterpret_cast<TOKEN_USER*>(buffer.data())->User.Sid, &text)) {
            out = text;
            LocalFree(text);
        }
    }
    CloseHandle(token);
    return out;
}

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
