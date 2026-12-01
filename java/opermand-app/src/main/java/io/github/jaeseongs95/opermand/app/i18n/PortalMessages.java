package io.github.jaeseongs95.opermand.app.i18n;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

import org.springframework.context.MessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;

/**
 * Resolves user-facing portal messages through Spring's {@link MessageSource} ({@code messages.properties} /
 * {@code messages_ko.properties}) instead of hardcoded English-only strings ({@code SSH_PORTAL-D-0065}).
 */
public class PortalMessages {

    private final MessageSource messageSource;

    public PortalMessages(MessageSource messageSource) {
        this.messageSource = Objects.requireNonNull(messageSource, "messageSource");
    }

    /** Creates the standard UTF-8 {@link ResourceBundleMessageSource} backed by {@code classpath:messages*.properties}. */
    public static ResourceBundleMessageSource defaultMessageSource() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasenames("messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        source.setUseCodeAsDefaultMessage(false);
        return source;
    }

    /** Resolves {@code code} for {@code locale} (defaulting to {@link Locale#ENGLISH}), falling back to {@code code}. */
    public String get(String code, Locale locale, Object... args) {
        Objects.requireNonNull(code, "code");
        Locale targetLocale = locale != null ? locale : Locale.ENGLISH;
        return messageSource.getMessage(code, args, code, targetLocale);
    }

    /** Resolves {@code code} in {@link Locale#ENGLISH}. */
    public String get(String code, Object... args) {
        return get(code, Locale.ENGLISH, args);
    }

    /** Resolves the message for a domain or web-layer error code under {@code portal.error.<code>}. */
    public String errorMessage(String errorCode, Locale locale, Object... args) {
        Objects.requireNonNull(errorCode, "errorCode");
        return get("portal.error." + errorCode, locale, args);
    }
}
