# Security Policy

**English** | [한국어](SECURITY.ko.md)

## Supported Versions

Security updates are provided for the versions listed below. Users running unsupported versions are advised to upgrade.

| Version | Supported |
| --- | :---: |
| `4.0.x` | Yes |
| `3.5.x` and earlier | No |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues, pull requests, or discussions.**

Instead, please use GitHub **Private Vulnerability Reporting**:
1. Open the repository's **Security** tab → **Advisories** → **Report a vulnerability** (`https://github.com/jaeseongs95/Opermand/security/advisories/new`).
2. Provide as much relevant context as possible:
   - Affected version(s) and runtime environment (OS, Java/container version, authentication mode)
   - High-level description of the vulnerability class and potential impact
   - Minimal steps to reproduce and any suggested mitigation

## Coordinated Disclosure Process
1. **Acknowledgement**: Maintainers aim to acknowledge receipt within 5 business days.
2. **Investigation & Fix**: We validate the report privately, develop and verify a fix, and prepare a patched release.
3. **Release & Advisory**: Once the patched version is published, we issue high-level release notes recommending upgrade and, when applicable, publish a GitHub Security Advisory (GHSA) crediting the reporter (unless anonymity is requested).

## Scope Notes
- Vulnerabilities caused strictly by user-modified deployments, unsupported versions, or third-party hosts outside this repository's control may be triaged as out of scope, though we appreciate reports that help improve defensive documentation.
