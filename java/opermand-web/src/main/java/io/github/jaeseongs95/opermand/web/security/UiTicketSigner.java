package io.github.jaeseongs95.opermand.web.security;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;


/**
 * HMAC-SHA256 signer and one-time verifier for download capability tickets and MCP Apps card tickets.
 *
 * <p>Download tickets bind {@code artifactId}, {@code sha256}, {@code nonce}, {@code targetId}, {@code targetRevision},
 * and expiry (capped at 10 minutes or the artifact's expiry, whichever is earlier). {@code GET} claims and consumes the
 * ticket once; {@code HEAD} verifies without consuming.
 */
public class UiTicketSigner {

    public static final Duration MAX_DOWNLOAD_TTL = Duration.ofMinutes(10);
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int EXPECTED_SIG_LENGTH = 43;
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private final byte[] signingKey;
    private final Clock clock;
    private final ConcurrentHashMap<String, Instant> consumedTickets = new ConcurrentHashMap<>();

    public UiTicketSigner(WebSecuritySettings settings, Clock clock) {
        Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (settings.uiTicketKey() != null && settings.uiTicketKey().length() > 0) {
            char[] revealed = settings.uiTicketKey().reveal();
            ByteBuffer encoded = null;
            try {
                encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(revealed));
                byte[] bytes = new byte[encoded.remaining()];
                encoded.get(bytes);
                this.signingKey = bytes;
            } finally {
                if (encoded != null && encoded.hasArray()) {
                    Arrays.fill(encoded.array(), (byte) 0);
                }
                Arrays.fill(revealed, '\0');
            }
        } else {
            byte[] ephemeral = new byte[32];
            new SecureRandom().nextBytes(ephemeral);
            this.signingKey = ephemeral;
        }
    }

    /** Signs a download capability ticket bound to the file digest, nonce, target identity, and capped expiry. */
    public String signDownloadTicket(String artifactId, String sha256, String nonce, String targetId, String targetRevision, Instant artifactExpiresAt) {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(sha256, "sha256");
        Objects.requireNonNull(nonce, "nonce");
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetRevision, "targetRevision");
        Objects.requireNonNull(artifactExpiresAt, "artifactExpiresAt");

        Instant now = clock.instant();
        Instant maxExpiry = now.plus(MAX_DOWNLOAD_TTL);
        Instant effectiveExpiry = artifactExpiresAt.isBefore(maxExpiry) ? artifactExpiresAt : maxExpiry;
        long expEpoch = effectiveExpiry.getEpochSecond();
        String sig = hmacBase64Url("dl:" + artifactId + ":" + sha256 + ":" + nonce + ":" + targetId + ":" + targetRevision + ":" + expEpoch);
        return expEpoch + "." + sig;
    }

    /**
     * Verifies a download ticket for {@code GET} ({@code consume = true}) or {@code HEAD} ({@code consume = false}).
     *
     * @return {@code true} if the signature is valid, unexpired, and (when consumed) not previously claimed
     */
    public boolean verifyDownloadTicket(
        String ticket,
        String artifactId,
        String sha256,
        String nonce,
        String targetId,
        String targetRevision,
        boolean consume
    ) {
        ParsedExpiry parsed = parseUnexpiredExpiry(ticket).orElse(null);
        if (parsed == null) {
            return false;
        }
        int dot = ticket.indexOf('.');
        String presentedSig = ticket.substring(dot + 1);
        long expEpoch = parsed.epoch();
        Instant expiresAt = parsed.instant();
        Instant now = clock.instant();
        String expectedSig = hmacBase64Url("dl:" + artifactId + ":" + sha256 + ":" + nonce + ":" + targetId + ":" + targetRevision + ":" + expEpoch);
        if (!MessageDigest.isEqual(presentedSig.getBytes(StandardCharsets.US_ASCII), expectedSig.getBytes(StandardCharsets.US_ASCII))) {
            return false;
        }
        pruneExpiredConsumed(now);
        String ticketKey = artifactId + ":" + nonce + ":" + presentedSig;
        if (consume) {
            return consumedTickets.putIfAbsent(ticketKey, expiresAt) == null;
        }
        return !consumedTickets.containsKey(ticketKey);
    }

    /** Signs a scoped UI card capability token for MCP Apps ({@code show-*} / {@code ui-*}). */
    public String signCardTicket(CardTicketScope scope, String subjectId, Duration ttl) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(subjectId, "subjectId");
        Objects.requireNonNull(ttl, "ttl");
        long expEpoch = clock.instant().plus(ttl).getEpochSecond();
        String sig = hmacBase64Url("ui:" + scope.wireValue() + ":" + subjectId + ":" + expEpoch);
        return expEpoch + "." + sig;
    }

    /** Verifies a scoped UI card capability token. */
    public boolean verifyCardTicket(String ticket, CardTicketScope scope, String subjectId) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(subjectId, "subjectId");
        if (!isValidUnexpiredShape(ticket)) {
            return false;
        }
        int dot = ticket.indexOf('.');
        String expPart = ticket.substring(0, dot);
        String presentedSig = ticket.substring(dot + 1);
        String expectedSig = hmacBase64Url("ui:" + scope.wireValue() + ":" + subjectId + ":" + expPart);
        return MessageDigest.isEqual(presentedSig.getBytes(StandardCharsets.US_ASCII), expectedSig.getBytes(StandardCharsets.US_ASCII));
    }

    /** Performs fast syntax and expiry pre-validation on a download ticket before any DB or file I/O. */
    public boolean isValidUnexpiredDownloadTicketFormat(String ticket) {
        return isValidUnexpiredShape(ticket);
    }

    private boolean isValidUnexpiredShape(String ticket) {
        if (parseUnexpiredExpiry(ticket).isEmpty()) {
            return false;
        }
        int dot = ticket.indexOf('.');
        String sig = ticket.substring(dot + 1);
        if (sig.length() != EXPECTED_SIG_LENGTH) {
            return false;
        }
        for (int i = 0; i < sig.length(); i++) {
            char c = sig.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private Optional<ParsedExpiry> parseUnexpiredExpiry(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return Optional.empty();
        }
        int dot = ticket.indexOf('.');
        if (dot <= 0 || dot != ticket.lastIndexOf('.')) {
            return Optional.empty();
        }
        String expPart = ticket.substring(0, dot);
        if (hasInvalidExpiryDigits(expPart)) {
            return Optional.empty();
        }
        try {
            long expEpoch = Long.parseLong(expPart);
            Instant expiresAt = Instant.ofEpochSecond(expEpoch);
            return expiresAt.isAfter(clock.instant()) ? Optional.of(new ParsedExpiry(expEpoch, expiresAt)) : Optional.empty();
        } catch (NumberFormatException | DateTimeException | ArithmeticException ex) {
            return Optional.empty();
        }
    }

    private record ParsedExpiry(long epoch, Instant instant) {
    }

    private static boolean hasInvalidExpiryDigits(String value) {
        if (value.isEmpty()) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return true;
            }
        }
        return false;
    }

    private String hmacBase64Url(String message) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALGORITHM));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return BASE64_URL.encodeToString(raw);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC ticket signature", ex);
        }
    }

    private void pruneExpiredConsumed(Instant now) {
        consumedTickets.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
    }
}
