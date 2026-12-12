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

Optional headless Chromium Admin UI integration suite (requires a local Playwright browser cache):

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

## Dependency Verification Metadata

`java/gradle/verification-metadata.xml` verifies signatures, and it also pins a sha256 checksum for every artifact the build resolves: the build plugin classpath and every module's compile, runtime and test dependencies. Gradle checks signature files again on online builds; when one of those requests fails (for example HTTP 429 from Maven Central), the checksum lets the build verify the artifact instead of failing verification. When you add or upgrade a dependency or a Gradle plugin, refresh the checksums by running the tasks CI runs, and compare each new value with the hash its repository publishes before committing:

```bash
cd java
./gradlew --no-daemon --write-verification-metadata sha256 check checkDependencyLicenses jacocoRootReport :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
```
