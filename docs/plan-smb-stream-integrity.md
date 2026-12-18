# SMB alternate-stream copy failure

Status: stream-name fix and bounded transient retry implemented; packaged-app and GUI checks remain. This concerns the verified-copy and recovery contracts in design §5 and integrity and resilience criteria in §7.

## Findings

- A completed run recorded six `io_error` failures. Each also appeared as a missing output during final verification; these are duplicate symptoms of six missing files.
- All six current source files are readable and have a `Zone.Identifier` stream. On this SMB server, Java's attribute enumeration returns that named stream and an empty name for the unnamed primary data stream.
- The stream fingerprint code attempts to open the empty name as an alternate stream and fails. A diagnostic read reproduced the failure for all six files. Copying one source to an isolated local NTFS directory with Java preserved its main data and its named stream.
- A separate check against the saved report verified 18,354 optimized outputs, 243 copies and 1,251 ZIP entries by SHA-256, with no mismatches or read errors. This verifies the current outputs against the saved report, not the visual quality of lossy images or their original source hashes.
- The current source hashes for all 1,494 copied or archived files match the source hashes recorded by the job. The six failed files are currently readable, but the job did not save their source hashes, so their contents cannot be compared with the time of the run.
- After the fix, the shared copy engine successfully copied each of the six files from the SMB share into a separate temporary directory; each copy matched its source main hash and stream fingerprint, and each source main hash remained unchanged during the check. The temporary directory is removed after publication of this change.
- Automated coverage checks the retry limit, permanent-error exclusion, progress for independent files, stopping, pausing and resuming, and temporary errors before and after file and ZIP publication. The actual GUI and packaged EXE have not yet been checked.
- A later user run completed 19,854 files with no reported exceptions. An independent SHA-256 check matched 18,354 optimized files, 249 copies and 1,251 ZIP entries against the saved report. The six previously failed files were copied; their current source and output main bytes and named streams match. This does not establish lossy-image visual quality or prove the original source tree was unchanged during the entire run.
- Four `source_changed` ZIP fallback messages correspond to documents with alternate streams. The current ZIP source check uses that reason when it detects a named stream, so the messages do not establish that those files changed. The files were then copied with their streams. Avoid the unnecessary ZIP attempts and use an accurate message in a later change.

## Proposed implementation

1. Normalize stream enumeration in one shared function. Exclude only the empty name representing the primary data stream; preserve every actual named stream without trimming or changing its name. Apply the same rule to both alternate-stream detection and fingerprinting.
2. Keep the existing safe behavior: files with named streams are copied without compression; compare the source and staged main bytes and every named stream before publication. Keep the stream fingerprint in the journal and compare it on recovery. Report failures if any source or stream cannot be read or verified.
3. Give stream enumeration, reading, copying and verification failures distinct actionable report reasons instead of collapsing them into `io_error`. Avoid displaying the same missing output twice when final verification repeats an already reported file failure.
4. Add deterministic regression tests for an enumerator returning an empty name alongside named streams, including only the primary stream, multiple named streams, changed or missing streams, copy fallback, and interrupted publication with both matching and conflicting recovery results. Keep all test input synthetic and outside the read-only dataset.
5. Run focused tests and `mvn verify`. On the affected SMB server, repeat a read-only source test with temporary outputs outside the source and compare main and named streams. Then test a small packaged-app run, verify the CSV and recovery, and rebuild the EXE. Check the original source hashes before and after the pilot.

The older output remains incomplete; the later run used a separate destination and contains the six files. The duplicate-issue presentation and the misleading ZIP fallback message remain separate open items.
