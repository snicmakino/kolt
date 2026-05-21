# Implementation Plan

- [x] 1. Config: opt-in `sources` schema
- [x] 1.1 Add `sources` toggle to the publish config
  - Add `sources: Boolean = false` to the raw publish section, the public `PublishSection`, and pass it through `liftPublishSection`.
  - Tests: `sources` omitted decodes to `false`; `sources = true` decodes to `true`; a non-boolean value (`sources = "yes"`, `sources = 1`) yields `ConfigError.ParseFailed` (pin the lenient-coercion behavior with real cases).
  - Observable: `LiftPublishSectionTest` (or the publish-section parse test) is green for default/true/non-boolean.
  - _Requirements: 1.2, 1.4_
  - _Boundary: Config_

- [x] 2. (P) infra primitives
- [x] 2.1 (P) CRC-32 computation
  - Implement an IEEE 802.3 (table-based) CRC-32 over a byte array as a pure function (no exceptions; return the value).
  - Test against known vectors: empty input = `0x00000000`, `"123456789"` = `0xCBF43926`.
  - Observable: `Crc32Test` green on the known vectors.
  - _Requirements: 2.4_
  - _Boundary: Crc32_

- [x] 2.2 (P) Binary file read helper
  - Add a binary read that returns raw bytes (the existing string read is lossy and unusable for archive content).
  - Test: round-trip a file containing non-UTF-8 / arbitrary bytes and assert the bytes are returned unmodified.
  - Observable: helper test green; bytes preserved exactly.
  - _Requirements: 2.2, 2.3_
  - _Boundary: FileSystem_

- [x] 3. ZipWriter: STORE-only ZIP writer
- [x] 3.1 Write uncompressed (STORED) ZIP archives
  - Implement a writer that emits local file headers, per-entry data, the central directory, and the end-of-central-directory record using compression method 0; populate CRC-32 (via 2.1) and sizes; write bytes directly to disk.
  - Determinism: fixed entry timestamp and caller-provided entry order, so identical inputs produce byte-identical output.
  - Validate the produced archive with the existing internal `extractArchive` (libarchive read) as the real-reader oracle — round-trip extraction must recover every entry name and content; no new archive API is added.
  - Observable: `ZipWriterTest` green — `extractArchive` round-trip matches inputs, and two runs over identical entries produce identical bytes.
  - _Requirements: 2.4, 2.5_
  - _Depends: 2.1_
  - _Boundary: ZipWriter_

- [x] 4. SourcesJar: collection and assembly
- [x] 4.1 (P) Sources JAR file name
  - Add the layout helper producing `<artifactId>-<version>-sources.jar`.
  - Observable: a unit assertion on the produced name; consistent with the existing `jarFileName`/`pomFileName` helpers.
  - _Requirements: 2.1_
  - _Boundary: MavenLayout_

- [x] 4.2 Collect source entries from `build.sources`
  - For each configured source entry: if it is a directory, collect its `.kt` files recursively and use the path relative to that directory as the in-jar entry name; if it is a single file, use its basename. Collect `.kt` files only.
  - Empty collection (no `.kt` found, including a non-existent root) yields a `NoSources` error rather than an empty jar.
  - Deterministic: entries are stably sorted by in-jar name; a duplicate in-jar name resolves first-wins.
  - Observable: `SourcesJarTest` green for directory recursion, single-file basename, `.kt`-only, empty→`NoSources`, and deterministic ordering.
  - _Requirements: 2.2, 2.3, 2.5, 2.6_
  - _Boundary: SourcesJar_

- [x] 4.3 Assemble the sources JAR
  - Read each collected entry's bytes (via 2.2) and write the archive through the STORE-only writer (3.1), producing the sources jar at a given output path.
  - Observable: `buildSourcesJar` produces a jar whose `extractArchive` round-trip yields the expected package-relative entry tree; identical project input produces byte-identical jars.
  - _Requirements: 2.5_
  - _Depends: 4.2, 3.1, 2.2_
  - _Boundary: SourcesJar_

- [x] 5. Publisher and CLI integration
- [x] 5.1 Integrate sources into the publish flow
  - Add a `SourcesJarFailed` publish-error variant. When `publish.sources` is set, build the sources jar (through an injectable builder for test isolation), compute its `.md5`/`.sha1`, and stage it under the existing `/tmp` convention with cleanup.
  - Insert the sources items between the main-jar items and the POM items so the POM still uploads last (consumer never sees a resolvable POM without artifacts behind it); no separate POM or metadata entry for sources.
  - A generation failure returns `SourcesJarFailed` before any upload occurs; an upload failure flows through the existing classification with the partial-upload list. The success report includes the sources jar and its checksums. When `sources` is false, behavior is unchanged.
  - Observable: `PublisherTest` green — with a fake uploader and fake builder, items arrive in order jar→sources→pom, the report lists the sources files, a builder error yields `SourcesJarFailed` with zero upload calls, and `sources=false` uploads no sources files.
  - _Requirements: 1.1, 1.3, 3.1, 3.2, 3.3, 3.4, 4.1, 4.2_
  - _Depends: 4.1, 4.3, 1.1_
  - _Boundary: Publisher, PublishError_

- [x] 5.2 CLI diagnostic and kind-agnostic confirmation
  - Map `SourcesJarFailed` to a stderr diagnostic that names the cause (no `.kt` found / read / write) and the publish exit code; the message carries no secret.
  - Confirm no `kind` gate is added — `sources=true` is honored for both lib and app projects, consistent with publish itself being kind-agnostic.
  - Observable: `PublishCommandsTest` green — `SourcesJarFailed` maps to the publish exit code with cause-naming wording.
  - _Requirements: 1.5_
  - _Depends: 5.1_
  - _Boundary: PublishCommands_

- [x] 6. Validation
- [x] 6.1 Full-suite and end-to-end check
  - Run the full `kolt test` suite green on this branch.
  - Extend the gated publish wire integration test with one `sources=true` case verifying the complete ordered artifact set (main jar + checksums, sources jar + checksums, POM + checksums) lands at the expected layout paths.
  - Observable: full suite passes; the wire test under its env gate uploads the full artifact set in the correct order.
  - _Requirements: 1.1, 3.3_
  - _Depends: 5.2_

## Implementation Notes
- Run `kolt fmt` before reporting READY_FOR_REVIEW: a pre-commit `fmt` hook rejects unformatted files (caught task 2.1 Crc32.kt at commit time).
- Tasks 5.1 and 5.2 are coupled by sealed-class exhaustiveness: adding `PublishError.SourcesJarFailed` breaks the exhaustive `when` in `cli/PublishCommands.kt` (5.2's boundary), so they cannot build independently and were implemented together in one dispatch.
- ZipWriter sets ZIP general-purpose bit 11 (UTF-8) for non-ASCII entry names (review #450). libarchive `extractArchive` cannot read UTF-8-flagged names under a non-UTF-8 (C) locale, so the flag is verified by inspecting the produced header bytes, not via an extractArchive round-trip. This is fine: kolt never extracts sources jars; only UTF-8-locale consumers read them.
