# Browser Compatibility Testing

[한국어](browser-testing.ko.md) · [README](../README.md)

Uses the existing Playwright 1.62.1 and the Node test runner without adding dependencies. Runs the same browser checks across Chromium, Firefox, and WebKit against a loopback fixture without modifying product code or server settings.

Specify the directory where browser engines are installed via `PLAYWRIGHT_BROWSERS_PATH`. Windows PowerShell example:

```powershell
$env:PLAYWRIGHT_BROWSERS_PATH = '<engine-install-dir>'
node node_modules/playwright/cli.js install firefox webkit
$env:SOLID_CHROMIUM_PATH = 'C:/Program Files/Google/Chrome/Application/chrome.exe'
$env:UI_TEST_RESULTS = '<test-results-dir>'
node test/browser/run.mjs all
```

To run a single engine, specify `chromium`, `firefox`, or `webkit` instead of `all`. The existing `npm run test:browser` retains Chromium as default and also lets you choose an engine via `UI_TEST_BROWSER`. If a specified engine fails to launch or run, it is recorded as a failure rather than falling back to another engine. The results directory records per-engine version, executable path, exit code, test totals, raw logs, and screenshots.

Tests cover approval, history, command management, and ENV UI regressions across 7 viewport sizes, pagination, lists, long commands, and output scrolling. Boundaries using synthetic requests, models, and ENV responses are distinct from real server and real authentication verification.

WebKit is the Playwright test build of the engine family used by Safari, not actual macOS/iOS Safari itself. Firefox does not support `isMobile` emulation, and WebKit's mobile mode does not support wheel input. Those two engines test layout and wheel scrolling using mobile-sized viewports and touch options, while Chromium also uses the `isMobile` option. We do not claim to have verified mobile Safari touch gestures. Real mobile devices are excluded from this test run.

Official documentation: [Supported Browsers](https://playwright.dev/docs/browsers), [Mobile Emulation](https://playwright.dev/docs/emulation).

Wheel input is repeated with per-browser single-event scroll limits taken into account, checking end-of-scroll reach, content preservation, and sticky headers. Keyboard focus-preservation checks place focus first and trigger with Enter to avoid browser differences in click-induced focus.

Date-range search checks local-time boundaries of request creation date, inclusive end date, 25-hour DST end days, single-sided open ranges and range reset, inverted-range errors, combinations with search/status/target/page, and input/output preservation across tab switches and reloads. Server responses use synthetic fixtures; query verification against real stored data is performed separately after server deployment.
