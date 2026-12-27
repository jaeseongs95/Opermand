package io.github.jaeseongs95.opermand.desktop.model;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Classifies desktop runtime, X11 preflight, tunnel, expiration, and start-timeout failures into
 * distinct {@link DesktopFailure} values with safe, actionable messages.
 */
public final class DesktopFailureClassifier {

    public static final String XVNC_START_FAILED_CODE = "DESKTOP_XVNC_START_FAILED";

    public DesktopFailure x11PreflightFailed(String reasonDetail) {
        String safeDetail = sanitizeDetail(reasonDetail);
        String message = safeDetail.isEmpty()
            ? "Could not start the Linux Xvnc virtual display. Check TigerVNC (Xvnc) installation and 1777 permissions on /tmp and /tmp/.X11-unix. (DESKTOP_XVNC_START_FAILED)"
            : "Could not start the Linux Xvnc virtual display: " + safeDetail + " Ensure /tmp and /tmp/.X11-unix exist as writable directories with 1777 permissions. (DESKTOP_XVNC_START_FAILED)";
        return new DesktopFailure(
            DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE,
            XVNC_START_FAILED_CODE,
            message,
            false,
            ExecutionAttempt.NOT_ATTEMPTED
        );
    }

    public DesktopFailure leaseExpired() {
        return new DesktopFailure(
            DesktopErrorCode.DESKTOP_EXPIRED,
            DesktopErrorCode.DESKTOP_EXPIRED.name(),
            "The desktop session lease has expired. Open a new desktop session. (DESKTOP_EXPIRED)",
            false,
            ExecutionAttempt.NOT_ATTEMPTED
        );
    }

    public DesktopFailure startTimeout() {
        return new DesktopFailure(
            DesktopErrorCode.DESKTOP_START_TIMEOUT,
            DesktopErrorCode.DESKTOP_START_TIMEOUT.name(),
            "Timed out while starting the desktop session before it became ready. Check server load and display state. (DESKTOP_START_TIMEOUT)",
            true,
            ExecutionAttempt.UNKNOWN
        );
    }

    public DesktopFailure operationTimeout() {
        return new DesktopFailure(
            DesktopErrorCode.DESKTOP_TIMEOUT,
            DesktopErrorCode.DESKTOP_TIMEOUT.name(),
            "Timed out waiting for a desktop frame or protocol response. (DESKTOP_TIMEOUT)",
            true,
            ExecutionAttempt.UNKNOWN
        );
    }

    public DesktopFailure classify(DesktopErrorCode code, boolean retryable, ExecutionAttempt attempt, String detail) {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(attempt, "attempt");
        String safeDetail = sanitizeDetail(detail);
        if (code == DesktopErrorCode.DESKTOP_BACKEND_UNAVAILABLE && safeDetail.contains(XVNC_START_FAILED_CODE)) {
            return x11PreflightFailed(safeDetail);
        }
        String message = switch (code) {
            case DESKTOP_EXPIRED -> leaseExpired().diagnosticMessage();
            case DESKTOP_START_TIMEOUT -> startTimeout().diagnosticMessage();
            case DESKTOP_TIMEOUT -> operationTimeout().diagnosticMessage();
            case DESKTOP_BACKEND_UNAVAILABLE -> "The desktop backend is unavailable on this host. (" + code.name() + ")";
            case DESKTOP_UNSUPPORTED_RFB_VERSION -> "The remote desktop server uses an unsupported RFB protocol version. (" + code.name() + ")";
            case DESKTOP_UNSUPPORTED_SECURITY -> "The remote desktop server requires an unsupported VNC security type. (" + code.name() + ")";
            case DESKTOP_AUTH_FAILED -> "Desktop RFB authentication failed. (" + code.name() + ")";
            case DESKTOP_UNSUPPORTED_ENCODING -> "The remote desktop server sent an unsupported framebuffer encoding. (" + code.name() + ")";
            case DESKTOP_UNSUPPORTED_MESSAGE -> "The remote desktop server sent an unsupported protocol message. (" + code.name() + ")";
            case DESKTOP_INVALID_FRAME -> "Received an invalid framebuffer update from the desktop server. (" + code.name() + ")";
            case DESKTOP_FRAME_LIMIT -> "The desktop framebuffer dimensions exceed the configured pixel limit. (" + code.name() + ")";
            case DESKTOP_KEY_LIMIT -> "Too many keys are held simultaneously on the desktop session. (" + code.name() + ")";
            case DESKTOP_TUNNEL_UNAVAILABLE -> "Could not open the SSH local forward to the remote desktop endpoint. (" + code.name() + ")";
            case DESKTOP_TUNNEL_CLEANUP_UNKNOWN -> "The desktop session closed, but SSH local-forward cleanup could not be confirmed. (" + code.name() + ")";
            case DESKTOP_TRANSPORT_CLOSED -> "The desktop transport connection was closed. Open a new desktop session. (" + code.name() + ")";
            case DESKTOP_TRANSPORT_FAILED -> "The desktop transport connection failed unexpectedly. (" + code.name() + ")";
            case DESKTOP_NOT_CONFIGURED -> "Desktop access is not configured for this target. (" + code.name() + ")";
            case DESKTOP_UNAVAILABLE -> "Desktop access is disabled for this target. (" + code.name() + ")";
            case DESKTOP_STALE_TARGET -> "The target configuration changed; refresh targets and reopen the desktop session. (" + code.name() + ")";
            case DESKTOP_STALE_LEASE -> "The desktop session lease is closed or no longer matches the active epoch. (" + code.name() + ")";
            case DESKTOP_CLOSED -> "The desktop session is already closed. (" + code.name() + ")";
            case DESKTOP_NOT_FOUND -> "The requested desktop session was not found. (" + code.name() + ")";
            case DESKTOP_NOT_AUTHORIZED -> "You are not authorized to access this desktop session. (" + code.name() + ")";
            case DESKTOP_RESOURCE_BUSY -> "Another desktop session already owns this target resource. (" + code.name() + ")";
            case DESKTOP_CAPACITY -> "The maximum number of concurrent desktop sessions has been reached. (" + code.name() + ")";
            case DESKTOP_INVALID_INPUT -> "The desktop request contains invalid parameters. (" + code.name() + ")";
            case DESKTOP_STALE_FRAME -> "The desktop frame or geometry changed; observe again before sending input. (" + code.name() + ")";
            case DESKTOP_INPUT_SEQUENCE -> "The desktop input sequence number is out of order. (" + code.name() + ")";
            case DESKTOP_INPUT_CONFLICT -> "The desktop input requestKey conflicts with a previous request. (" + code.name() + ")";
            case DESKTOP_CAPTURE_UNAVAILABLE -> "No desktop frame could be captured from the remote session. (" + code.name() + ")";
            default -> "Desktop operation failed. (" + code.name() + ")";
        };
        return new DesktopFailure(code, code.name(), message, retryable, attempt);
    }

    /** Strips stack trace lines, control characters, and raw exception class tokens so UI errors stay clean. */
    public String sanitizeDetail(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String firstLine = raw.replace('\r', '\n').split("\n", 2)[0].trim();
        String lower = firstLine.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("exception") || lower.contains("error:") || lower.contains("io.github.")
            || lower.contains("com.shinyhut.") || lower.contains("java.lang.")
            || lower.contains("java.io.") || lower.contains("java.net.") || lower.contains("org.springframework.")) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(firstLine.length(), 200));
        for (int i = 0; i < firstLine.length() && cleaned.length() < 200; ) {
            int cp = firstLine.codePointAt(i);
            int charCount = Character.charCount(cp);
            i += charCount;
            if (!Utf8Text.isHiddenCodePoint(cp) && Character.getType(cp) != Character.SURROGATE) {
                if (cleaned.length() + charCount > 200) {
                    break;
                }
                cleaned.appendCodePoint(cp);
            }
        }
        return cleaned.toString().trim();
    }
}
