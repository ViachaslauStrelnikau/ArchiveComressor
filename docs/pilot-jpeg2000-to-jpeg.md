# JPEG 2000 to JPEG pilot

Status: pilot completed; the conversion is not yet implemented. Related requirements are design §4.1 and §7. Eight files were selected across the size range of the read-only dataset. Original SHA-256 values matched before and after the pilot; all processing used separate copies under `target/`.

The requested output is JPEG using the selected JPEG quality. The user authorized discarding unrecognized JPEG 2000 metadata, with an original-copy fallback when quality or size checks fail. Recognized color, transparency and other significant metadata still need explicit handling; when they cannot be preserved safely, the original must be copied. Lossless image mode must not produce a lossy JPEG.

The eight samples had three 8-bit components, sRGB JP2 color signaling, and a UUID box. A read-only box inventory found the same UUID box identifier in all 127 JPEG 2000 files in this dataset; its contents were not identified. The proposed conversion would discard this unrecognized box. The remaining 119 files were not quality-tested in this pilot.

FFmpeg 9.1 decoded the copies to RGB, pinned Jpegli encoded progressive JPEG at quality 80, and pinned SSIMULACRA2 compared the decoded images. At a score threshold of 79.15 and requiring a smaller output, two candidates passed. Five candidates were larger than their sources; one was smaller but scored 78.80. Those six would be copied unchanged. The two accepted candidates scored 80.40 and 80.80. Across all eight files, the source size was 15,516,423 bytes and the selected output would be 9,822,715 bytes, including unchanged copies.

The two accepted samples were viewed as whole-image previews and 100% center crops. This is a limited visual review, not a full-image inspection or confirmation on all target viewers. Unknown metadata loss is an explicit user choice; no claim is made that the UUID has no useful meaning.

Before enabling conversion, the engine needs a collision-safe `.jpg` output name reserved in the job journal, source and output verification, metadata and alpha checks, the agreed quality and size gates, safe fallback and recovery, resource limits, tests, and a packaged-app check. FFmpeg availability and redistribution conditions must be checked for the exact release build.
