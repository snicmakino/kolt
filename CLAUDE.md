# kolt

Lightweight build tool written in Kotlin/Native (linuxX64).
Reads `kolt.toml`, compiles with `kotlinc`, and runs with `java -jar`.

## Build & Test

```bash
kolt build                                       # Build binary
kolt test                                        # Run tests
cd kolt-jvm-compiler-daemon && kolt build        # Build JVM daemon thin jar
cd kolt-native-compiler-daemon && kolt build     # Build Native daemon thin jar
```

## Key Rules

- **Exception throwing is prohibited** — use kotlin-result `Result<V, E>` for all error handling
- **Follow TDD** (Red -> Green -> Refactor)
- **No backward compatibility until v1.0** — kolt is pre-v1. Do not add migration shims, legacy-layout probes, or deprecation warnings for older kolt versions. Cut breaking changes cleanly; document upgrade steps in the release note and expect users to run them (e.g. `rm -rf ~/.kolt/daemon/`). Cross-version-of-external-tools compat (Kotlin compiler family, Gradle metadata) is different and still required.
- **Comments default to deletion** — keep only design invariants, "why-not" decisions, and anchored external-tool gotchas. See `/kolt-dev`.
- **Write all code, comments, documentation, and commit messages in English**
- **Profiles** — `kolt build [--release]` is Cargo-style: debug default, `--release` opt-in. JVM is declared no-op; Native routes `-opt` / `-g` and partitions output under `build/<profile>/`. Single source of truth: `kolt.build.Profile`. See ADR 0030.
- Place test files in `src/nativeTest/kotlin/kolt/<package>/XxxTest.kt` mirroring main source structure
- Annotate POSIX API usage with `@OptIn(ExperimentalForeignApi::class)` at function level

## Issue & PR writing

- Issues: problem, definition of done, scope. Skip project background and tech prerequisites — the reader already knows what kolt is.
- PRs: what changed and where the reviewer should focus (judgment calls, places to double-check). Don't restate what the diff shows. Don't repeat the issue's background.
- Write prose, not checklists. Don't mechanically fill a `## Summary` / `## Test plan` template — default `gh pr create` scaffolding is fine to discard.
- Release notes: hand-write `docs/release-notes/v<X>.md` in the bump-version PR. `release.yml` consumes it via `--notes-file`; do not rely on `--generate-notes`. PR-title autoenum is internal-voiced and not user-facing.

## Skills

- `/kolt-usage` — How to use kolt (commands, kolt.toml configuration, dependencies)
- `/kolt-dev` — Development guide (architecture, error handling policy, testing patterns)

## Workflow

Work starts from a GitHub issue. Typos and one-line doc fixes may skip it. Never commit to `main` directly.

- **Branch**: `<issue>/<name>`, cut from `main`. An integration branch is `batch/<name>`.
- **Batch issues that can be finished and verified locally** on one integration branch and merge them in one PR, because each PR costs a long CI and review round-trip. Keep each issue in its own commit(s), end the PR body with one `Closes #N` line per issue, and merge with a merge commit so the per-issue commits stay revertible. Work that needs its own release or CI-only verification gets its own PR.
- **Small work** (bug with a reproducing test, one fix direction, a couple of files): TDD on the issue as written.
- **Large work** (new wire format, cache layout, lockfile schema or public CLI surface; an issue that asks "A or B?"; 3+ files or a new module): settle the open decisions in the issue first, then split it into sub-issues. Each sub-issue is a vertical slice that builds, passes tests and is mergeable on its own. Implement sub-issues, not the parent.
- **Design decisions** go in an ADR. Fold a contract delta into the closest existing ADR (1-2 lines); open a new ADR only for a new decision. Do not write requirements / design / task documents.
- **Scope grows mid-task**: stop, file a follow-up issue, keep the current PR to its original shape.
- **Tests**: for each test, name the regression only it catches. If you can't, drop it.
- **Before claiming done**: re-run build and tests and report the actual output.

Project context lives in `.kiro/steering/` (`product.md`, `tech.md`, `structure.md`, `kolt-target-model.md`); read it before unfamiliar work. `.kiro/specs/` holds specs from the earlier spec-driven workflow, kept because ADRs link to them. Do not add new ones.
