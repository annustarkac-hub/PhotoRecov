// SPDX-License-Identifier: Apache-2.0
// Validation-guided fragment reassembly (after Garfinkel, "Carving contiguous and fragmented files
// with fast object validation", DFRWS 2007, and Pal & Memon's sequential hypothesis testing).
//
// A deleted file whose allocation chain is gone is first read as one contiguous run. When the
// format's content check fails part-way, the damage window says roughly where the fragment ends; the
// file is then continued at each free cluster a short gap further on, and the hypothesis that decodes
// furthest is kept. This repeats for up to `maxFragments` pieces. A reassembly is accepted ONLY if the
// final file is structurally complete and every content unit is verified (all JPEG MCUs Huffman-decode
// and the count matches the frame, every PNG CRC matches, every video sample's NAL chain is valid);
// otherwise nothing is changed. The output is the original bytes in a different order of clusters —
// no byte is invented.
#pragma once

#include "common.h"
#include "volume.h"

namespace phoenix {

struct Reassembly {
    bool ok = false;
    MediaInfo info;
    std::vector<Extent> extents;
    int fragments = 0;
};

struct ReassemblyOptions {
    int maxFragments = 6;
    uint32_t maxGapClusters = 64;
    /** 0 = unknown (carving): the file's own structure decides its length, up to maxBytes. */
    uint64_t knownSize = 0;
    uint64_t maxBytes = 128ull << 20;
    int maxEvaluations = 600;
};

/** Formats whose content check can confirm a reassembly. */
bool reassemblySupported(Format f);

Reassembly reassemble(const ByteSource& src, const FatVolume& vol, uint32_t startCluster, Format fmt,
                      const ReassemblyOptions& opt);

}  // namespace phoenix
