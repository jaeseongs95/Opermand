package io.github.jaeseongs95.opermand.web.mcp.tool;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactId;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;

/**
 * Shared argument parsing and caller-owner resolution helpers used by individual MCP tool implementations.
 */
public final class McpToolSupport {

    private static final Pattern OPERATION_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{16,128}$");

    public OwnerId resolveCallerOwner() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()) {
            Object principal = auth.getPrincipal();
            if (principal instanceof OwnerId ownerId) {
                return ownerId;
            }
            if (principal instanceof AdminPrincipal adminPrincipal) {
                return new OwnerId(adminPrincipal.ownerIdentity());
            }
        }
        throw new RequestRefusedException(RequestErrorCode.REQUEST_REFUSED);
    }

    public Map<String, Object> safeArgs(CallToolRequest request) {
        return request != null && request.arguments() != null ? request.arguments() : Map.of();
    }

    public boolean hasNonNull(Map<String, Object> args, String key) {
        return args.get(key) != null;
    }

    public String requireString(Map<String, Object> args, String key, ErrorCode code) {
        Object val = args.get(key);
        if (!(val instanceof String s) || s.isEmpty()) {
            throw new RequestRefusedException(code);
        }
        return s;
    }

    public String optString(Map<String, Object> args, String key, String fallback) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        if (!(val instanceof String s)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return s;
    }

    public boolean optBoolean(Map<String, Object> args, String key, boolean fallback) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        if (!(val instanceof Boolean b)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return b;
    }

    public long optLong(Map<String, Object> args, String key, long fallback) {
        return optLong(args, key, fallback, RequestErrorCode.INVALID_OPERATION_INPUT);
    }

    public long optLong(Map<String, Object> args, String key, long fallback, ErrorCode onError) {
        Object val = args.get(key);
        if (val == null) {
            return fallback;
        }
        return parseExactLong(val, onError);
    }

    public long requirePositiveLong(Map<String, Object> args, String key, ErrorCode onError) {
        if (args.get(key) == null) {
            throw new RequestRefusedException(onError);
        }
        long val = optLong(args, key, -1L, onError);
        if (val < 1L) {
            throw new RequestRefusedException(onError);
        }
        return val;
    }

    public int requireIntField(Map<?, ?> map, String key, ErrorCode onError) {
        Object val = map.get(key);
        if (val == null) {
            throw new RequestRefusedException(onError);
        }
        long number = parseExactLong(val, onError);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new RequestRefusedException(onError);
        }
        return (int) number;
    }

    public boolean requireBooleanField(Map<?, ?> map, String key, ErrorCode onError) {
        Object val = map.get(key);
        if (!(val instanceof Boolean b)) {
            throw new RequestRefusedException(onError);
        }
        return b;
    }

    public int optIntInRange(
        Map<String, Object> args,
        String key,
        int fallback,
        int min,
        int max,
        ErrorCode onError
    ) {
        if (args.get(key) == null) {
            return fallback;
        }
        long val = optLong(args, key, fallback, onError);
        if (val < min || val > max) {
            throw new RequestRefusedException(onError);
        }
        return (int) val;
    }

    public long requireUiExactLong(Map<String, Object> args, String key, long min, long max) {
        Object raw = args.get(key);
        long value = switch (raw) {
            case Integer i -> i.longValue();
            case Long l -> l;
            case Short s -> s.longValue();
            case Byte b -> b.longValue();
            case BigInteger bi -> {
                if (bi.compareTo(BigInteger.valueOf(min)) < 0 || bi.compareTo(BigInteger.valueOf(max)) > 0) {
                    throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
                }
                yield bi.longValueExact();
            }
            default -> throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        };
        if (value < min || value > max) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        return value;
    }

    public int requireUiExactInt(Map<String, Object> args, String key, int min, int max) {
        return (int) requireUiExactLong(args, key, min, max);
    }

    public long optionalUiExactLong(Map<String, Object> args, String key, long min, long max, long fallback) {
        if (!args.containsKey(key) || args.get(key) == null) {
            return fallback;
        }
        return requireUiExactLong(args, key, min, max);
    }

    public int optionalUiExactInt(Map<String, Object> args, String key, int min, int max, int fallback) {
        if (!args.containsKey(key) || args.get(key) == null) {
            return fallback;
        }
        return requireUiExactInt(args, key, min, max);
    }

    public List<String> parseStringList(Object val) {
        if (val == null) {
            return List.of();
        }
        if (!(val instanceof List<?> raw)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        List<String> list = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            list.add(s);
        }
        return list;
    }

    public RequestKey parseKey(String raw, ErrorCode onError) {
        if (!OPERATION_KEY_PATTERN.matcher(raw).matches()) {
            throw new RequestRefusedException(onError);
        }
        try {
            return new RequestKey(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    public TargetId parseTargetId(String raw) {
        try {
            return new TargetId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public TargetRevision parseRevision(String raw) {
        try {
            return TargetRevision.of(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public OperationId parseOpId(String raw) {
        try {
            return new OperationId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public ArtifactId parseArtifactId(String raw) {
        try {
            return new ArtifactId(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_NOT_FOUND, ex);
        }
    }

    public ArtifactUuid parseUuid(String raw) {
        try {
            return ArtifactUuid.parse(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_OPERATION_KEY, ex);
        }
    }

    public FileName parseFileName(String raw) {
        try {
            return new FileName(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_FILENAME, ex);
        }
    }

    public Digest parseDigest(String raw, ErrorCode code) {
        try {
            return new Digest(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(code, ex);
        }
    }

    public CommandText parseCommandText(String raw) {
        try {
            return new CommandText(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public SourceText parseSourceText(String raw) {
        try {
            return new SourceText(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public Utf8Text parseUtf8Text(String raw) {
        try {
            return new Utf8Text(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    public RemotePath parseRemotePath(TargetPlatform platform, String raw) {
        try {
            return platform.pathSyntax().path(raw);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_REMOTE_PATH, ex);
        }
    }

    public WorkingDirectory parseWorkingDirectory(TargetPlatform platform, TargetOs os, String cwdStr) {
        try {
            if (os == TargetOs.WINDOWS && cwdStr.length() == 3 && isAsciiLetter(cwdStr.charAt(0)) && cwdStr.charAt(1) == ':'
                && (cwdStr.charAt(2) == '\\' || cwdStr.charAt(2) == '/')) {
                return new WorkingDirectory.DriveRoot(new WindowsDirectory(cwdStr));
            }
            return new WorkingDirectory.At(platform.pathSyntax().path(cwdStr));
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private long parseExactLong(Object val, ErrorCode onError) {
        return switch (val) {
            case Byte b -> b.longValue();
            case Short s -> s.longValue();
            case Integer i -> i.longValue();
            case Long l -> l;
            case BigInteger bi -> exactBigIntLong(bi, onError);
            case BigDecimal bd -> exactBigDecimalLong(bd, onError);
            case Double d -> exactDoubleLong(d, onError);
            case Float f -> exactDoubleLong(f.doubleValue(), onError);
            default -> throw new RequestRefusedException(onError);
        };
    }

    private long exactBigIntLong(BigInteger bi, ErrorCode onError) {
        try {
            return bi.longValueExact();
        } catch (ArithmeticException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    private long exactBigDecimalLong(BigDecimal bd, ErrorCode onError) {
        try {
            return bd.longValueExact();
        } catch (ArithmeticException ex) {
            throw new RequestRefusedException(onError, ex);
        }
    }

    private long exactDoubleLong(double d, ErrorCode onError) {
        if (!Double.isFinite(d) || Math.rint(d) != d || d < Long.MIN_VALUE || d >= 0x1p63) {
            throw new RequestRefusedException(onError);
        }
        return (long) d;
    }
}
