# Adobe APP14 JPEG pilot

Status: implementation and test results for review. Related requirements: design §4.1 and §7. Sixteen previously copied JPEGs were tested using separately prepared copies. Source SHA-256 values were checked before and after the pilot and remained unchanged.

The tested files contain three-component JFIF images with an Adobe YCbCr marker. One source marker had zero encoder flags; 15 had flag `0x4000`. The new path permits only the known marker structure and compatible encoded components. It keeps the Adobe color signal, clears the previous encoder flags, preserves other supported metadata, and compares decoded pixels with and without the restored marker. Unsupported or ambiguous markers retain the copy fallback.

JPEG quality 80, progressive mode, the pinned Jpegli and SSIMULACRA2 builds, and one job were used. All 16 produced candidates for measurement. Eleven scored at least 79.15 and were compressed; five scored below 79.15 and were copied unchanged. The accepted scores ranged from 79.92 to 85.06; rejected scores ranged from 75.77 to 79.10. Source bytes were 33,502,639; final output bytes were 14,717,501, including the five unchanged copies. All 16 final hashes matched their report and the expected candidate or original. Supported metadata other than the deliberately normalized Adobe encoder flags and EXIF orientation matched for every accepted candidate.

The 11 accepted outputs were viewed beside their originals as whole-image previews and 100% center crops. No obvious color shift was observed in those sampled areas. FFmpeg also decoded each accepted output to the same RGB bytes with and without the new Adobe marker. This is not a full-image visual inspection or a substitute for review on the target workstation.

The metric is required for this new Adobe-marker route. If it is unavailable, fails, or reports a score below 79.15, the original is copied. Other JPEG paths keep their existing behavior. The application still needs a packaged EXE and GUI check for this change.
