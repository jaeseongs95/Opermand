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
