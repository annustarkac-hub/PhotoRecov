// SPDX-License-Identifier: Apache-2.0
// Format validators. Each analyzes the file that starts at `off` in the reader and reads at most
// `maxLen` bytes. They determine the file's length from its own structure (never from a guess),
// and report a structural verdict plus the facts needed by the confidence policy.
#pragma once

#include "common.h"

namespace phoenix {

/** Cheap signature test on the first bytes of a candidate (>= 16 bytes). Returns Unknown if none. */
Format quickMatch(const uint8_t* p, size_t avail);

/** Dispatches on the signature at off. Returns integrity Invalid when no known format starts there. */
MediaInfo analyzeAt(Reader& r, uint64_t off, uint64_t maxLen);

/** Analyze with a format already known (e.g. from quickMatch). */
MediaInfo analyzeFormat(Reader& r, uint64_t off, uint64_t maxLen, Format hint);

MediaInfo analyzeJpeg(Reader& r, uint64_t off, uint64_t maxLen, int depth = 0);
MediaInfo analyzePng(Reader& r, uint64_t off, uint64_t maxLen);
MediaInfo analyzeGif(Reader& r, uint64_t off, uint64_t maxLen);
MediaInfo analyzeRiff(Reader& r, uint64_t off, uint64_t maxLen);    // WebP, AVI
MediaInfo analyzeIsoBmff(Reader& r, uint64_t off, uint64_t maxLen); // MP4, MOV, 3GP, HEIC, AVIF
MediaInfo analyzeEbml(Reader& r, uint64_t off, uint64_t maxLen);    // MKV, WebM

uint32_t crc32(const uint8_t* data, size_t n, uint32_t crc = 0);

}  // namespace phoenix
