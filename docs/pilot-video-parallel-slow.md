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

Both modes rejected both HEVC candidates with `video_streams_changed` before VMAF. The four published copies matched their respective input SHA-256 hashes, so published output quality and size were identical. The metadata differences that caused rejection remain to be diagnosed.

## Separate HEVC quality control

Two generated H.264 controls with explicit BT.709 limited-range metadata were run through the same package and settings after the timed pair. Each had 90 frames at 30 fps. Both produced verified HEVC in both modes. Independently calculated full-frame VMAF v0.6.1 scores matched across modes. Each `auto` output was one byte smaller than its `jobs=1` counterpart.

| Control resolution | VMAF mean, both modes | VMAF 5th percentile, both modes | Savings, both modes |
| --- | ---: | ---: | ---: |
| 320 × 240 | 99.8510 | 99.4252 | 61.46% |
| 640 × 360 | 99.8295 | 99.4967 | 56.88% |

The controls passed the mean and fifth-percentile thresholds of 90 and the savings threshold of 15%. Their timings are excluded from the full-clip performance table. A larger run with real clips that publish HEVC remains open, along with target-workstation playback checks.
