package io.github.jaeseongs95.opermand.server.config;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.DesktopBackend;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * {@link ConfigurationPropertiesBinding} converter for {@code BRIDGE_TARGETS} JSON.
 * Uses Jackson streaming {@link JsonFactory} to obey rule A-JSON while strictly validating every target field and failing startup on malformed JSON.
 */
@Component
@ConfigurationPropertiesBinding
public class BridgeTargetsConverter implements Converter<String, ConfiguredTargetList> {

    private static final JsonFactory JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    @Override
    public ConfiguredTargetList convert(String source) {
        if (source == null || source.isBlank()) {
            return ConfiguredTargetList.EMPTY;
        }
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), source)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("BRIDGE_TARGETS must be a JSON array");
            }
            List<Target> targets = new ArrayList<>();
            Set<TargetId> seenIds = new LinkedHashSet<>();
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() != JsonToken.START_OBJECT) {
                    throw new IllegalArgumentException("Each entry in BRIDGE_TARGETS must be a JSON object");
                }
                Target target = readTarget(parser);
                if (!seenIds.add(target.id())) {
                    throw new IllegalArgumentException("Duplicate target id in BRIDGE_TARGETS: " + target.id().value());
                }
                targets.add(target);
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Unexpected trailing tokens in BRIDGE_TARGETS JSON");
            }
            return new ConfiguredTargetList(targets);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Invalid BRIDGE_TARGETS JSON: " + ex.getOriginalMessage(), ex);
        }
    }

    private Target readTarget(JsonParser parser) {
        String id = null;
        String displayName = null;
        String readProfile = null;
        String writeProfile = null;
        String credentialRevision = "rev1";
        boolean enabled = true;
        TargetOs os = TargetOs.LINUX;
        String topPythonExecutable = null;
        boolean seenTopPython = false;
        String rawAllowedRoot = null;
        String windowsPythonExecutable = null;
        String windowsWorkdir = null;
        CapacityOverride queueCapacity = new CapacityOverride.Inherited();
        CapacityOverride maxConcurrency = new CapacityOverride.Inherited();
        DesktopSettings desktop = new DesktopSettings.NoDesktop();

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            switch (field) {
                case "id" -> id = readRequiredString(parser, token, "id");
                case "displayName" -> displayName = readOptionalString(parser, token);
                case "readProfile" -> readProfile = readRequiredString(parser, token, "readProfile");
                case "writeProfile" -> writeProfile = readRequiredString(parser, token, "writeProfile");
                case "credentialRevision" -> credentialRevision = readRequiredString(parser, token, "credentialRevision");
                case "enabled" -> enabled = readBoolean(parser, token, "enabled");
                case "os" -> os = parseOs(readRequiredString(parser, token, "os"));
                case "pythonExecutable", "posixPython" -> {
                    if (seenTopPython) {
                        throw new IllegalArgumentException("Duplicate field in BRIDGE_TARGETS entry: " + field);
                    }
                    seenTopPython = true;
                    topPythonExecutable = readOptionalString(parser, token);
                }
                case "allowedRoot" -> rawAllowedRoot = readOptionalString(parser, token);
                case "windows" -> {
                    if (token == JsonToken.START_OBJECT) {
                        WindowsParsed win = readWindows(parser);
                        windowsPythonExecutable = win.pythonExecutable();
                        windowsWorkdir = win.workdir();
                    } else if (token != JsonToken.VALUE_NULL) {
                        throw new IllegalArgumentException("windows must be a JSON object");
                    }
                }
                case "queueCapacity" -> queueCapacity = readCapacityOverride(parser, token, "queueCapacity");
                case "maxConcurrency" -> maxConcurrency = readCapacityOverride(parser, token, "maxConcurrency");
                case "desktop" -> desktop = readDesktop(parser, token);
                default -> throw new IllegalArgumentException("Unknown field in BRIDGE_TARGETS entry: " + field);
            }
        }
        if (id == null || readProfile == null || writeProfile == null) {
            throw new IllegalArgumentException("BRIDGE_TARGETS entry requires id, readProfile, and writeProfile");
        }
        String resolvedName = (displayName == null || displayName.isBlank()) ? id : displayName;
        WindowsRuntime windowsRuntime = WindowsRuntime.none();
        Setting<PosixPythonExecutable> posixPython = Setting.unset();
        Setting<PosixRemotePath> allowedRoot = Setting.unset();
        if (os == TargetOs.WINDOWS) {
            if (rawAllowedRoot != null) {
                throw new IllegalArgumentException("allowedRoot is only allowed for Linux targets");
            }
            String effectiveWinPy = windowsPythonExecutable != null ? windowsPythonExecutable : topPythonExecutable;
            Setting<WindowsDirectory> winDirSetting = (windowsWorkdir == null || windowsWorkdir.isBlank())
                ? Setting.unset() : Setting.given(new WindowsDirectory(windowsWorkdir));
            Setting<WindowsPythonExecutable> winPySetting = (effectiveWinPy == null || effectiveWinPy.isBlank())
                ? Setting.unset() : Setting.given(new WindowsPythonExecutable(effectiveWinPy));
            windowsRuntime = new WindowsRuntime(winDirSetting, winPySetting);
        } else {
            if (windowsPythonExecutable != null || windowsWorkdir != null) {
                throw new IllegalArgumentException("windows block is only allowed for Windows targets");
            }
            if (topPythonExecutable != null && !topPythonExecutable.isBlank()) {
                posixPython = Setting.given(new PosixPythonExecutable(topPythonExecutable));
            }
            if (rawAllowedRoot != null && !rawAllowedRoot.isBlank()) {
                allowedRoot = Setting.given(new PosixRemotePath(rawAllowedRoot));
            }
        }
        return new Target(
            new TargetId(id),
            new TargetDisplayName(resolvedName),
            new ProfileAlias(readProfile),
            new ProfileAlias(writeProfile),
            new ProfileAlias(credentialRevision),
            Toggle.of(enabled),
            os,
            windowsRuntime,
            posixPython,
            queueCapacity,
            maxConcurrency,
            desktop,
            allowedRoot
        );
    }

    private WindowsParsed readWindows(JsonParser parser) {
        String pythonExecutable = null;
        boolean seenPython = false;
        String workdir = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            switch (field) {
                case "pythonExecutable", "python" -> {
                    if (seenPython) {
                        throw new IllegalArgumentException("Duplicate field in windows block: " + field);
                    }
                    seenPython = true;
                    pythonExecutable = readOptionalString(parser, token);
                }
                case "workdir" -> workdir = readOptionalString(parser, token);
                default -> throw new IllegalArgumentException("Unknown field in windows block: " + field);
            }
        }
        return new WindowsParsed(pythonExecutable, workdir);
    }

    private static TargetOs parseOs(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "linux" -> TargetOs.LINUX;
            case "windows" -> TargetOs.WINDOWS;
            default -> throw new IllegalArgumentException("Unsupported target os: " + value);
        };
    }

    private static String readRequiredString(JsonParser parser, JsonToken token, String field) {
        if (token != JsonToken.VALUE_STRING) {
            throw new IllegalArgumentException(field + " must be a string");
        }
        return parser.getString();
    }

    private static String readOptionalString(JsonParser parser, JsonToken token) {
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token != JsonToken.VALUE_STRING) {
            throw new IllegalArgumentException("Expected string or null");
        }
        return parser.getString();
    }

    private static boolean readBoolean(JsonParser parser, JsonToken token, String field) {
        if (token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return parser.getBooleanValue();
    }

    private static CapacityOverride readCapacityOverride(JsonParser parser, JsonToken token, String field) {
        if (token == JsonToken.VALUE_NULL) {
            return new CapacityOverride.Inherited();
        }
        if (token != JsonToken.VALUE_NUMBER_INT) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return new CapacityOverride.Explicit(new Capacity(parser.getIntValue()));
    }

    private static DesktopSettings readDesktop(JsonParser parser, JsonToken startToken) {
        if (startToken == JsonToken.VALUE_NULL) {
            return new DesktopSettings.NoDesktop();
        }
        if (startToken != JsonToken.START_OBJECT) {
            throw new IllegalArgumentException("desktop must be a JSON object");
        }
        String backendRaw = null;
        boolean enabled = true;
        Integer port = null;
        String credentialRef = null;
        Integer width = null;
        Integer height = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            switch (field) {
                case "backend" -> backendRaw = readOptionalString(parser, token);
                case "enabled" -> enabled = readBoolean(parser, token, "desktop.enabled");
                case "port" -> port = readOptionalInteger(parser, token, "desktop.port");
                case "credentialRef" -> credentialRef = readOptionalString(parser, token);
                case "width" -> width = readOptionalInteger(parser, token, "desktop.width");
                case "height" -> height = readOptionalInteger(parser, token, "desktop.height");
                default -> throw new IllegalArgumentException("Unknown field in desktop block: " + field);
            }
        }
        if (backendRaw == null || backendRaw.isBlank()) {
            if (!enabled && port == null && (credentialRef == null || credentialRef.isBlank()) && width == null && height == null) {
                return new DesktopSettings.NoDesktop();
            }
            throw new IllegalArgumentException("desktop.backend is required");
        }
        DesktopBackend backend = DesktopBackend.fromWire(backendRaw);
        if ((width == null) != (height == null)) {
            throw new IllegalArgumentException("desktop.width and desktop.height must be specified together");
        }
        DesktopGeometry geometry = width != null ? new DesktopGeometry(width, height) : DesktopGeometry.standard();
        return switch (backend) {
            case NONE -> {
                if (port != null || (credentialRef != null && !credentialRef.isBlank()) || width != null || height != null) {
                    throw new IllegalArgumentException("desktop backend 'none' does not accept port, credentialRef, or geometry");
                }
                yield new DesktopSettings.NoDesktop();
            }
            case RFB -> {
                if (credentialRef != null && !credentialRef.isBlank()) {
                    throw new IllegalArgumentException("desktop backend 'rfb' does not accept credentialRef");
                }
                if (port == null) {
                    throw new IllegalArgumentException("desktop backend 'rfb' requires port");
                }
                yield new DesktopSettings.AttachedRfb(Toggle.of(enabled), port, geometry);
            }
            case XVNC -> {
                if (port != null || (credentialRef != null && !credentialRef.isBlank())) {
                    throw new IllegalArgumentException("desktop backend 'xvnc' does not accept port or credentialRef");
                }
                yield new DesktopSettings.ManagedXvnc(Toggle.of(enabled), geometry);
            }
            case RDP -> {
                if (port != null) {
                    throw new IllegalArgumentException("desktop backend 'rdp' does not accept port");
                }
                if (credentialRef == null || credentialRef.isBlank()) {
                    throw new IllegalArgumentException("desktop backend 'rdp' requires credentialRef");
                }
                yield new DesktopSettings.Rdp(Toggle.of(enabled), SecretReference.parse(credentialRef.trim()), geometry);
            }
        };
    }

    private static Integer readOptionalInteger(JsonParser parser, JsonToken token, String field) {
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token != JsonToken.VALUE_NUMBER_INT) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        return parser.getIntValue();
    }

    private record WindowsParsed(String pythonExecutable, String workdir) {
    }
}
