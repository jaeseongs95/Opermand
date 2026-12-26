package io.github.jaeseongs95.opermand.app.i18n;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.MessageSource;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class PortalMessagesTest {

    private static final List<String> REQUIRED_KEYS = List.of(
        "portal.error.UNAUTHENTICATED",
        "portal.error.FORBIDDEN",
        "portal.error.CSRF_REJECTED",
        "portal.error.ORIGIN_REJECTED",
        "portal.error.LOGIN_THROTTLED",
        "portal.error.LOGIN_BUSY",
        "portal.error.OPERATION_NOT_FOUND",
        "portal.error.OPERATION_RECONCILIATION_CAPACITY",
        "portal.error.INVALID_OPERATION_TRANSITION",
        "portal.error.TARGET_UNAVAILABLE",
        "portal.error.MAINTENANCE",
        "portal.error.MAINTENANCE_ACTIVE",
        "portal.env.loaded",
        "portal.env.saved",
        "portal.env.revisionConflict",
        "portal.env.invalidInput",
        "portal.env.disallowedKey",
        "portal.env.removedKey",
        "portal.env.terminalOnlyKey",
        "portal.env.acknowledgementRequired",
        "portal.restart.accepted",
        "portal.restart.refused.busy",
        "portal.restart.refused.noSupervisor",
        "portal.reconciliation.banner.warning",
        "portal.reconciliation.banner.saturated",
        "portal.reconciliation.completed",
        "portal.reconciliation.failed",
        "portal.reconciliation.neverRan",
        "portal.device.issued",
        "portal.device.revoked",
        "portal.auth.signedOut",
        "portal.auth.refused"
    );

    @VeridgerCase("SSH_PORTAL-TC-INT-0519")
    @Test
    @DisplayName("resolves English and Korean messages from MessageSource without hardcoded fallback")
    void resolvesEnglishAndKoreanMessages() {
        PortalMessages messages = new PortalMessages(PortalMessages.defaultMessageSource());

        for (String key : REQUIRED_KEYS) {
            String en = messages.get(key, Locale.ENGLISH, "arg0", "arg1");
            String ko = messages.get(key, Locale.KOREAN, "arg0", "arg1");
            assertThat(en).as("English message for %s", key).isNotBlank().isNotEqualTo(key);
            assertThat(ko).as("Korean message for %s", key).isNotBlank().isNotEqualTo(key).isNotEqualTo(en);
        }

        assertThat(messages.get("portal.env.saved")).contains("Restart");
        assertThat(messages.get("portal.env.saved", (Locale) null)).contains("Restart");
        assertThat(messages.errorMessage("LOGIN_THROTTLED", Locale.KOREAN, 30)).contains("30초");
        assertThat(messages.get("portal.unknown.key", Locale.ENGLISH)).isEqualTo("portal.unknown.key");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0520")
    @Test
    @DisplayName("MessagesConfiguration registers MessageSource and PortalMessages beans")
    void registersBeansInContext() {
        new ApplicationContextRunner()
            .withUserConfiguration(MessagesConfiguration.class)
            .run(ctx -> {
                assertThat(ctx).hasSingleBean(MessageSource.class);
                assertThat(ctx).hasSingleBean(PortalMessages.class);
                PortalMessages msgs = ctx.getBean(PortalMessages.class);
                assertThat(msgs.errorMessage("UNAUTHENTICATED", Locale.KOREAN)).contains("인증");
            });
    }
}
