package io.github.jaeseongs95.opermand.desktop.session;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopInputAction;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Validates desktop input and authentication requests, builds one-time authentication action sequences,
 * and computes canonical input idempotency digests using {@link DesktopInputAction}.
 */
final class DesktopInputDispatcher {

    private static final int MAX_AUTH_CREDENTIAL_LENGTH = 2048;
    private static final Pattern INPUT_REQUEST_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");

    private final DesktopFailureClassifier classifier;
    private final Digester digester;

    DesktopInputDispatcher(DesktopFailureClassifier classifier, Digester digester) {
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.digester = Objects.requireNonNull(digester, "digester");
    }

    void validateEnvelope(String frameId, long geometryRevision, long sequence, String requestKey, DesktopActions actions) {
        Objects.requireNonNull(frameId, "frameId");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(actions, "actions");
        if (sequence < 1L || geometryRevision < 1L || frameId.isEmpty() || frameId.length() > 256
            || !INPUT_REQUEST_KEY_PATTERN.matcher(requestKey).matches()) {
            throw invalidInput();
        }
    }

    DesktopActions buildAuthenticateActions(String authAction, boolean confirmed, char[] secretValue) {
        if (!confirmed) {
            throw invalidInput();
        }
        if ("sas".equals(authAction)) {
            if (secretValue != null) {
                throw invalidInput();
            }
            return new DesktopActions(List.of(
                new DesktopAction.KeyAction(0xffe3, true),
                new DesktopAction.KeyAction(0xffe9, true),
                new DesktopAction.KeyAction(0xffff, true),
                new DesktopAction.KeyAction(0xffff, false),
                new DesktopAction.KeyAction(0xffe9, false),
                new DesktopAction.KeyAction(0xffe3, false)
            ));
        }
        if ("credential".equals(authAction)) {
            return buildCredentialActions(secretValue);
        }
        throw invalidInput();
    }

    InputReceipt prepareAndValidateUnderLock(
        LiveDesktopSession session,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey,
        DesktopActions actions,
        boolean privateInput
    ) {
        Digest requestDigest = privateInput ? null : digestInput(frameId, geometryRevision, actions);
        if (sequence == session.inputSequence) {
            if (privateInput || session.lastInputDigest == null) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            if (!requestKey.equals(session.lastInputRequestKey) || !requestDigest.equals(session.lastInputDigest)) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INPUT_CONFLICT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
                );
            }
            return null;
        }
        if (sequence != session.inputSequence + 1L) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INPUT_SEQUENCE, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (requestKey.equals(session.lastInputRequestKey)) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INPUT_CONFLICT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        if (session.lastFrameId == null
            || !frameId.equals(session.lastFrameId)
            || geometryRevision != session.lastGeometryRevision) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_STALE_FRAME, false, ExecutionAttempt.NOT_ATTEMPTED, "")
            );
        }
        try {
            actions.validate(session.lastWidth, session.lastHeight);
        } catch (IllegalArgumentException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
        session.inputSequence = sequence;
        session.lastInputRequestKey = requestKey;
        InputReceipt receipt = new InputReceipt(session.sessionId, sequence, requestKey, InputReceipt.SENT);
        session.lastInputDigest = requestDigest;
        session.lastInputReceipt = privateInput ? null : receipt;
        return receipt;
    }

    private DesktopActions buildCredentialActions(char[] secretValue) {
        if (secretValue == null || secretValue.length == 0 || secretValue.length > MAX_AUTH_CREDENTIAL_LENGTH) {
            throw invalidInput();
        }
        for (char ch : secretValue) {
            if (ch < 0x20 || ch == 0x7f) {
                throw invalidInput();
            }
        }
        String text = new String(secretValue);
        if (!Utf8Text.isWellFormed(text)) {
            throw invalidInput();
        }
        return new DesktopActions(List.of(new DesktopAction.TextAction(text)));
    }

    private Digest digestInput(String frameId, long geometryRevision, DesktopActions actions) {
        CanonicalForm form = new CanonicalForm()
            .field("frameId", frameId)
            .field("geometryRevision", geometryRevision)
            .field("actionCount", actions.actions().size());
        int index = 0;
        for (DesktopAction action : actions.actions()) {
            String prefix = "a" + index + ".";
            switch (action) {
                case DesktopAction.KeyAction key -> form.field(prefix + "type", DesktopInputAction.KEY.wireName())
                    .field(prefix + "keysym", key.keysym())
                    .field(prefix + "down", key.down() ? 1 : 0);
                case DesktopAction.PointerAction ptr -> form.field(prefix + "type", DesktopInputAction.POINTER.wireName())
                    .field(prefix + "x", ptr.x())
                    .field(prefix + "y", ptr.y())
                    .field(prefix + "buttons", ptr.buttons());
                case DesktopAction.TextAction text -> form.field(prefix + "type", DesktopInputAction.TEXT.wireName())
                    .field(prefix + "len", text.text().getBytes(StandardCharsets.UTF_8).length)
                    .field(prefix + "text", text.text());
            }
            index++;
        }
        return form.digest(digester);
    }

    private DesktopFailureException invalidInput() {
        return new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
        );
    }
}
