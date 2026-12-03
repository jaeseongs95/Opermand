package io.github.jaeseongs95.opermand.domain.operation;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * What an operation does ({@code command}, {@code source}, {@code upload}, {@code download}).
 */
public enum OperationKind {
    COMMAND, SOURCE, UPLOAD, DOWNLOAD;

    @JsonValue
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
