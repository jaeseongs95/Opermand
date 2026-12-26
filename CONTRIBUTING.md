# Contributing Policy

**English** | [한국어](CONTRIBUTING.ko.md)

## No External Code Contributions

Opermand is published under **AGPL-3.0-or-later** (see [LICENSE](LICENSE) and [ADDITIONAL-TERMS.en.md](ADDITIONAL-TERMS.en.md)), and the copyright holder (**Jaeseong Song**) also offers Opermand under separate commercial licensing terms.

To preserve sole copyright ownership for dual licensing, **this repository does not accept external pull requests or third-party code contributions**, and does not maintain a Contributor License Agreement (CLA). Any unsolicited pull request will be closed without merging.

## What Is Welcome

- **Bug reports and feature feedback**: Open an issue on [GitHub Issues](https://github.com/jaeseongs95/Opermand/issues) with reproduction steps, environment details, and expected versus actual behavior.
- **Security vulnerability reports**: Do not report security issues in public issues. Follow the private reporting process in [SECURITY.md](SECURITY.md).
- **Forks under AGPL-3.0-or-later**: You are welcome to fork and modify Opermand for your own use or redistribution in full compliance with [LICENSE](LICENSE) and [ADDITIONAL-TERMS.en.md](ADDITIONAL-TERMS.en.md) (including Section 7 attribution/origin/name notices and Section 13 Corresponding Source obligations).

## Maintainer Verification Commands

Maintainer changes are verified before merging with:

```bash
cd java
./gradlew --no-daemon check checkDependencyLicenses :opermand-ssh:compileRealOpenSshJava
```

Default `check` excludes tests tagged `@Tag("scale")` and `@Tag("stress")`, and runs JaCoCo bytecode instrumentation only when a coverage/Sonar task is requested or `-Pportal.test.coverage=true` is passed. Run the separate scale/stress suites explicitly when needed:

```bash
cd java
./gradlew --no-daemon scaleTest stressTest
```

### Resource Budget & Host Responsiveness

The repository never hardcodes JVM heap, CPU count, or Gradle fork count in `build.gradle.kts`. Supply them on the command line or in a dedicated `GRADLE_USER_HOME/gradle.properties`:

- `-Pportal.test.cpus=<n>`: sets `-XX:ActiveProcessorCount=<n>` per test JVM (and JS `--test-concurrency=<n>`).
- `-Pportal.test.heap=<size>`: sets `maxHeapSize` per test JVM (for example, `512m` or `1g`).
- `-Pportal.test.forks=<n>`: sets `maxParallelForks` per Gradle test task.
- `-Pportal.test.require=posix,links,acl`: fails instead of excluding tests when the required file-system ability is absent.
- `-Pportal.test.coverage=true`: enables JaCoCo execution data recording without invoking `sonar`.

Keep total concurrent worker threads within the host headroom budget $W \times F \times P \le \max(1, C - \text{headroom})$ (where $W$ is `--max-workers`, $F$ is `-Pportal.test.forks`, $P$ is `-Pportal.test.cpus` or the per-module JUnit thread cap of `2` in `opermand-domain`/`opermand-app`, and $C$ is host logical CPUs). For interactive local runs that keep the desktop responsive, lower Gradle daemon priority and reserve headroom (for example, `headroom = max(2, C/4)`):

```bash
cd java
./gradlew --no-daemon -Dorg.gradle.priority=low --parallel --max-workers=2 check -Pportal.test.forks=2 -Pportal.test.cpus=1 -Pportal.test.heap=512m
```

Optional headless Chromium Admin UI integration suite (requires a local Playwright browser cache):

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

Optional PostgreSQL 18 integration suite (product JARs and `./gradlew check` remain H2-only): see [Local PostgreSQL Test Database](docs/local-test-db.md).

Non-Java packaging and native tooling outside the `java/` SonarQube project root (`packaging/release/*.mjs`, `packaging/windows/*.ps1`, `native/freerdp-input/*.py`) is verified by dedicated syntax, unit, and smoke checks in local development and CI (`Packaging & Install Smoke` and `Release` workflows):

```bash
node --check packaging/release/assemble-release-notes.mjs
node --test packaging/release/*.test.mjs
python3 native/freerdp-input/test_bundle.py -v
```

## Dependency Verification Metadata

`java/gradle/verification-metadata.xml` verifies PGP signatures (`<verify-signatures>true</verify-signatures>`) and also pins a `sha256` checksum for every artifact the build resolves: the build plugin classpath and every module's compile, runtime, and test dependencies. Gradle checks signature files again on online builds; when one of those requests fails (for example HTTP 429 from Maven Central), the pinned checksum lets the build verify the artifact instead of failing verification.

Because Gradle skips writing `<sha256>` entries for artifacts whose PGP signature already passes when `<verify-signatures>true</verify-signatures>` is active, running `--write-verification-metadata sha256` alone on an online build will not pin checksums for signed artifacts. When you add or upgrade a dependency or Gradle plugin, refresh keys and checksums in an isolated temporary `GRADLE_USER_HOME` using the full CI task set:

1. Resolve all CI task artifacts online in an isolated `GRADLE_USER_HOME` so PGP signatures are verified and trusted keys are exported if needed:

   ```bash
   cd java
   TMP_GRADLE_HOME="$(mktemp -d)"
   GRADLE_USER_HOME="$TMP_GRADLE_HOME" ./gradlew --no-daemon --write-verification-metadata pgp,sha256 --export-keys \
     tasks buildEnvironment check checkDependencyLicenses jacocoRootReport \
     uiPlaywrightClasses realOpenSshClasses sonarResolver \
     :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
   ```

2. Because Gradle's `caches/modules-2/metadata-*` remembers prior PGP verification results on `--offline` runs, mirror the verified non-`.asc` files from `$TMP_GRADLE_HOME/caches/modules-2/files-2.1` into a temporary `.asc`-free local Maven directory `$TMP_MIRROR` and run `--write-verification-metadata sha256` against a fresh empty `GRADLE_USER_HOME` (`$TMP_COLD_HOME`) with a temporary `--init-script` pointing repositories to `file://$TMP_MIRROR`:

   ```bash
   TMP_MIRROR="$(mktemp -d)"
   TMP_COLD_HOME="$(mktemp -d)"
   TMP_INIT="$(mktemp --suffix=.gradle)"
   # Copy non-.asc files into Maven layout (<group/as/path>/<name>/<version>/<file>)
   python3 -c '
   import os, shutil, sys
   src, dst = sys.argv[1], sys.argv[2]
   for r, _, fs in os.walk(src):
       for f in fs:
           if f.endswith(".asc"): continue
           p = os.path.relpath(os.path.join(r, f), src).split(os.sep)
           if len(p) >= 4:
               d = os.path.join(dst, *p[0].split("."), p[1], p[2])
               os.makedirs(d, exist_ok=True)
               shutil.copy2(os.path.join(r, f), os.path.join(d, f))
   ' "$TMP_GRADLE_HOME/caches/modules-2/files-2.1" "$TMP_MIRROR"
   cat > "$TMP_INIT" <<EOF
   def mirrorUrl = 'file://$TMP_MIRROR'
   beforeSettings { s -> s.pluginManagement.repositories.clear(); s.pluginManagement.repositories.maven { url = mirrorUrl } }
   allprojects { buildscript { repositories.clear(); repositories.maven { url = mirrorUrl } }; repositories.clear(); repositories.maven { url = mirrorUrl } }
   EOF
   GRADLE_USER_HOME="$TMP_COLD_HOME" ./gradlew --no-daemon --init-script "$TMP_INIT" --write-verification-metadata sha256 \
     tasks buildEnvironment compileJava compileTestJava testClasses uiPlaywrightClasses realOpenSshClasses \
     sonarResolver checkDependencyLicenses jacocoRootReport \
     :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
   ```

3. Verify the metadata before committing:
   - Delete `$TMP_COLD_HOME/caches` and run the same command without `--write-verification-metadata` against `$TMP_MIRROR` to prove cold-cache verification passes with zero `.asc` files, confirm every non-`.asc` file in `$TMP_GRADLE_HOME/caches/modules-2/files-2.1` has a matching `<sha256>` entry (including redirected `.pom` descriptors when `.module` metadata is present), then delete all temporary paths (`$TMP_GRADLE_HOME`, `$TMP_MIRROR`, `$TMP_COLD_HOME`, `$TMP_INIT`).
   - Inspect `git diff java/gradle/verification-metadata.xml` to confirm `<verify-signatures>true</verify-signatures>` and `<trusted-keys>` remain intact, and compare every new `<sha256>` value with the hash published by its upstream repository.

## Release Publishing

GitHub Releases are published exclusively by the `Release` GitHub Actions workflow (`.github/workflows/release.yml`)—never by creating or editing releases manually before CI finishes:

1. Commit the version update (`java/gradle.properties` and packaging manifests) together with bilingual release notes (`docs/releases/vX.Y.Z.md` and `docs/releases/vX.Y.Z.ko.md`) and merge into `main`.
2. Trigger CI publication either by pushing the annotated tag `vX.Y.Z` on `main` or by running the `Release` workflow on `main` with `publish_release=true` (leaving `publish_release=false` runs a dry-run verify and build without publishing).
3. CI verifies tests, dependency licenses, and bilingual release notes (`packaging/release/assemble-release-notes.mjs`), then builds the three boot JARs, `.deb`, `.rpm`, `SHA256SUMS.txt`, and SLSA provenance attestations. It stages a draft GitHub Release with all assets and assembled EN/KO notes, checks every uploaded asset size and UTF-8 body, and only then publishes atomically with live read-back verification.

