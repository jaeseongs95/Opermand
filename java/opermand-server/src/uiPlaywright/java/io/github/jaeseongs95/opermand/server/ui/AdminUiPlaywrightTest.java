package io.github.jaeseongs95.opermand.server.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ColorScheme;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.journal.ClaimResult;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.session.AdminSessionFamily;
import io.github.jaeseongs95.opermand.app.session.AdminSessionRevocationReason;
import io.github.jaeseongs95.opermand.app.session.AdminSessionStore;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionFailure;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StartAuthority;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.web.admin.DesktopAdminPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckStatus;
import io.github.jaeseongs95.opermand.web.admin.ReleaseUpdatePort;
import io.github.jaeseongs95.opermand.web.security.OidcAdminAuthMethod;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * {@code }: Real headless Chromium Playwright UI tests driven end-to-end
 * against a live {@link PortalServerApplication} behind an embedded TLS reverse proxy.
 */
@VeridgerKind("UI")
class AdminUiPlaywrightTest {

    private static final String MCP_TOKEN = "mcp-playwright-secret-token-01";
    private static final String ADMIN_TOKEN = "adm-playwright-secret-token-01";
    private static final String CUSTOM_SOURCE_URL = "https://github.com/jaeseongs95/Opermand/tree/v3.0.0-custom";

    private static final String PROFILES_TOML = """
        [[profiles]]
        name = "alpha_ro"
        host = "alpha.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = true

        [[profiles]]
        name = "alpha_rw"
        host = "alpha.internal"
        port = 22
        user = "ops"
        auth = "password"
        trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        readOnly = false
        """;

    private static final String TARGETS_JSON = "[{\"id\":\"alpha\",\"readProfile\":\"alpha_ro\",\"writeProfile\":\"alpha_rw\"}]";

    @VeridgerCase("SSH_PORTAL-TC-UI-0250")
    @Test
    @DisplayName("exercises token login, pre-auth modules, device tokens, reconciliation banners & actions, and footer source URL in real Chromium")
    void exercisesTokenModeAndAdminWorkflowsEndToEnd(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-token");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        try (LoopbackTlsProxy proxy = LoopbackTlsProxy.start(root.resolve("proxy-token.p12"))) {
            Map<String, Object> tokenProps = baseProps(dataDir, profiles, "token", proxy.origin(), CUSTOM_SOURCE_URL, "ui_tok_" + System.nanoTime());
            tokenProps.put("opermand.desktop.enabled", "true");
            try (PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
                new String[0],
                tokenProps,
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0, "spring.main.allow-bean-definition-overriding", "true"),
                new Class<?>[0],
                new Class<?>[]{StubDesktopAdminConfig.class}
            )) {
            proxy.forwardTo(portal.adminPort());
            StubDesktopBackend desktopBackend = portal.admin().getBean(StubDesktopBackend.class);

            // Seed one pending command and 26 unknown operations (26/32 = 81.25% >= 80% warning threshold)
            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            OperationJournal journal = portal.parent().getBean(OperationJournal.class);
            ClaimStore claimStore = portal.parent().getBean(ClaimStore.class);
            ConcurrencyLimits limits = portal.parent().getBean(ConcurrencyLimits.class);
            Digester digester = portal.parent().getBean(Digester.class);
            Clock clock = portal.parent().getBean(Clock.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(configuredTargets.entries().getFirst().id())).target();
            TransactionTemplate writeTx = new TransactionTemplate(portal.parent().getBean(PlatformTransactionManager.class));

            submitPendingCommand(intake, digester, resolved, "ui-pending-key-0001", "uname -a");

            try (Playwright playwright = Playwright.create();
                 Browser browser = launchChromium(playwright);
                 BrowserContext context = browser.newContext(new Browser.NewContextOptions().setIgnoreHTTPSErrors(true).setLocale("en-US"));
                 Page page = context.newPage()) {
                List<String> pageErrors = new ArrayList<>();
                Map<String, Integer> moduleStatuses = new LinkedHashMap<>();
                page.onPageError(pageErrors::add);
                page.onResponse(res -> {
                    String path = URI.create(res.url()).getPath();
                    if (Set.of("/app.js", "/assets/api.js", "/assets/i18n.js", "/assets/views.js", "/assets/styles.css").contains(path)) {
                        moduleStatuses.put(path, res.status());
                    }
                });

                String screenshotDirProp = System.getProperty("portal.test.ui.screenshotDir");
                Path screenshotDir = (screenshotDirProp != null && !screenshotDirProp.isBlank())
                    ? Path.of(screenshotDirProp)
                    : null;
                if (screenshotDir != null) {
                    Files.createDirectories(screenshotDir);
                }

                // pre-auth modules return 200 and /login?error renders refusal text without setting a session cookie
                Response errorRes = Objects.requireNonNull(page.navigate(proxy.origin() + "/login?error=access_denied"), "navigation response");
                assertThat(errorRes.status()).isEqualTo(200);
                Locator loginAlert = page.locator("#view-root [role='alert']");
                loginAlert.waitFor();
                assertThat(loginAlert.textContent()).contains("Authentication failed");
                assertThat(context.cookies(proxy.origin())).isEmpty();
                assertThat(moduleStatuses).containsEntry("/app.js", 200)
                    .containsEntry("/assets/api.js", 200)
                    .containsEntry("/assets/i18n.js", 200)
                    .containsEntry("/assets/views.js", 200)
                    .containsEntry("/assets/styles.css", 200);
                if (screenshotDir != null) {
                    page.setViewportSize(1280, 900);
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("01-login-error.png")));
                }

                // Footer AGPL source link points to configured BRIDGE_SOURCE_URL
                Locator footerLink = page.locator("#source-offer-link");
                assertThat(footerLink.textContent()).isEqualTo("Source code (AGPL-3.0-or-later)");
                assertThat(footerLink.getAttribute("href")).isEqualTo(CUSTOM_SOURCE_URL);

                // Sign in cleanly when unknownCount === 0: reconciliation link/banner hidden, /reconciliation restores link cleanly
                page.navigate(proxy.origin() + "/");
                page.locator("#login-token-input").fill(ADMIN_TOKEN);
                page.locator("#token-login-submit").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();
                assertThat(page.locator("#sidebar").isVisible()).isTrue();
                assertThat(page.locator("#nav-reconciliation-link").isVisible()).isFalse();
                assertThat(page.locator("#reconciliation-banner").isVisible()).isFalse();

                page.navigate(proxy.origin() + "/reconciliation");
                page.locator("h1", new Page.LocatorOptions().setHasText("Unknown Operations Reconciliation")).waitFor();
                page.locator("#view-root", new Page.LocatorOptions().setHasText("Unknown operations: 0 / 32")).waitFor();
                assertThat(page.locator("#nav-reconciliation-link").isVisible()).isTrue();
                assertThat(page.locator("#nav-reconciliation-link").getAttribute("aria-current")).isEqualTo("page");
                page.locator("nav a[href='/']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();
                assertThat(page.locator("#nav-reconciliation-link").isVisible()).isFalse();

                // Now seed 26 unknown operations and reload Work view
                for (int i = 1; i <= 26; i++) {
                    seedUnknownCommand(intake, journal, claimStore, limits, digester, clock, writeTx, resolved, "ui-unknown-key-" + String.format("%04d", i));
                }
                page.reload();
                page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();
                Locator pendingCommand = page.locator("#view-root pre.code-block", new Page.LocatorOptions().setHasText("uname -a"));
                pendingCommand.waitFor();
                assertThat(pendingCommand.textContent()).contains("uname -a");
                assertThat(context.cookies(proxy.origin())).anySatisfy(c -> assertThat(c.name).isEqualTo("__Host-portal-admin"));
                assertThat(page.locator("#view-root h2", new Page.LocatorOptions().setHasText("Recent Requests")).count()).isZero();
                page.locator("#nav-reconciliation-link").waitFor();
                assertThat(page.locator("#nav-reconciliation-link").isVisible()).isTrue();
                if (screenshotDir != null) {
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("02-work-light.png")).setFullPage(true));
                }

                // Verify Work inspector Escape-to-close if inspect/copy control is opened, or open via source if present
                // 26/32 (81.25%) triggers warning banner linking to /reconciliation
                Locator recBanner = page.locator("#reconciliation-banner");
                recBanner.waitFor();
                assertThat(recBanner.isVisible()).isTrue();
                assertThat(recBanner.textContent()).contains("Warning: 26/32");

                // Saturate to 32/32 and reload -> saturated banner
                for (int i = 27; i <= 32; i++) {
                    seedUnknownCommand(intake, journal, claimStore, limits, digester, clock, writeTx, resolved, "ui-unknown-key-" + String.format("%04d", i));
                }
                page.reload();
                recBanner.waitFor();
                assertThat(recBanner.textContent()).contains("Blocked: 32/32");

                // Follow banner link to /reconciliation, reconcile one item via non-blocking inline confirm
                page.locator("#reconciliation-banner a[href='/reconciliation']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Unknown Operations Reconciliation")).waitFor();
                Locator recSummary = page.locator("#view-root p", new Page.LocatorOptions().setHasText("Unknown operations: 32 / 32"));
                recSummary.waitFor();
                assertThat(recSummary.textContent()).contains("BLOCKED / SATURATED");
                page.locator("#view-root table tbody tr").first().waitFor();

                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Confirm completed")).first().click();
                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Confirm").setExact(true)).click();
                page.locator(".alert.success").waitFor();
                page.locator("#view-root p", new Page.LocatorOptions().setHasText("Unknown operations: 31 / 32")).waitFor();
                page.locator("#reconciliation-banner-text", new Page.LocatorOptions().setHasText("Warning: 31/32")).waitFor();
                assertThat(recBanner.textContent()).contains("Warning: 31/32");

                // Issue device token (shown once with copy button), reload hides plaintext token, then revoke
                page.locator("nav a[href='/devices']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Device Tokens")).waitFor();
                Locator deviceGuide = page.locator("#view-root .info-guide");
                assertThat(deviceGuide.isVisible()).isTrue();
                assertThat(deviceGuide.textContent()).contains("opermand-client").contains("pdt1.");
                if (screenshotDir != null) {
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("07-devices-light.png")).setFullPage(true));
                }
                page.locator("#device-name-input").fill("ui-laptop-1");
                page.locator("#issue-device-btn").click();
                Locator issuedCode = page.locator("#issued-device-token code");
                issuedCode.waitFor();
                assertThat(issuedCode.textContent()).startsWith("pdt1.");
                assertThat(page.locator("#issued-device-token button").count()).isEqualTo(1);

                page.reload();
                page.locator("h1", new Page.LocatorOptions().setHasText("Device Tokens")).waitFor();
                Locator devicesBody = page.locator("table tbody");
                devicesBody.waitFor();
                assertThat(page.locator("#issued-device-token").count()).isZero();
                assertThat(devicesBody.textContent()).contains("ui-laptop-1").contains("Active");

                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Revoke")).first().click();
                page.locator("table tbody td", new Page.LocatorOptions().setHasText("Revoked")).waitFor();

                // Exercise /history date filters, command preview column, inspect + Escape focus return, /servers, /bridge, /preferences
                List<String> unexpectedConsoleErrors = new ArrayList<>();
                List<String> unexpectedHttpErrors = new ArrayList<>();
                page.onConsoleMessage(msg -> {
                    if ("error".equals(msg.type())) {
                        unexpectedConsoleErrors.add(msg.text());
                    }
                });
                page.onResponse(res -> {
                    String path = URI.create(res.url()).getPath();
                    if (res.status() >= 400) {
                        unexpectedHttpErrors.add(res.status() + " " + path);
                    }
                });

                page.locator("nav a[href='/history']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Operation History")).waitFor();
                page.locator("input[type='date']").first().waitFor();
                page.locator("table thead th", new Page.LocatorOptions().setHasText("Command / Path")).waitFor();
                Locator inspectBtn = page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Inspect")).first();
                inspectBtn.click();
                Locator inspector = page.locator("#view-root section.inspector-panel");
                inspector.locator("pre.code-block").waitFor();
                page.keyboard().press("Escape");
                assertThat(page.locator("#view-root section.inspector-panel").count()).isZero();
                if (screenshotDir != null) {
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("03-history-light.png")).setFullPage(true));
                }

                page.locator("nav a[href='/servers']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Servers, Command Policy & Capacity")).waitFor();
                page.locator("#servers-panel-targets .target-manage-grid").waitFor();
                assertThat(page.locator("#servers-tab-targets").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.locator("#servers-panel-targets").isVisible()).isTrue();
                assertThat(page.locator("#servers-panel-policy").isVisible()).isFalse();

                // End-to-end UI flow: Attach new SSH server -> Toggle -> Edit -> Test Connection -> Detach
                page.locator("#target-add-btn").click();
                page.locator("#target-manage-form").waitFor();
                page.locator("#tm-id").fill("edge-ui-1");
                page.locator("#tm-display").fill("Edge UI Node");
                page.locator("#tm-host").fill("127.0.0.1");
                page.locator("#tm-port").fill("1");
                page.locator("#tm-user").fill("ops");
                page.locator("#tm-auth").selectOption("password");
                page.locator("#tm-pin").fill("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU");
                page.locator("#tm-password").fill("edge-ui-secret");
                page.locator("#tm-submit-btn").click();
                page.locator("[data-target-card='edge-ui-1']").waitFor();

                // Toggle disable & verify badge updates cleanly
                page.locator("[data-target-action='toggle'][data-target-id='edge-ui-1']").click();
                page.locator("[data-target-card='edge-ui-1'] .status-pill", new Page.LocatorOptions().setHasText("disabled")).waitFor();

                // Connection test against closed port 127.0.0.1:1 surfaces unreachable banner cleanly without HTTP error
                page.locator("[data-target-action='test'][data-target-id='edge-ui-1']").click();
                page.locator("[data-target-card='edge-ui-1'] .target-test-slot .alert").waitFor();

                // Edit display name & re-enable
                page.locator("[data-target-action='edit'][data-target-id='edge-ui-1']").click();
                page.locator("#tm-display").fill("Edge UI Node v2");
                page.locator("#tm-enabled").check();
                page.locator("#tm-submit-btn").click();
                page.locator("[data-target-card='edge-ui-1']", new Page.LocatorOptions().setHasText("Edge UI Node v2")).waitFor();

                // Two-step detach removes card
                page.locator("[data-target-action='detach'][data-target-id='edge-ui-1']").click();
                page.locator("[data-target-action='confirm-detach'][data-target-id='edge-ui-1']").click();
                page.waitForCondition(() -> page.locator("[data-target-card='edge-ui-1']").count() == 0);

                // Verify keyboard roving tabindex navigation across /servers tabs
                page.locator("#servers-tab-targets").focus();
                page.keyboard().press("ArrowRight");
                assertThat(page.locator("#servers-tab-policy").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.locator("#servers-panel-policy").isVisible()).isTrue();
                page.keyboard().press("End");
                assertThat(page.locator("#servers-tab-desktop").getAttribute("aria-selected")).isEqualTo("true");
                page.keyboard().press("ArrowRight");
                assertThat(page.locator("#servers-tab-targets").getAttribute("aria-selected")).isEqualTo("true");
                page.keyboard().press("ArrowLeft");
                assertThat(page.locator("#servers-tab-desktop").getAttribute("aria-selected")).isEqualTo("true");
                page.keyboard().press("Home");
                assertThat(page.locator("#servers-tab-targets").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.evaluate("document.activeElement?.id")).isEqualTo("servers-tab-targets");

                page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Command Policy")).click();
                assertThat(page.locator("#servers-tab-policy").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.locator("#servers-panel-policy").isVisible()).isTrue();
                assertThat(page.locator("#servers-panel-targets").isVisible()).isFalse();

                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add rule for alpha")).click();
                page.locator("details.command-import summary").click();
                page.locator("details.command-import textarea").fill("uptime && uname -a");
                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Extract command names")).click();
                page.locator("details.command-import .command-import-candidates input[type='checkbox']").first().waitFor();
                if (screenshotDir != null) {
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("04-servers-light.png")).setFullPage(true));
                }

                page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Capacity")).click();
                assertThat(page.locator("#servers-panel-capacity").isVisible()).isTrue();
                assertThat(page.locator("#servers-panel-policy").isVisible()).isFalse();
                page.locator("#servers-panel-capacity .capacity-live-cell", new Page.LocatorOptions().setHasText("Queued")).first().waitFor();
                assertThat(page.locator("#servers-panel-capacity").textContent()).contains("Running");
                page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Remote Desktop")).click();
                assertThat(page.locator("#servers-panel-desktop").isVisible()).isTrue();
                assertThat(page.locator("#servers-panel-policy").isVisible()).isFalse();
                assertThat(page.locator("#servers-tab-agent-cli").count()).isZero();
                assertThat(page.locator("#servers-panel-agent-cli").count()).isZero();

                // Exercise Remote Desktop open/status/observe/keydown/close and active-session locks against the live DesktopAdminController
                Locator deskPanel = page.locator("#servers-panel-desktop");
                Locator deskTarget = deskPanel.locator("select").first();
                Locator deskOpenBtn = deskPanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Open session"));
                Locator deskStatusBtn = deskPanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Check status"));
                Locator deskObserveBtn = deskPanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Refresh frame"));
                Locator deskCloseBtn = deskPanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Close session"));
                deskOpenBtn.click();
                page.waitForCondition(() -> page.locator("#topbar-lang").isDisabled());
                assertThat(deskTarget.isDisabled()).isTrue();
                assertThat(deskOpenBtn.isDisabled()).isTrue();
                assertThat(deskStatusBtn.isDisabled()).isFalse();
                deskStatusBtn.click();
                page.waitForCondition(() -> desktopBackend.calls().contains("status"));
                assertThat(deskPanel.textContent()).contains("ready");
                deskObserveBtn.click();
                Locator deskCanvas = deskPanel.locator(".desktop-canvas-wrap");
                deskCanvas.waitFor();
                assertThat(deskCanvas.getAttribute("aria-describedby")).isEqualTo("desktop-canvas-hint");
                deskCanvas.focus();
                page.keyboard().press("Control+c");
                page.waitForCondition(() -> !desktopBackend.inputBodies().isEmpty() && !deskCloseBtn.isDisabled());
                assertThat(desktopBackend.inputBodies().getFirst()).contains("\"type\":\"key\"").contains("65507");
                // WCAG 2.1.2 keyboard exit: Escape shifts focus out of canvasWrap to Close session without trapping
                page.keyboard().press("Escape");
                assertThat((String) page.evaluate("() => document.activeElement?.textContent")).isEqualTo("Close session");
                deskCanvas.focus();
                page.keyboard().press("Tab");
                assertThat((Boolean) page.evaluate("() => !document.activeElement?.classList?.contains('desktop-canvas-wrap')")).isTrue();
                deskCloseBtn.click();
                page.waitForCondition(() -> !page.locator("#topbar-lang").isDisabled());
                assertThat(deskTarget.isDisabled()).isFalse();
                assertThat(deskOpenBtn.isDisabled()).isFalse();
                assertThat(desktopBackend.calls()).contains("open", "status", "observe", "input", "close");
                assertThat(desktopBackend.derivedOwnerIds()).isNotEmpty().allSatisfy(id -> assertThat(id).startsWith("admin:"));

                page.locator("nav a[href='/bridge']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Bridge Environment")).waitFor();
                page.locator("h2.env-section-title", new Page.LocatorOptions().setHasText("Editable Settings")).waitFor();
                assertThat(page.locator("#env-tab-general").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.locator("#env-panel-general").isVisible()).isTrue();
                assertThat(page.locator("#env-panel-security").isVisible()).isFalse();
                page.locator("#env-tab-general").focus();
                page.keyboard().press("ArrowRight");
                assertThat(page.locator("#env-tab-security").getAttribute("aria-selected")).isEqualTo("true");
                assertThat(page.locator("#env-panel-security").isVisible()).isTrue();
                page.locator("#env-tab-general").click();
                Locator displayNameField = page.locator("label.field", new Page.LocatorOptions().setHasText("BRIDGE_DISPLAY_NAME")).locator("input");
                displayNameField.fill("Playwright Managed Portal");
                page.locator("label.inline-check input[type='checkbox']").check();
                page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Save")).click();
                page.locator(".alert.success").waitFor();

                // Verify Dark Mode WCAG AA primary button contrast and Light override under dark OS emulation
                page.locator("nav a[href='/preferences']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Preferences")).waitFor();
                page.locator("#pref-theme").selectOption("dark");
                double primaryContrast = ((Number) page.evaluate("""
                    () => {
                      const probe = document.createElement('button');
                      probe.className = 'btn';
                      probe.textContent = 'Save';
                      document.body.appendChild(probe);
                      const cs = getComputedStyle(probe);
                      const parseRgb = str => str.match(/\\d+(\\.\\d+)?/g).slice(0, 3).map(Number);
                      const lum = ([r, g, b]) => {
                        const ch = [r, g, b].map(v => {
                          v /= 255;
                          return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
                        });
                        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
                      };
                      const fg = lum(parseRgb(cs.color));
                      const bg = lum(parseRgb(cs.backgroundColor));
                      probe.remove();
                      return (Math.max(fg, bg) + 0.05) / (Math.min(fg, bg) + 0.05);
                    }
                    """)).doubleValue();
                assertThat(primaryContrast).isGreaterThanOrEqualTo(4.5);
                double darkHoverContrast = ((Number) page.evaluate("""
                    () => {
                      const parseRgb = str => str.match(/\\d+(\\.\\d+)?/g).slice(0, 3).map(Number);
                      const lum = ([r, g, b]) => {
                        const ch = [r, g, b].map(v => {
                          v /= 255;
                          return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
                        });
                        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
                      };
                      const probe = document.createElement('button');
                      probe.className = 'btn';
                      probe.style.backgroundColor = 'var(--accent-btn-hover)';
                      probe.textContent = 'Save';
                      document.body.appendChild(probe);
                      const cs = getComputedStyle(probe);
                      const fg = lum(parseRgb(cs.color));
                      const bg = lum(parseRgb(cs.backgroundColor));
                      probe.remove();
                      return (Math.max(fg, bg) + 0.05) / (Math.min(fg, bg) + 0.05);
                    }
                    """)).doubleValue();
                assertThat(darkHoverContrast).as("dark mode --accent-btn-hover contrast").isGreaterThanOrEqualTo(4.5);
                page.locator("nav a[href='/bridge']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Bridge Environment")).waitFor();
                page.locator("#env-tab-general .env-tab-count").waitFor(new com.microsoft.playwright.Locator.WaitForOptions().setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                double darkTabCountContrast = ((Number) page.evaluate("""
                    () => {
                      const badge = document.querySelector('#env-tab-general .env-tab-count');
                      const parseRgb = str => str.match(/\\d+(\\.\\d+)?/g).slice(0, 3).map(Number);
                      const lum = ([r, g, b]) => {
                        const ch = [r, g, b].map(v => {
                          v /= 255;
                          return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
                        });
                        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
                      };
                      const cs = getComputedStyle(badge);
                      const fg = lum(parseRgb(cs.color));
                      const bg = lum(parseRgb(cs.backgroundColor));
                      return (Math.max(fg, bg) + 0.05) / (Math.min(fg, bg) + 0.05);
                    }
                    """)).doubleValue();
                assertThat(darkTabCountContrast).as("dark mode active .env-tab-count contrast").isGreaterThanOrEqualTo(4.5);
                page.locator("nav a[href='/preferences']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Preferences")).waitFor();
                if (screenshotDir != null) {
                    page.locator("nav a[href='/']").click();
                    page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();
                    page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("05-work-dark.png")).setFullPage(true));
                    page.locator("nav a[href='/preferences']").click();
                    page.locator("h1", new Page.LocatorOptions().setHasText("Preferences")).waitFor();
                }

                // Emulate OS dark color scheme while selecting explicit Light theme -> body stays light
                page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
                page.locator("#pref-theme").selectOption("light");
                Boolean lightBgConfirmed = (Boolean) page.evaluate("""
                    () => {
                      const m = getComputedStyle(document.body).backgroundColor.match(/\\d+/g).slice(0, 3).map(Number);
                      return m[0] > 200 && m[1] > 200 && m[2] > 200;
                    }
                    """);
                assertThat(lightBgConfirmed).as("explicit light theme stays light under dark OS").isTrue();
                page.locator("nav a[href='/bridge']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Bridge Environment")).waitFor();
                page.locator("#env-tab-general .env-tab-count").waitFor(new com.microsoft.playwright.Locator.WaitForOptions().setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
                double lightTabCountContrast = ((Number) page.evaluate("""
                    () => {
                      const badge = document.querySelector('#env-tab-general .env-tab-count');
                      const parseRgb = str => str.match(/\\d+(\\.\\d+)?/g).slice(0, 3).map(Number);
                      const lum = ([r, g, b]) => {
                        const ch = [r, g, b].map(v => {
                          v /= 255;
                          return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
                        });
                        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
                      };
                      const cs = getComputedStyle(badge);
                      const fg = lum(parseRgb(cs.color));
                      const bg = lum(parseRgb(cs.backgroundColor));
                      return (Math.max(fg, bg) + 0.05) / (Math.min(fg, bg) + 0.05);
                    }
                    """)).doubleValue();
                assertThat(lightTabCountContrast).as("light mode active .env-tab-count contrast").isGreaterThanOrEqualTo(4.5);
                page.locator("nav a[href='/preferences']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Preferences")).waitFor();
                page.locator("#pref-theme").selectOption("system");
                page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));

                page.locator("#topbar-lang").selectOption("ko");
                page.locator("nav a[href='/preferences']").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("화면 설정")).waitFor();

                for (int[] vp : new int[][]{{1280, 900}, {1123, 914}, {640, 360}, {390, 844}, {360, 640}, {320, 640}}) {
                    page.setViewportSize(vp[0], vp[1]);
                    for (String route : List.of("/", "/history", "/servers", "/devices", "/sessions", "/oauth", "/reconciliation", "/bridge", "/updates", "/preferences")) {
                        page.locator("nav a[href='" + route + "']").click();
                        page.locator("#view-root h1").waitFor();
                        page.waitForFunction("() => document.querySelectorAll('#view-root .loading-state').length === 0");
                        if ("/sessions".equals(route)) {
                            page.locator("#active-sessions-table tbody tr").first().waitFor();
                        }
                        Boolean noOverflow = (Boolean) page.evaluate("() => document.documentElement.scrollWidth <= window.innerWidth");
                        assertThat(noOverflow).as("no horizontal overflow on %s at %dx%d", route, vp[0], vp[1]).isTrue();
                        if (vp[0] == 1280 && "/bridge".equals(route)) {
                            page.setViewportSize(1280, 500);
                            assertThat(page.locator(".env-sticky-bar").count())
                                .as(".env-sticky-bar must exist on /bridge at 1280x500")
                                .isGreaterThan(0);
                            assertThat(page.locator(".env-control").count())
                                .as(".env-control elements must exist on /bridge at 1280x500")
                                .isGreaterThan(0);
                            Boolean focusClearOfStickyBar = (Boolean) page.evaluate("""
                                () => {
                                  const sticky = document.querySelector('.env-sticky-bar');
                                  const controls = Array.from(document.querySelectorAll('.env-control'));
                                  if (!sticky || controls.length === 0) return false;
                                  const target = controls[controls.length - 1];
                                  target.focus();
                                  target.scrollIntoView({ block: 'nearest' });
                                  const c = target.getBoundingClientRect();
                                  const s = sticky.getBoundingClientRect();
                                  return c.bottom <= s.top || c.top >= s.bottom;
                                }
                                """);
                            assertThat(focusClearOfStickyBar)
                                .as("focused .env-control must not be obscured by .env-sticky-bar at 1280x500")
                                .isTrue();
                            page.setViewportSize(vp[0], vp[1]);
                        }
                        if (screenshotDir != null && vp[0] == 390 && "/".equals(route)) {
                            page.locator("#view-root pre.code-block").first().waitFor();
                            page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("06-work-mobile-ko.png")));
                        }
                        if (screenshotDir != null && vp[0] == 1280 && "/sessions".equals(route)) {
                            page.screenshot(new Page.ScreenshotOptions().setPath(screenshotDir.resolve("07-sessions-ko.png")).setFullPage(true));
                        }
                    }
                }

                assertThat(unexpectedConsoleErrors).isEmpty();
                assertThat(unexpectedHttpErrors).isEmpty();
                assertThat(pageErrors).isEmpty();

                // Verify real backend HTTP 410/409/404 desktop error contracts via live DesktopAdminController + AdminExceptionHandler
                desktopBackend.enableErrorSequence();
                try (Page deskErrPage = context.newPage()) {
                    List<String> deskErrPageErrors = new ArrayList<>();
                    List<Integer> observedDesktopStatusCodes = new ArrayList<>();
                    deskErrPage.onPageError(deskErrPageErrors::add);
                    deskErrPage.onResponse(res -> {
                        if ("/api/desktop/status".equals(URI.create(res.url()).getPath())) {
                            observedDesktopStatusCodes.add(res.status());
                        }
                    });

                    deskErrPage.navigate(proxy.origin() + "/servers?tab=desktop");
                    Locator errPanel = deskErrPage.locator("#servers-panel-desktop");
                    Locator errTarget = errPanel.locator("select").first();
                    Locator errOpen = errPanel.locator("button").nth(0);
                    Locator errStatus = errPanel.locator("button").nth(1);
                    errOpen.waitFor();

                    // HTTP 410 DESKTOP_EXPIRED, HTTP 409 DESKTOP_STALE_LEASE, and HTTP 404 DESKTOP_NOT_FOUND unlock controls and preserve panel
                    for (int i = 0; i < 3; i++) {
                        errOpen.click();
                        deskErrPage.waitForCondition(() -> deskErrPage.locator("#topbar-lang").isDisabled());
                        assertThat(errTarget.isDisabled()).isTrue();
                        assertThat(errOpen.isDisabled()).isTrue();

                        errStatus.click();
                        deskErrPage.waitForCondition(() -> !deskErrPage.locator("#topbar-lang").isDisabled());
                        assertThat(errTarget.isDisabled()).isFalse();
                        assertThat(errOpen.isDisabled()).isFalse();
                        assertThat(errStatus.isDisabled()).isTrue();
                        assertThat(errOpen.isVisible()).isTrue();
                    }

                    assertThat(observedDesktopStatusCodes).containsExactly(410, 409, 404);
                    assertThat(deskErrPageErrors).isEmpty();
                }
            }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0251")
    @Test
    @DisplayName("renders OIDC login button without session cookies and falls back footer URL to version tag when BRIDGE_SOURCE_URL is blank")
    void exercisesOidcLoginScreenAndDefaultFooterFallback(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-oidc");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        try (LoopbackTlsProxy proxy = LoopbackTlsProxy.start(root.resolve("proxy-oidc.p12"))) {
            Map<String, Object> props = baseProps(dataDir, profiles, "oidc", proxy.origin(), "", "ui_oidc_" + System.nanoTime());
            props.put("bridge.oidc.issuer", "https://idp.example");
            props.put("bridge.oidc.client.id", "opermand-ui-client");
            props.put("bridge.oidc.client.secret", "opermand-ui-client-secret");
            props.put("bridge.oidc.owner.subject", "owner-sub-ui");

            try (PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
                new String[0],
                props,
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                new Class<?>[0],
                new Class<?>[]{OidcStubRegistrationConfig.class}
            )) {
                proxy.forwardTo(portal.adminPort());

                try (Playwright playwright = Playwright.create();
                     Browser browser = launchChromium(playwright)) {
                    try (BrowserContext context = browser.newContext(new Browser.NewContextOptions().setIgnoreHTTPSErrors(true).setLocale("en-US"));
                         Page page = context.newPage()) {
                        List<String> pageErrors = new ArrayList<>();
                        page.onPageError(pageErrors::add);

                        page.navigate(proxy.origin() + "/");
                        Locator oidcBtn = page.locator("#oidc-login-link");
                        oidcBtn.waitFor();
                        assertThat(oidcBtn.getAttribute("href")).isEqualTo("/oauth2/authorization/oidc");
                        assertThat(oidcBtn.textContent()).isEqualTo("Sign in with OIDC");
                        assertThat(context.cookies(proxy.origin())).isEmpty();

                        // fallback URL when BRIDGE_SOURCE_URL is blank
                        Locator footerLink = page.locator("#source-offer-link");
                        assertThat(footerLink.textContent()).isEqualTo("Source code (AGPL-3.0-or-later)");
                        assertThat(footerLink.getAttribute("href")).contains("https://github.com/jaeseongs95/Opermand/tree/");
                        assertThat(page.locator("#sidebar").isVisible()).isFalse();
                        assertThat(pageErrors).isEmpty();
                    }
                    try (BrowserContext koContext = browser.newContext(new Browser.NewContextOptions().setIgnoreHTTPSErrors(true).setLocale("ko-KR"));
                         Page koPage = koContext.newPage()) {
                        List<String> koErrors = new ArrayList<>();
                        koPage.onPageError(koErrors::add);

                        koPage.navigate(proxy.origin() + "/");
                        Locator koOidcBtn = koPage.locator("#oidc-login-link");
                        koOidcBtn.waitFor();
                        assertThat(koOidcBtn.textContent()).isEqualTo("OIDC로 로그인");
                        assertThat(koPage.locator("#topbar-lang").inputValue()).isEqualTo("auto");

                        koPage.locator("#topbar-lang").selectOption("en");
                        assertThat(koOidcBtn.textContent()).isEqualTo("Sign in with OIDC");
                        assertThat(koErrors).isEmpty();
                    }
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0252")
    @Test
    @DisplayName("persists rotating browser session across real server restart, enforces TTL policy & revoke-all, and keeps mobile /history responsive")
    void persistsBrowserSessionAcrossRestartEnforcesPolicyRevokeAndMobileHistory(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-persist");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);
        String fileDbUrl = "jdbc:h2:file:" + root.resolve("shared-db/opermand").toAbsolutePath().toString().replace("\\", "/");

        try (LoopbackTlsProxy proxy = LoopbackTlsProxy.start(root.resolve("proxy-persist.p12"));
             Playwright playwright = Playwright.create();
             Browser browser = launchChromium(playwright);
             BrowserContext context = browser.newContext(new Browser.NewContextOptions().setIgnoreHTTPSErrors(true).setLocale("en-US"));
             Page page = context.newPage()) {

            Map<String, Object> props = new LinkedHashMap<>(
                baseProps(dataDir, profiles, "token", proxy.origin(), CUSTOM_SOURCE_URL, "unused")
            );
            props.put("spring.datasource.url", fileDbUrl);

            String cookieBeforeRestart;
            try (PortalServerApplication.RunningPortal portal1 = new PortalServerApplication().start(
                new String[0],
                props,
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                new Class<?>[0],
                new Class<?>[0]
            )) {
                proxy.forwardTo(portal1.adminPort());

                // Seed operations so /history renders populated rows + inspector on mobile viewports
                OperationIntake intake = portal1.parent().getBean(OperationIntake.class);
                Digester digester = portal1.parent().getBean(Digester.class);
                ConfiguredTargets configuredTargets = portal1.parent().getBean(ConfiguredTargets.class);
                TargetSource targetSource = portal1.parent().getBean(TargetSource.class);
                ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(configuredTargets.entries().getFirst().id())).target();
                submitPendingCommand(intake, digester, resolved, "mobile-hist-key-0001", "journalctl -u opermand --no-pager -n 200");
                submitPendingCommand(intake, digester, resolved, "mobile-hist-key-0002", "systemctl status opermand.service --full");

                page.navigate(proxy.origin() + "/");
                page.locator("#login-token-input").fill(ADMIN_TOKEN);
                page.locator("#token-login-submit").click();
                page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();

                // Verify mobile /history at 390x844 and 360x780 with populated rows + open inspector
                for (int[] vp : new int[][]{{390, 844}, {360, 780}}) {
                    page.setViewportSize(vp[0], vp[1]);
                    page.navigate(proxy.origin() + "/history");
                    page.locator("h1", new Page.LocatorOptions().setHasText("Operation History")).waitFor();
                    page.locator("#view-root table.responsive-table tbody td[data-label]").first().waitFor();
                    assertThat((Boolean) page.evaluate("() => document.documentElement.scrollWidth <= window.innerWidth"))
                        .as("mobile /history table zero overflow at %dx%d", vp[0], vp[1]).isTrue();

                    page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Inspect")).first().click();
                    page.locator("#view-root section.inspector-panel pre.code-block").waitFor();
                    assertThat((Boolean) page.evaluate("() => document.documentElement.scrollWidth <= window.innerWidth"))
                        .as("mobile /history inspector zero overflow at %dx%d", vp[0], vp[1]).isTrue();
                    page.keyboard().press("Escape");
                    assertThat(page.locator("#view-root section.inspector-panel").count()).isZero();
                }

                // Configure persistent session TTL on /sessions and verify active sessions table
                page.setViewportSize(1280, 900);
                page.locator("nav a[href='/sessions']").click();
                page.locator("#session-ttl-value").waitFor();
                page.locator("#session-ttl-value").fill("1");
                page.locator("#session-ttl-unit").selectOption("hours");
                page.locator("#session-policy-save").click();
                page.locator("#session-feedback .alert.success").waitFor();
                page.locator("#active-sessions-table tbody tr").first().waitFor();
                assertThat(page.locator("#active-sessions-table").textContent()).contains("Current session");
                assertThat(page.locator("#active-sessions-table thead th").count()).isEqualTo(7);

                cookieBeforeRestart = context.cookies(proxy.origin()).stream()
                    .filter(c -> "__Host-portal-admin".equals(c.name))
                    .findFirst()
                    .orElseThrow()
                    .value;
            }

            // Real server restart sharing dataDir and H2 DB: browser reloads WITHOUT login screen!
            try (PortalServerApplication.RunningPortal portal2 = new PortalServerApplication().start(
                new String[0],
                props,
                Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                new Class<?>[0],
                new Class<?>[0]
            )) {
                proxy.forwardTo(portal2.adminPort());
                page.reload();
                page.locator("h1", new Page.LocatorOptions().setHasText("Admin Sessions")).waitFor();
                assertThat(page.locator("#login-token-input").count()).isZero();
                assertThat(page.locator("#session-ttl-value").inputValue()).isEqualTo("1");
                assertThat(page.locator("#session-ttl-unit").inputValue()).isEqualTo("hours");

                String cookieAfterRestart = context.cookies(proxy.origin()).stream()
                    .filter(c -> "__Host-portal-admin".equals(c.name))
                    .findFirst()
                    .orElseThrow()
                    .value;
                assertThat(cookieAfterRestart).isNotEqualTo(cookieBeforeRestart);

                // Clicking "Sign out all devices" revokes active sessions immediately and navigates to the sign-out view
                page.locator("#session-revoke-all").click();
                page.locator("#session-revoke-all").click();
                page.waitForURL("**/signed-out");
                page.navigate(proxy.origin() + "/");
                page.locator("#login-token-input").waitFor();
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0253")
    @Test
    @DisplayName("triggers one-click self-update from /updates and displays completion status")
    void triggersOneClickSelfUpdateFromAdminUpdatesView(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-update");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        try (LoopbackTlsProxy proxy = LoopbackTlsProxy.start(root.resolve("proxy-update.p12"));
             PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
                 new String[0],
                 baseProps(dataDir, profiles, "token", proxy.origin(), CUSTOM_SOURCE_URL, "ui_upd_" + System.nanoTime()),
                 Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                 Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0, "spring.main.allow-bean-definition-overriding", "true"),
                 new Class<?>[0],
                 new Class<?>[]{StubSelfUpdateConfig.class}
             );
             Playwright playwright = Playwright.create();
             Browser browser = launchChromium(playwright);
             BrowserContext context = browser.newContext(new Browser.NewContextOptions().setIgnoreHTTPSErrors(true).setLocale("en-US"));
             Page page = context.newPage()) {
            proxy.forwardTo(portal.adminPort());

            page.navigate(proxy.origin() + "/");
            page.locator("#login-token-input").fill(ADMIN_TOKEN);
            page.locator("#token-login-submit").click();
            page.locator("h1", new Page.LocatorOptions().setHasText("Operations & Approvals")).waitFor();

            page.locator("nav a[href='/bridge']").click();
            page.locator("h1", new Page.LocatorOptions().setHasText("Bridge Environment")).waitFor();
            assertThat(page.locator("#updates-apply-btn").count()).isZero();

            // When opermand.desktop.enabled is not set, live POST /api/desktop/open returns 404 and renders desktopUnavailable
            java.util.concurrent.atomic.AtomicInteger unregisteredDesktopStatus = new java.util.concurrent.atomic.AtomicInteger();
            page.onResponse(res -> {
                if ("/api/desktop/open".equals(URI.create(res.url()).getPath())) {
                    unregisteredDesktopStatus.set(res.status());
                }
            });
            page.navigate(proxy.origin() + "/servers?tab=desktop");
            Locator unavailablePanel = page.locator("#servers-panel-desktop");
            Locator unavailableOpenBtn = unavailablePanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Open session"));
            unavailableOpenBtn.waitFor();
            unavailableOpenBtn.click();
            unavailablePanel.locator(".alert.info").waitFor();
            assertThat(unregisteredDesktopStatus.get()).isEqualTo(404);
            assertThat(unavailablePanel.locator("button").count()).isZero();

            page.locator("nav a[href='/updates']").click();
            Locator updateBtn = page.locator("#updates-apply-btn");
            updateBtn.waitFor();
            assertThat(updateBtn.textContent()).isEqualTo("Update now");
            updateBtn.click();
            assertThat(updateBtn.textContent()).contains("4.6.0");
            updateBtn.click();

            page.locator("#view-root .alert.success", new Page.LocatorOptions().setHasText("4.6.0")).waitFor();
            assertThat(portal.admin().getBean(StubUpdateRecorder.class).calls()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UI-0254")
    @Test
    @DisplayName("handles mobile touch approve/deny, transparent CSRF recovery, inline step-up reauth, and session expiry CTA in real Chromium")
    void exercisesMobileTouchApproveDenyCsrfRecoveryStepUpAndSessionExpiry(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data-mobile");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), PROFILES_TOML, StandardCharsets.UTF_8);

        try (LoopbackTlsProxy proxy = LoopbackTlsProxy.start(root.resolve("proxy-mobile.p12"));
             PortalServerApplication.RunningPortal portal = new PortalServerApplication().start(
                 new String[0],
                 baseProps(dataDir, profiles, "token", proxy.origin(), CUSTOM_SOURCE_URL, "ui_mob_" + System.nanoTime()),
                 Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                 Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
                 new Class<?>[0],
                 new Class<?>[0]
             )) {
            proxy.forwardTo(portal.adminPort());

            OperationIntake intake = portal.parent().getBean(OperationIntake.class);
            Digester digester = portal.parent().getBean(Digester.class);
            Clock clock = portal.parent().getBean(Clock.class);
            AdminSessionStore sessionStore = portal.parent().getBean(AdminSessionStore.class);
            ConfiguredTargets configuredTargets = portal.parent().getBean(ConfiguredTargets.class);
            TargetSource targetSource = portal.parent().getBean(TargetSource.class);
            ResolvedTarget resolved = ((TargetLookup.Found) targetSource.lookup(configuredTargets.entries().getFirst().id())).target();

            submitPendingCommand(intake, digester, resolved, "mobile-op-deny-0001", "echo deny-me");
            submitPendingCommand(intake, digester, resolved, "mobile-op-approve-0002", "uname -a");
            submitPendingCommand(intake, digester, resolved, "mobile-op-stepup-0003", "rm -rf /tmp/mobile-stepup-test");
            submitPendingCommand(intake, digester, resolved, "mobile-op-unauth-0004", "hostname");

            try (Playwright playwright = Playwright.create();
                 Browser browser = launchChromium(playwright);
                 BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                     .setIgnoreHTTPSErrors(true)
                     .setLocale("ko-KR")
                     .setViewportSize(390, 844)
                     .setIsMobile(true)
                     .setHasTouch(true)
                     .setUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1"));
                 Page page = context.newPage()) {
                List<String> pageErrors = new ArrayList<>();
                List<String> csrfRejectedPaths = new ArrayList<>();
                page.onPageError(pageErrors::add);
                page.onResponse(res -> {
                    String path = URI.create(res.url()).getPath();
                    if (res.status() == 403 && path.startsWith("/api/") && (path.endsWith("/approve") || path.endsWith("/deny"))) {
                        csrfRejectedPaths.add(path);
                    }
                });

                page.navigate(proxy.origin() + "/");
                page.locator("#login-token-input").fill(ADMIN_TOKEN);
                page.locator("#token-login-submit").tap();
                page.locator("h1", new Page.LocatorOptions().setHasText("작업 및 승인")).waitFor();
                page.locator("#view-root article.nested-card").nth(3).waitFor();

                // Verify mobile touch target size (>= 44px) and zero horizontal overflow
                Boolean noOverflow = (Boolean) page.evaluate("() => document.documentElement.scrollWidth <= window.innerWidth");
                assertThat(noOverflow).as("mobile work view has zero horizontal overflow").isTrue();
                BoundingBox approveBox = page.locator("#view-root article.nested-card .pending-card-actions button").first().boundingBox();
                assertThat(approveBox).isNotNull();
                assertThat(approveBox.height).as("mobile pending action button height >= 44px").isGreaterThanOrEqualTo(44.0);

                // 1. Mobile tap Deny on echo deny-me -> succeeds and removes card
                Locator denyCard = page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("echo deny-me"));
                denyCard.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("거부")).tap();
                page.waitForCondition(() -> page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("echo deny-me")).count() == 0);
                assertThat(page.locator("#toast-region .toast.warn").count()).isGreaterThan(0);

                // 2. Real stale CSRF recovery: rotate session family in a second tab so Page 1 holds an outdated CSRF token,
                // then tap Approve on uname -a -> 403 CSRF_REJECTED recovers transparently via /api/session and succeeds!
                try (Page reauthTab = context.newPage()) {
                    reauthTab.navigate(proxy.origin() + "/signed-out");
                    Boolean relogged = (Boolean) reauthTab.evaluate("""
                        async token => {
                          const res = await fetch('/login/token', {
                            method: 'POST',
                            credentials: 'same-origin',
                            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
                            body: new URLSearchParams({ token }),
                            redirect: 'manual',
                          });
                          return res.type === 'opaqueredirect' || (res.status >= 200 && res.status < 400);
                        }
                        """, ADMIN_TOKEN);
                    assertThat(relogged).isTrue();
                }
                Locator approveCard = page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("uname -a"));
                approveCard.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("승인")).tap();
                page.waitForCondition(() -> page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("uname -a")).count() == 0);
                assertThat(csrfRejectedPaths).as("first POST with stale CSRF hit 403 before automatic recovery").hasSize(1);
                assertThat(page.locator("#toast-region .toast.success").count()).isGreaterThan(0);

                // 3. Mobile inline step-up prompt (OWNER_REAUTH_REQUIRED): age authTime to Instant.EPOCH, tap Approve on rm -rf
                Instant now = clock.instant();
                List<AdminSessionFamily> liveFamilies = sessionStore.findLiveFamilies(now);
                assertThat(liveFamilies).isNotEmpty();
                for (AdminSessionFamily fam : liveFamilies) {
                    sessionStore.updateAuthTime(fam.familyId(), Instant.EPOCH, now);
                }
                Locator stepUpCard = page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("rm -rf /tmp/mobile-stepup-test"));
                stepUpCard.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("승인")).tap();
                Locator inlineAlert = stepUpCard.locator(".card-feedback [role='alert']");
                inlineAlert.waitFor();
                assertThat(inlineAlert.isVisible()).isTrue();
                page.waitForCondition(() -> {
                    BoundingBox box = inlineAlert.boundingBox();
                    return box != null && box.y >= 0.0 && box.y + box.height <= 844.0;
                });

                Locator stepUpInput = inlineAlert.locator("input[type='password']");
                Locator stepUpVerifyBtn = inlineAlert.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("확인 후 재시도"));
                BoundingBox stepUpInputBox = stepUpInput.boundingBox();
                BoundingBox stepUpBtnBox = stepUpVerifyBtn.boundingBox();
                assertThat(stepUpInputBox).isNotNull();
                assertThat(stepUpBtnBox).isNotNull();
                assertThat(stepUpInputBox.height).as("mobile inline step-up input height >= 44px").isGreaterThanOrEqualTo(44.0);
                assertThat(stepUpBtnBox.height).as("mobile inline step-up button height >= 44px").isGreaterThanOrEqualTo(44.0);

                // Wrong token must preserve inline step-up input and button while displaying inline error without toast overlap
                stepUpInput.fill("wrong-token-value");
                stepUpVerifyBtn.tap();
                inlineAlert.locator(".step-up-error [role='alert']").waitFor();
                assertThat(stepUpInput.isVisible()).isTrue();
                assertThat(stepUpVerifyBtn.isVisible()).isTrue();
                for (int[] vp : new int[][]{{320, 640}, {360, 640}, {1024, 768}}) {
                    page.setViewportSize(vp[0], vp[1]);
                    assertThat(page.locator(".toast-region").count())
                        .as(".toast-region must exist while verifying overlap at %dx%d", vp[0], vp[1])
                        .isGreaterThan(0);
                    assertThat(page.locator(".card-feedback .step-up-prompt").count())
                        .as(".step-up-prompt must exist while verifying overlap at %dx%d", vp[0], vp[1])
                        .isGreaterThan(0);
                    assertThat(page.locator(".toast-region .toast").count())
                        .as("active .toast must exist while verifying overlap at %dx%d", vp[0], vp[1])
                        .isGreaterThan(0);
                    Boolean toastClearOfStepUp = (Boolean) page.evaluate("""
                        () => {
                          const region = document.querySelector('.toast-region');
                          const prompt = document.querySelector('.card-feedback .step-up-prompt');
                          if (!region || !prompt) return false;
                          const toasts = Array.from(region.querySelectorAll('.toast'));
                          if (toasts.length === 0) return false;
                          const extraToast = toasts[0].cloneNode(true);
                          extraToast.dataset.probe = '1';
                          region.appendChild(extraToast);
                          try {
                            prompt.scrollIntoView({ block: 'center' });
                            const overlaps = (a, b) => !(a.right <= b.left || a.left >= b.right || a.bottom <= b.top || a.top >= b.bottom);
                            const regionRect = region.getBoundingClientRect();
                            const input = prompt.querySelector("input[type='password']");
                            const buttons = Array.from(prompt.querySelectorAll('button'));
                            if (input && overlaps(regionRect, input.getBoundingClientRect())) return false;
                            if (!buttons.every(btn => !overlaps(regionRect, btn.getBoundingClientRect()))) return false;
                            window.scrollTo(0, 0);
                            const topRegionRect = region.getBoundingClientRect();
                            if (input && overlaps(topRegionRect, input.getBoundingClientRect())) return false;
                            return buttons.every(btn => !overlaps(topRegionRect, btn.getBoundingClientRect()));
                          } finally {
                            extraToast.remove();
                          }
                        }
                        """);
                    assertThat(toastClearOfStepUp)
                        .as(".toast-region must not overlap .step-up-prompt controls after scrolling with multiple toasts at %dx%d", vp[0], vp[1])
                        .isTrue();
                }
                page.setViewportSize(390, 844);

                // Correct token succeeds on retry
                stepUpInput.fill(ADMIN_TOKEN);
                stepUpVerifyBtn.tap();
                page.waitForCondition(() -> page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("rm -rf /tmp/mobile-stepup-test")).count() == 0);

                // 4. Mobile session revocation while tab stays open -> inline Sign-in CTA (>= 44px) + topbar sync to 로그인 필요
                for (AdminSessionFamily fam : sessionStore.findLiveFamilies(clock.instant())) {
                    sessionStore.revokeFamily(fam.familyId(), clock.instant(), AdminSessionRevocationReason.REVOKED);
                }
                Locator unauthCard = page.locator("#view-root article.nested-card", new Page.LocatorOptions().setHasText("hostname"));
                unauthCard.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("거부")).tap();
                Locator signInLink = unauthCard.locator(".card-feedback [role='alert'] a[href='/login']");
                signInLink.waitFor();
                assertThat(signInLink.isVisible()).isTrue();
                BoundingBox signInLinkBox = signInLink.boundingBox();
                assertThat(signInLinkBox).isNotNull();
                assertThat(signInLinkBox.height).as("mobile inline recovery CTA height >= 44px").isGreaterThanOrEqualTo(44.0);
                assertThat(page.locator("#connection-status").textContent()).contains("로그인 필요");
                assertThat(page.locator("#toast-region .toast.error").count()).isGreaterThan(0);

                assertThat(pageErrors).isEmpty();
            }
        }
    }

    static final class StubDesktopBackend implements DesktopAdminPort {
        private static final String TINY_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
        private static final String OBSERVE_DETAIL =
            "{\"frameId\":\"f1\",\"width\":800,\"height\":600,\"geometryRevision\":1,\"nextInputSequence\":1,\"mimeType\":\"image/png\",\"data\":\""
                + TINY_PNG_BASE64 + "\"}";

        private final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> inputBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> derivedOwnerIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicBoolean errorMode = new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicInteger errStep = new java.util.concurrent.atomic.AtomicInteger(0);

        List<String> calls() {
            return List.copyOf(calls);
        }

        List<String> inputBodies() {
            return List.copyOf(inputBodies);
        }

        List<String> derivedOwnerIds() {
            return List.copyOf(derivedOwnerIds);
        }

        void enableErrorSequence() {
            errStep.set(0);
            errorMode.set(true);
        }

        @Override
        public DesktopActionView handle(String action, tools.jackson.databind.JsonNode payload, String derivedOwnerId) {
            calls.add(action);
            derivedOwnerIds.add(derivedOwnerId);
            if ("input".equals(action)) {
                inputBodies.add(payload.toString());
            }
            if (errorMode.get()) {
                if ("open".equals(action)) {
                    int step = errStep.get();
                    return new DesktopActionView("open", "pw-err-" + step, 1L, "active", "alpha", "rev-1", 0L, "ready");
                }
                int step = errStep.getAndIncrement();
                DesktopErrorCode code = step == 0
                    ? DesktopErrorCode.DESKTOP_EXPIRED
                    : (step == 1 ? DesktopErrorCode.DESKTOP_STALE_LEASE : DesktopErrorCode.DESKTOP_NOT_FOUND);
                throw new RequestRefusedException(code);
            }
            return switch (action) {
                case "open", "status" -> new DesktopActionView(action, "pw-desk", 1L, "active", "alpha", "rev-1", 0L, "ready");
                case "observe" -> new DesktopActionView("observe", "pw-desk", 1L, "active", "alpha", "rev-1", 0L, OBSERVE_DETAIL);
                case "input" -> new DesktopActionView("input", "pw-desk", 1L, "active", "alpha", "rev-1", 0L, "{\"sequence\":1,\"state\":\"accepted\"}");
                case "close" -> new DesktopActionView("close", "pw-desk", 1L, "closed", "alpha", "rev-1", 0L, "{}");
                default -> new DesktopActionView(action, "pw-desk", 1L, "active", "alpha", "rev-1", 0L, "{}");
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class StubDesktopAdminConfig {
        @Bean
        @org.springframework.context.annotation.Primary
        StubDesktopBackend stubDesktopBackend() {
            return new StubDesktopBackend();
        }
    }

    static final class StubUpdateRecorder {
        private final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();

        void recordCall() {
            count.incrementAndGet();
        }

        int calls() {
            return count.get();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class StubSelfUpdateConfig {
        @Bean
        StubUpdateRecorder stubUpdateRecorder() {
            return new StubUpdateRecorder();
        }

        @Bean("portalReleaseChecker")
        @org.springframework.context.annotation.Primary
        ReleaseCheckPort portalReleaseChecker(StubUpdateRecorder recorder) {
            return _ -> {
                boolean updated = recorder.calls() > 0;
                return new ReleaseCheckPort.ReleaseStatusView(
                    updated ? "4.6.0" : "4.5.3",
                    "4.6.0",
                    !updated,
                    updated ? ReleaseCheckStatus.UP_TO_DATE : ReleaseCheckStatus.UPDATE_AVAILABLE,
                    ReleaseCheckPort.DEFAULT_RELEASE_URL,
                    "2026-12-02T00:00:00Z",
                    1_764_640_000_000L,
                    true,
                    null
                );
            };
        }

        @Bean
        @org.springframework.context.annotation.Primary
        ReleaseUpdatePort stubReleaseUpdatePort(StubUpdateRecorder recorder) {
            return new ReleaseUpdatePort() {
                @Override
                public SelfUpdateCapability capability() {
                    return new SelfUpdateCapability(true, null);
                }

                @Override
                public SelfUpdateResult triggerUpdate(String expectedTag) {
                    recorder.recordCall();
                    return new SelfUpdateResult("RESTARTING", "4.5.3", "4.6.0", "Update staged cleanly", true);
                }
            };
        }
    }

    private static Browser launchChromium(Playwright playwright) {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        Path executable = findCachedChromiumExecutable();
        if (executable != null) {
            options.setExecutablePath(executable);
        }
        return playwright.chromium().launch(options);
    }

    private static Path findCachedChromiumExecutable() {
        String explicit = System.getProperty("portal.test.playwright.executable");
        if (explicit != null && !explicit.isBlank()) {
            Path p = Path.of(explicit);
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        String browsersRoot = System.getProperty("portal.test.playwright.browsers");
        if (browsersRoot == null || browsersRoot.isBlank()) {
            return null;
        }
        Path root = Path.of(browsersRoot);
        if (!Files.isDirectory(root)) {
            return null;
        }
        java.util.Set<String> exeNames = java.util.Set.of("chrome-headless-shell.exe", "chrome-headless-shell");
        try (Stream<Path> walk = Files.walk(root, 4)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> exeNames.contains(p.getFileName().toString()))
                .findFirst()
                .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static Map<String, Object> baseProps(
        Path dataDir,
        Path profiles,
        String authMode,
        String origin,
        String sourceUrl,
        String dbName
    ) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", MCP_TOKEN);
        props.put("bridge.admin.token", ADMIN_TOKEN);
        props.put("bridge.admin.origin", origin);
        props.put("bridge.admin.auth.mode", authMode);
        props.put("bridge.source.url", sourceUrl);
        props.put("bridge.targets", TARGETS_JSON);
        props.put("spring.datasource.url", "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        return props;
    }

    private static void submitPendingCommand(
        OperationIntake intake,
        Digester digester,
        ResolvedTarget resolved,
        String key,
        String cmd
    ) {
        NewOperation spec = NewOperation.of(
            digester,
            new RequestKey(key),
            new OwnerId("owner"),
            resolved.target().id(),
            resolved.revision(),
            resolved.target().writeProfile(),
            new CommandInput(new CommandText(cmd), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(),
            new Deadline.None()
        );
        Operation op = intake.submit(spec);
        assertThat(op.state()).isEqualTo(OperationState.PENDING);
    }

    private static void seedUnknownCommand(
        OperationIntake intake,
        OperationJournal journal,
        ClaimStore claimStore,
        ConcurrencyLimits limits,
        Digester digester,
        Clock clock,
        TransactionTemplate writeTx,
        ResolvedTarget resolved,
        String key
    ) {
        NewOperation spec = NewOperation.of(
            digester,
            new RequestKey(key),
            new OwnerId("owner"),
            resolved.target().id(),
            resolved.revision(),
            resolved.target().writeProfile(),
            new CommandInput(new CommandText("sleep 1"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(),
            new Deadline.None()
        );
        Operation op = intake.submit(spec);
        Instant now = clock.instant();
        ExecutionOutcome unknownOutcome = ExecutionOutcome.transportLost(new ExecutionFailure.Unclassified(), List.of("lost"));
        Operation settled = writeTx.execute(_ -> {
            Operation s1 = journal.save(op.enqueue(new StartAuthority.Owner(), now), op.version());
            Operation s2 = ((ClaimResult.Claimed) claimStore.claim(s1.id(), s1.version(), limits, now)).operation();
            Operation s3 = journal.save(s2.markRunning(now), s2.version());
            return journal.save(s3.settle(unknownOutcome, now), s3.version());
        });
        assertThat(settled.state()).isEqualTo(OperationState.UNKNOWN);
    }

    @Configuration(proxyBeanMethods = false)
    static class OidcStubRegistrationConfig {
        @Bean
        ClientRegistrationRepository stubOidcClientRegistrationRepository(WebSecuritySettings settings) {
            ClientRegistration reg = ClientRegistration.withRegistrationId(OidcAdminAuthMethod.REGISTRATION_ID)
                .clientId(settings.oidcClientId())
                .clientSecret("stub-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(settings.oidcRedirectUri())
                .scope("openid")
                .authorizationUri("https://idp.example/oauth2/authorize")
                .tokenUri("https://idp.example/oauth2/token")
                .jwkSetUri("https://idp.example/oauth2/jwks")
                .issuerUri(settings.oidcIssuer())
                .userNameAttributeName("sub")
                .build();
            return new InMemoryClientRegistrationRepository(reg);
        }
    }

    /** Embedded loopback TLS reverse proxy allowing Chromium to exercise {@code https://} Origin and {@code __Host-} Secure cookies. */
    private static final class LoopbackTlsProxy implements AutoCloseable {

        private static final Set<String> HOP_BY_HOP_REQUEST = Set.of(
            "connection", "content-length", "host", "transfer-encoding", "keep-alive", "upgrade", "expect"
        );
        private static final Set<String> HOP_BY_HOP_RESPONSE = Set.of(
            "connection", "content-length", "transfer-encoding", "keep-alive", "upgrade"
        );

        private final HttpsServer server;
        private final HttpClient upstream = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        private volatile int targetPort;

        private LoopbackTlsProxy(HttpsServer server) {
            this.server = server;
        }

        static LoopbackTlsProxy start(Path keystorePath) throws Exception {
            generateKeystore(keystorePath);
            char[] pass = "changeit".toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keystorePath)) {
                ks.load(in, pass);
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pass);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(kmf.getKeyManagers(), null, null);

            HttpsServer https = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            https.setHttpsConfigurator(new HttpsConfigurator(ssl));
            LoopbackTlsProxy proxy = new LoopbackTlsProxy(https);
            https.createContext("/", proxy::handle);
            https.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            https.start();
            return proxy;
        }

        void forwardTo(int adminPort) {
            this.targetPort = adminPort;
        }

        String origin() {
            return "https://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            URI reqUri = exchange.getRequestURI();
            String pathAndQuery = reqUri.getRawPath() + (reqUri.getRawQuery() != null ? "?" + reqUri.getRawQuery() : "");
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + targetPort + pathAndQuery))
                .method(
                    exchange.getRequestMethod(),
                    reqBody.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(reqBody)
                );
            for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
                String name = entry.getKey();
                if (name == null || HOP_BY_HOP_REQUEST.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    reqBuilder.header(name, value);
                }
            }
            HttpResponse<byte[]> upstreamRes;
            try {
                upstreamRes = upstream.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted forwarding request", e);
            }
            for (Map.Entry<String, List<String>> entry : upstreamRes.headers().map().entrySet()) {
                String name = entry.getKey();
                if (name == null || name.startsWith(":") || HOP_BY_HOP_RESPONSE.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                exchange.getResponseHeaders().put(name, List.copyOf(entry.getValue()));
            }
            byte[] resBody = upstreamRes.body();
            long contentLength = resBody.length == 0 ? -1L : resBody.length;
            exchange.sendResponseHeaders(upstreamRes.statusCode(), contentLength);
            if (resBody.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(resBody);
                }
            } else {
                exchange.close();
            }
        }

        private static void generateKeystore(Path keystorePath) throws Exception {
            // Test-only fixture: invokes JDK keytool (from java.home) to generate an ephemeral loopback TLS keystore.
            Path binDir = Path.of(System.getProperty("java.home"), "bin");
            Path keytoolExe = binDir.resolve("keytool.exe");
            Path keytool = Files.isRegularFile(keytoolExe) ? keytoolExe : binDir.resolve("keytool");
            Process proc = new ProcessBuilder(
                keytool.toString(),
                "-genkeypair",
                "-alias", "tls",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-keystore", keystorePath.toString(),
                "-storetype", "PKCS12",
                "-storepass", "changeit",
                "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1,DNS:localhost"
            ).redirectErrorStream(true).start();
            java.util.concurrent.atomic.AtomicReference<String> outRef = new java.util.concurrent.atomic.AtomicReference<>("");
            Thread drainer = Thread.ofVirtual().start(() -> {
                try (java.io.InputStream in = proc.getInputStream()) {
                    outRef.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // Pipe closed during forced termination.
                }
            });
            try {
                proc.getOutputStream().close();
                boolean finished = proc.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
                if (!finished) {
                    proc.destroyForcibly();
                    proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                }
                drainer.join(2_000L);
                String output = outRef.get();
                if (!finished) {
                    throw new IllegalStateException("keytool timed out: " + output);
                }
                int code = proc.exitValue();
                if (code != 0) {
                    throw new IllegalStateException("keytool failed with exit " + code + ": " + output);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw ex;
            } finally {
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
                drainer.interrupt();
                closeQuietly(proc.getOutputStream());
                closeQuietly(proc.getInputStream());
                closeQuietly(proc.getErrorStream());
            }
        }

        private static void closeQuietly(java.io.Closeable closeable) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // Best-effort test helper stream cleanup.
            }
        }

        @Override
        public void close() {
            server.stop(0);
            upstream.close();
        }
    }
}
