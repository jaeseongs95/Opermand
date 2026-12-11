# Browser Compatibility Testing

**English** | [한국어](browser-testing.ko.md) · [README](../README.md)

Uses Java Playwright integration tests (`:opermand-server:uiPlaywrightTest`) and Node 24 Admin UI JS unit tests (`.nvmrc`) without adding runtime dependencies. Runs browser UI verification against local fixtures and live server endpoints without altering production configuration.

Specify the directory where Playwright browser binaries are cached via `PLAYWRIGHT_BROWSERS_PATH`:

```powershell
$env:PLAYWRIGHT_BROWSERS_PATH = '<engine-install-dir>'
node --test java/opermand-web/src/test/js/*.mjs
cd java
.\gradlew.bat --no-daemon :opermand-server:uiPlaywrightTest
```

If an explicitly configured browser binary fails to launch, the suite fails closed rather than silently substituting another engine. Admin UI localization, DOM controls, mobile card actions, responsive viewports, pagination, and date-range filters are verified continuously in `:opermand-web:test` and `AdminUiPlaywrightTest`.

Tests cover approval, history, command management, and ENV UI regressions across 7 viewport sizes, pagination, lists, long commands, and output scrolling. Boundaries using synthetic requests, models, and ENV responses are distinct from real server and real authentication verification.

WebKit is the Playwright test build of the engine family used by Safari, not actual macOS/iOS Safari itself. Firefox does not support `isMobile` emulation, and WebKit's mobile mode does not support wheel input. Those two engines test layout and wheel scrolling using mobile-sized viewports and touch options, while Chromium also uses the `isMobile` option. We do not claim to have verified mobile Safari touch gestures. Real mobile devices are excluded from this test run.

Official documentation: [Supported Browsers](https://playwright.dev/docs/browsers), [Mobile Emulation](https://playwright.dev/docs/emulation).

Wheel input is repeated with per-browser single-event scroll limits taken into account, checking end-of-scroll reach, content preservation, and sticky headers. Keyboard focus-preservation checks place focus first and trigger with Enter to avoid browser differences in click-induced focus.

Date-range search checks local-time boundaries of request creation date, inclusive end date, 25-hour DST end days, single-sided open ranges and range reset, inverted-range errors, combinations with search/status/target/page, and input/output preservation across tab switches and reloads. Server responses use synthetic fixtures; query verification against real stored data is performed separately after server deployment.
