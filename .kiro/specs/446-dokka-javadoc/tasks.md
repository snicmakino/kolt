# Implementation Plan

- [ ] 1. (P) Directory-tree to deterministic JAR packaging
- [x] 1.1 (P) buildJarFromDirectory: recursively pack a directory into a STORED jar
  - Recursively walk a root dir into a sorted entry list with POSIX-relative (forward-slash) names; read each file as bytes; write via writeStoredZip
  - Distinct error cause for empty dir, file-read failure, and write failure
  - Done: same directory packed twice produces byte-identical jars (fixed DOS timestamp); nested files appear under relative paths; empty dir yields the empty-cause error
  - _Requirements: 4.1, 4.2_
  - _Boundary: buildJarFromDirectory_

- [ ] 2. (P) Dokka toolchain resolution via the transitive resolver
- [x] 2.1 (P) DokkaToolchain: resolve the Dokka jar closure from Maven Central
  - Pin DOKKA_VERSION=2.2.0 and root coords (dokka-cli runner; dokka-base, javadoc-plugin, kotlin-as-java-plugin, analysis-kotlin-descriptors plugin seeds)
  - Force Central by overriding repositories to a central-only map and build.target="jvm"; call resolveTransitive directly (bypass native routing); fetch dokka-cli via resolveSingleArtifact
  - Assemble DokkaToolchainJars(cliJar, pluginsClasspath); resolver Err maps to a single String cause
  - Done: with a fake ResolverDeps, the central-repo override is applied, dokka-cli resolves single-artifact, the four plugin seeds drive the transitive call, pluginsClasspath is built from resolved cachePaths, and a resolver Err propagates as Err
  - Done: a second resolve against an already-populated cache performs no download (warm-cache reuse asserted via the fake ResolverDeps download counter)
  - _Requirements: 2.1, 2.2, 2.3, 2.4_
  - _Boundary: DokkaToolchain_

- [ ] 3. Dokka-backed javadoc producer
- [x] 3.1 JavadocJarProducer contract + DokkaJavadocJarProducer happy path
  - Define JavadocJarProducer.build(outputPath): Result<Unit, PublishError>
  - DokkaJavadocJarProducer: resolve toolchain, emit dokka-config.json with the verified nested shape (sourceSetID {scopeId,sourceSetName}; sourceRoots from config.build.sources handling both directory and .kt-file entries; empty analysis classpath; pluginsClasspath; pluginsConfiguration carrying a double-JSON-encoded footerMessage), run java -jar cliJar config.json via an injected process seam, then package the output dir via buildJarFromDirectory
  - Done: with a fake toolchain and fake process seam, the emitted config JSON contains sourceRoots from config.build.sources, the pluginsClasspath, and the nested footerMessage; on success a jar exists at outputPath
  - _Requirements: 1.1, 1.2, 1.4, 4.2_
  - _Boundary: JavadocJarProducer, DokkaJavadocJarProducer_
  - _Depends: 1.1, 2.1_
- [x] 3.2 Failure mapping and temp lifecycle (no stub fallback)
  - Map provisioning Err, Dokka non-zero exit, empty output, and packaging Err to PublishError.ArtifactBuildFailed with stage-specific messages; never throw; never write a stub
  - Own an intermediate temp dir + config json under a /tmp/kolt_dokka_<pid>/ prefix (NOT kolt_publish_), cleaned via removeDirectoryRecursive on every path
  - Done: with a fake process returning non-zero, build returns ArtifactBuildFailed and no jar is written; provisioning Err yields ArtifactBuildFailed; the intermediate temp dir is gone after both success and failure
  - _Requirements: 2.4, 3.1, 3.2, 3.4_
  - _Boundary: DokkaJavadocJarProducer_
  - _Depends: 3.1_

- [ ] 4. Wire the producer into CentralPublisher and remove the stub
- [x] 4.1 Inject JavadocJarProducer, replace the stub call, delete the stub
  - Add a JavadocJarProducer constructor param to CentralPublisher; replace the buildStubJavadocJar call with javadocProducer.build(javadocPath); drop the stub-specific failure-message helper
  - In the same change, delete the stub javadoc builder and its test file so no dead reference remains and the build stays green per commit
  - Update the CentralPublisher test factory to inject a fake producer that writes a placeholder file at outputPath (so signing succeeds)
  - Done: assembleAndUpload invokes the producer for the <artifact>-<version>-javadoc.jar path and stages/signs/cleans it like the other artifacts; a producer Err aborts before portal.uploadBundle; the /tmp/kolt_publish_* count returns to baseline; the stub builder and its test no longer exist
  - _Requirements: 1.3, 3.2, 3.3, 4.3_
  - _Boundary: CentralPublisher_
  - _Depends: 3.1_

- [ ] 5. Construct the real producer in the publish command
- [x] 5.1 Build and inject DokkaJavadocJarProducer in doPublishCentral
  - In doPublishCentral, obtain KoltPaths via resolveKoltPaths() and the java path via ensureJdkBinsFromConfig(config, paths) (defaults to bootstrap JDK when [build] jdk unset); construct DokkaJavadocJarProducer(config, javaPath, cacheBase) and pass it to CentralPublisher; map both resolution Errs to the publish exit path
  - Done: a Central publish constructs the real producer; the generic (non-central) publish path constructs no producer and triggers no Dokka provisioning
  - _Requirements: 5.1, 5.2_
  - _Boundary: PublishCommands_
  - _Depends: 3.1, 4.1_

- [ ] 6. Gated end-to-end Dokka wire test
- [ ] 6.1 Real resolve + real Dokka run behind an env gate with fork-hang isolation
  - Behind KOLT_DOKKA_WIRE_IT, run real DokkaToolchain.resolve + real Dokka over a fixture with one directory source root containing a public declaration; assert the produced jar contains HTML documenting that declaration
  - Header comment documents the libcurl-download + fork() constraint; add a CI step that runs only this test class in its own process via a quoted --ktest_filter=<FQN>.*
  - Done: with the gate set the test produces a jar containing the declaration's HTML; with the gate unset it is skipped; CI runs it isolated in its own process
  - _Requirements: 1.1, 1.2, 1.4, 2.1_
  - _Boundary: DokkaJavadocWireTest_
  - _Depends: 2.1, 3.1_
  - _Blocked: gated wire test committed (skips by default, green); the end-to-end run fails because the resolver cannot resolve the Dokka closure — jackson versions come from parent/import-scope-BOM properties the resolver does not inherit. CI step deferred (would 404). Unblocks when #452 lands; then add the isolated CI step and confirm the e2e passes._

## Implementation Notes
- Commit hook runs `kolt fmt` (format check); run `kolt fmt` before committing or the commit aborts.
- Full `kolt test` can flaky-HANG (libcurl tests + forking tests in one process deadlock) and may also report "tests are up to date" from cache. For trustworthy evidence, build then run the changed class in isolation: `./build/debug/kolt-test.kexe --ktest_filter='kolt.publish.<Class>.*'` (single positive filter; multiple `-` exclusion segments crash the runner with exit 134).
- The real Dokka e2e (6.1) exposed a resolver gap: the Dokka closure pulls jackson versions from parent/import-scope-BOM properties that the resolver does not inherit, so the closure 404s. Tracked as #452. #446 e2e is blocked on it; the unit-level work (1.1-5.1) is complete and the gated wire test is parked (skips). The libcurl-then-fork combo in the wire test did NOT deadlock when run in isolation (47s), validating the isolation recipe.
