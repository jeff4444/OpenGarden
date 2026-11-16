#pragma once

#include <string>

namespace live {

/** Checks the session's connection against docs/live-vectors.json, then over loopback. 0: all passed. */
int selfTest(std::wstring const& vectorsPath);

} // namespace live
