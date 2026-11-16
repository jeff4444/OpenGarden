// A session's Opus sound decoded to PCM, by Windows' own Opus decoder (Media Foundation's, in
// Windows 10 1809 and later): phones send Opus, a twentieth of PCM's size.

#pragma once

#include "wire.h"

#include <mftransform.h>

#include <vector>

namespace live {

class OpusDecoder {
public:
    /** Whether this PC has an Opus decoder. */
    static bool can();

    /**
     * [head]: the stream's OpusHead (19 bytes, as the codec's setup carries it), or empty for the
     * usual one at [channels]. Throws when this PC can't decode Opus.
     */
    OpusDecoder(int channels, Bytes const& head);
    ~OpusDecoder();

    /** One packet: its samples added to [out], 16-bit, interleaved, at 48 kHz. False when it couldn't. */
    bool decode(Bytes const& packet, std::vector<int16_t>& out);

    int channels() const { return outChannels; }

    /** The OpusHead in a codec setup packet (Android puts it inside a wrapper of its own); empty if none. */
    static Bytes findHead(Bytes const& setup);

private:
    winrt::com_ptr<IMFTransform> transform;
    int outChannels = 2;
    bool floats = false;
    DWORD outputSize = 0;
    int64_t time = 0;
};

} // namespace live
