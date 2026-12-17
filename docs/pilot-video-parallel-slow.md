# Packaged HEVC slow benchmark

This pilot covers the packaged-app comparison in [step 3.4](implementation-plan.md#этап-3-интеграция-профилей-высокого-качества) and the performance checks in [design §7](../Archive-Compression-Design.md#7-этапы-реализации-и-приёмка). It does not complete release acceptance.

## Setup

- Windows build 26300, Intel Core i5-14600K with 20 logical processors, and source copies and outputs on the local D: volume.
- The local EXE came from `4221c45` and had SHA-256 `e702e926caa0265d1fe636d43262396e4251b5339d2f5dbe8f727a5f8cfbc7d5`. The console launcher ran from the extracted package with its bundled Java 25.0.5.1 and FFmpeg 9.1. The high-quality profile used x265 `slow` at CRF 16.
- Five clips passed the initial codec and frame-rate screen. The benchmark used the two shortest full clips. Both were progressive H.264, 1920 × 1080 at 60000/1001 fps, with 7,101 frames and 118.47 seconds of video in total. The input pair was 1,053,611,660 bytes. The app admitted both clips and started encoding them in both modes.
- Both runs used the same copies with SHA-256 checked against the read-only originals. The sequential run came first. Each run had a fresh destination. The input file paths and hashes matched before and after the benchmark. Output checks and independent VMAF calculations ran after the timed comparison.

## Full clips

| Metric | jobs=1 | jobs=auto |
| --- | ---: | ---: |
| End-to-end time, seconds | 348.23 | 659.37 |
| Job CPU time, seconds | 3,511.63 | 4,945.17 |
| Average CPU share of 20 logical processors | 50.42% | 37.50% |
| Peak job memory, MiB committed | 1,439.69 | 1,883.84 |
| Input throughput, MiB/s | 2.89 | 1.52 |
| Job reads / writes, MiB/s | 23.16 / 4.30 | 12.24 / 2.27 |
| D: volume reads / writes, MiB/s | 0.69 / 6.13 | <0.001 / 2.28 |
| HEVC outputs / verified copies | 0 / 2 | 0 / 2 |

Elapsed time covers startup, analysis, encoding, verification, fallback copying and publication. CPU, peak committed memory and job I/O come from the [Windows Job Object accounting counters](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_basic_and_io_accounting_information) and [extended information](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-jobobject_extended_limit_information) for the launcher and its child processes. D: throughput is the change in Windows volume counters divided by the sampling interval. Those counters include cache effects and activity from other processes.

The auto job started both encodes before either finished. It took 89.4% longer, used 40.8% more CPU time and reached 30.8% higher peak committed memory. The sample is one pair of runs in a fixed order with no cache reset. It does not support a general recommendation about the default job count.

Both modes rejected both HEVC candidates with `video_streams_changed` before VMAF. The four published copies matched their respective input SHA-256 hashes, so published output quality and size were identical. [The diagnosis below](#stream-metadata-diagnosis) identifies the rejected field.

## Separate HEVC quality control

Two generated H.264 controls with explicit BT.709 limited-range metadata were run through the same package and settings after the timed pair. Each had 90 frames at 30 fps. Both produced verified HEVC in both modes. Independently calculated full-frame VMAF v0.6.1 scores matched across modes. Each `auto` output was one byte smaller than its `jobs=1` counterpart.

| Control resolution | VMAF mean, both modes | VMAF 5th percentile, both modes | Savings, both modes |
| --- | ---: | ---: | ---: |
| 320 × 240 | 99.8510 | 99.4252 | 61.46% |
| 640 × 360 | 99.8295 | 99.4967 | 56.88% |

The controls passed the mean and fifth-percentile thresholds of 90 and the savings threshold of 15%. Their timings are excluded from the full-clip performance table. A larger run with real clips that publish HEVC remains open, along with target-workstation playback checks.

## Stream metadata diagnosis

The encoder and verifier from the same packaged build reproduced the two full candidates with the `jobs=1` settings, x265 `slow`, CRF 16, and a 19-thread budget. Both candidates passed the stream-layout comparison. Both failed the metadata comparison because `streams.stream.0.color_range` changed from `unknown` to `tv`. Reverting only that field in a copy of the probe data made the original metadata function return true for each candidate. The production verifier returned `video_streams_changed` for both actual files and stopped before the full timeline and VMAF checks. The input paths and SHA-256 hashes matched before and after the diagnosis.

FFmpeg's header trace showed the same signaling change in both clips. In each H.264 source, `video_signal_type_present_flag=0` and the range flag is absent. In each HEVC candidate, `video_signal_type_present_flag=1` and `video_full_range_flag=0`, which signals limited range. Both sources and candidates had `vui_parameters_present_flag=1`. The candidates declared no color description (`colour_description_present_flag=0`). Resolution, aspect ratio fields, frame rate, duration, stream timing, chroma location, and the reported color space, transfer, and primaries matched.

The following table lists the other fields that differed for both clips. The source and temporary file path in `format.filename` also differed.

| Probe field | Both originals | Both HEVC candidates |
| --- | --- | --- |
| `format.tags.compatible_brands` | `isomiso2avc1mp41` | `isomiso2mp41` |
| `format.tags.encoder` | `Lavf56.15.102` | `Lavf63.16.100` |
| `streams.stream.0.bits_per_raw_sample` | `8` | `N/A` |
| `streams.stream.0.codec_long_name` | `H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10` | `H.265 / HEVC (High Efficiency Video Coding)` |
| `streams.stream.0.codec_name` | `h264` | `hevc` |
| `streams.stream.0.codec_tag` | `0x31637661` | `0x31637668` |
| `streams.stream.0.codec_tag_string` | `avc1` | `hvc1` |
| `streams.stream.0.extradata_size` | `38` | `2506` |
| `streams.stream.0.has_b_frames` | `0` | `2` |
| `streams.stream.0.is_avc` | `true` | Absent |
| `streams.stream.0.level` | `50` | `123` |
| `streams.stream.0.mime_codec_string` | `avc1.640032` | Absent |
| `streams.stream.0.nal_length_size` | `4` | Absent |
| `streams.stream.0.profile` | `High` | `Main` |
| `streams.stream.0.tags.encoder` | Absent | `Lavc63.24.100 libx265` |
| `streams.stream.0.view_ids_available`, `view_pos_available` | Absent | Empty |

| Probe field | 3,377-frame original → HEVC | 3,724-frame original → HEVC |
| --- | ---: | ---: |
| `format.size`, bytes | 500,851,391 → 199,598,433 | 552,760,269 → 315,864,814 |
| `format.bit_rate`, bit/s | 71,118,891 → 28,342,178 | 71,176,119 → 40,672,300 |
| `streams.stream.0.bit_rate`, bit/s | 71,115,784 → 28,335,549 | 71,173,021 → 40,665,393 |

## Retest with range signaling preserved

The [FFmpeg 9.1 x265 wrapper](https://raw.githubusercontent.com/FFmpeg/FFmpeg/74e4393595/libavcodec/libx265.c) writes video-signal information for the default limited range. For inputs with no range or color description, the engine now removes that declaration from the temporary MP4's HEVC SPS. It checks the resulting SPS and checks that the sample entry contains no color box. The [FFmpeg HEVC decoder](https://raw.githubusercontent.com/FFmpeg/FFmpeg/74e4393595/libavcodec/hevc/hevcdec.c) still reports `tv` for an SPS without the declaration. The verifier accepts that decoder default only after confirming the declaration is absent. Explicit range, color description, frame timeline, and quality checks retain their prior requirements.

The production encoding and verification methods ran on both complete reference clips with FFmpeg 9.1, x265 `slow` at CRF 16, and the original single-job thread budget. Both outputs had `video_signal_type_present_flag=0` and passed all checks. The VMAF v0.6.1 scores cover every frame.

| Frames | Source bytes | HEVC bytes | Savings | VMAF mean | VMAF 5th percentile |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 3,377 | 500,851,391 | 199,598,433 | 60.15% | 97.4933 | 94.6599 |
| 3,724 | 552,760,269 | 315,864,814 | 42.86% | 95.1246 | 93.4941 |

An eight-frame smoke test confirmed that the header correction preserves all coded-packet SHA-256 hashes and timestamps. The rebuilt console package separately verified HEVC outputs from synthetic unspecified-range and limited-range inputs. Their output SPS signal flags were 0 and 1 respectively. The reference input paths and SHA-256 hashes matched before and after the retest.

## Packaged comparison after the range fix

The EXE containing `57864bd` matched SHA-256 `02ee385cbe1dfcc7b13ff3c6f5b17691bf132f3216c6d4ae2f85b592ed5041e5`. The two runs used the same reference copies, the bundled FFmpeg 9.1, x265 `slow` at CRF 16, and separate output folders. The sequential run came first. Timing includes analysis, encoding, verification, and publication. The independent VMAF checks ran after timing stopped. Both modes published verified HEVC for both clips.

| Metric | jobs=1 | jobs=auto |
| --- | ---: | ---: |
| End-to-end time, seconds | 493.37 | 520.02 |
| Job CPU time, seconds | 4,543.52 | 4,709.55 |
| Average CPU share of 20 logical processors | 46.05% | 45.28% |
| Peak job memory, MiB committed | 1,487.82 | 1,885.71 |
| Input throughput, MiB/s | 2.04 | 1.93 |
| Job reads / writes, MiB/s | 19.35 / 1.01 | 18.36 / 0.95 |
| D: volume reads / writes, MiB/s | 0.49 / 2.75 | <0.001 / 0.96 |

The auto job started both encodes before either finished. It took 26.65 seconds longer, used 3.65% more CPU time, and reached 26.74% higher peak committed memory. This was one run per mode in a fixed order without a cache reset. Volume throughput includes Windows caching and other disk activity.

| Frames | VMAF mean, both modes | VMAF fifth percentile, both modes | Savings, both modes |
| ---: | ---: | ---: | ---: |
| 3,377 | 97.4933 | 94.6599 | 60.15% |
| 3,724 | 95.1246 | 93.4941 | 42.86% |

VMAF v0.6.1 covered every frame of each published output. Each auto result was one byte smaller than its sequential counterpart. All four outputs preserved unspecified range signaling and matched the SHA-256 values in their CSV reports. The source paths and hashes matched before and after the benchmark. Broader performance and playback acceptance remain open.
