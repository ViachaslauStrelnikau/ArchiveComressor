# Copied photo diagnosis

This investigation concerns image handling in design §4 and the integrity and quality criteria in §7. The source and output trees were read only; encoding diagnostics used separate temporary copies.

The run reported 18,354 compressed photos and 212 copied photos. All 212 output hashes matched both the report and the current source hashes. This investigation did not compare the entire source tree before and after the original job.

| Copied files | Count | Finding |
| --- | ---: | --- |
| JPEG 2000 (`.jp2`) | 127 | The engine classifies these as images but does not compress this format. |
| TIFF (`.tif`) | 51 | The engine copies TIFF. First-image TIFF tags identified 45 using CCITT Group 4 and 5 using LZW; Java could not inspect one file. |
| Grayscale JPEG | 16 | The selected Jpegli route requires three image components and reports `jpeg_unsupported_color` for these one-component images. |
| Color JPEG with Adobe APP14 | 16 | The profile fails when the source and encoded color markers differ. All 16 reproduced the marker error. For one sample the source had an Adobe transform-1 marker and the Jpegli candidate had no APP14 marker. |
| Incomplete JPEG | 1 | JPEG parsing ended at EOF; FFmpeg decoded with a missing-EOI warning. The file was copied. |
| JPEG with unreadable header | 1 | Java reported an invalid marker length. FFmpeg could not determine image dimensions. The file was copied. |

The copied photos total 768,336,889 bytes, about 0.72 GiB. The TIFF and JPEG 2000 groups are already encoded image formats; the measured TIFF tags indicate compression for 50 first images, but do not establish whether further savings are possible across all pages.

Future work could test a grayscale JPEG route and a color-safe APP14 handling rule on isolated copies, including metadata, visual comparison and output verification. Any TIFF or JPEG 2000 optimization requires a separate compatibility, integrity, quality and savings evaluation. Recover the two damaged JPEGs only from trusted originals or through a separately approved repair; keep the verified copies when no safe candidate exists.
