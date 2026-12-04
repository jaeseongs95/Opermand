package io.github.jaeseongs95.opermand.web.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Computes deterministic per-tool SHA-256 fingerprints across three independent axes:
 * <ol>
 *   <li>Implementation source ({@code .java} of the {@link McpTool} class and declared collaborators, LF-normalized)</li>
 *   <li>Tool wire schema ({@code mcp/tools/<name>.json} canonicalized without prose {@code description} fields)</li>
 *   <li>Recursive response DTO contract tree (records, sealed hierarchies, enums, and nested fields)</li>
 * </ol>
 */
final class McpToolFingerprintCalculator {

    private static final String PROJECT_PACKAGE_PREFIX = "io.github.jaeseongs95.opermand.";
    static final String DESCRIPTION_SHA256_FIELD = "descriptionSha256";

    private final JsonMapper jsonMapper;
    private final Path mainJavaRoot;
    private final Path mainResourcesRoot;

    McpToolFingerprintCalculator(JsonMapper jsonMapper, Path mainJavaRoot) {
        this(jsonMapper, mainJavaRoot, mainJavaRoot.getParent().resolve("resources"));
    }

    McpToolFingerprintCalculator(JsonMapper jsonMapper, Path mainJavaRoot, Path mainResourcesRoot) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.mainJavaRoot = Objects.requireNonNull(mainJavaRoot, "mainJavaRoot");
        this.mainResourcesRoot = Objects.requireNonNull(mainResourcesRoot, "mainResourcesRoot");
    }

    ToolFingerprint compute(McpTool tool) {
        Objects.requireNonNull(tool, "tool");
        List<Class<?>> sourceClasses = collectSourceClasses(tool);
        String sourcePayload = buildSourcePayload(sourceClasses);
        String schemaPayload = buildSchemaPayload(readToolSchema(tool.toolName()));
        String dtoPayload = buildDtoContractPayload(tool.responseContractTypes());
        return assemble(tool.toolName(), tool.getClass().getName(), sourcePayload, schemaPayload, dtoPayload);
    }

    ToolContractDetails inspect(McpTool tool) {
        Objects.requireNonNull(tool, "tool");
        List<Class<?>> sourceClasses = collectSourceClasses(tool);
        List<Path> sourceFiles = new ArrayList<>();
        for (Class<?> cls : sourceClasses) {
            Class<?> topLevel = topLevelClass(cls);
            sourceFiles.add(mainJavaRoot.resolve(topLevel.getName().replace('.', '/') + ".java"));
        }
        JsonNode schemaNode = readToolSchema(tool.toolName());
        String sourcePayload = buildSourcePayload(sourceClasses);
        String schemaPayload = buildSchemaPayload(schemaNode);
        Map<String, String> dtoDescriptors = describeDtoContractTree(tool.responseContractTypes());
        String dtoPayload = formatDtoPayload(dtoDescriptors);
        ToolFingerprint fingerprint = assemble(tool.toolName(), tool.getClass().getName(), sourcePayload, schemaPayload, dtoPayload);
        return new ToolContractDetails(
            tool.toolName(),
            tool.getClass().getName(),
            List.copyOf(sourceFiles),
            mainResourcesRoot.resolve("mcp").resolve("tools").resolve(tool.toolName() + ".json"),
            schemaNode,
            List.copyOf(dtoDescriptors.values()),
            fingerprint
        );
    }

    ToolFingerprint computeFromParts(
        String toolName,
        String className,
        String normalizedSourceText,
        JsonNode toolSchemaNode,
        List<Class<?>> responseContractTypes
    ) {
        String sourcePayload = "CLASS:" + className + "\n" + normalizeLf(normalizedSourceText) + "\n";
        String schemaPayload = buildSchemaPayload(toolSchemaNode);
        String dtoPayload = buildDtoContractPayload(responseContractTypes);
        return assemble(toolName, className, sourcePayload, schemaPayload, dtoPayload);
    }

    private ToolFingerprint assemble(
        String toolName,
        String className,
        String sourcePayload,
        String schemaPayload,
        String dtoPayload
    ) {
        String sourceSha = sha256Hex(sourcePayload);
        String schemaSha = sha256Hex(schemaPayload);
        String dtoSha = sha256Hex(dtoPayload);
        String combined = sha256Hex(
            "v1\ntool=" + toolName
                + "\nclass=" + className
                + "\nsource=" + sourceSha
                + "\nschema=" + schemaSha
                + "\ndto=" + dtoSha + "\n"
        );
        return new ToolFingerprint(toolName, className, sourceSha, schemaSha, dtoSha, combined);
    }

    private List<Class<?>> collectSourceClasses(McpTool tool) {
        Set<Class<?>> unique = new LinkedHashSet<>();
        unique.add(tool.getClass());
        if (tool.additionalContractSources() != null) {
            unique.addAll(tool.additionalContractSources());
        }
        List<Class<?>> sorted = new ArrayList<>(unique);
        sorted.sort(Comparator.comparing(Class::getName));
        return sorted;
    }

    private String buildSourcePayload(List<Class<?>> classes) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> cls : classes) {
            Class<?> topLevel = topLevelClass(cls);
            Path sourcePath = mainJavaRoot.resolve(topLevel.getName().replace('.', '/') + ".java");
            if (!Files.isRegularFile(sourcePath)) {
                throw new IllegalStateException("Expected MCP tool source file not found: " + sourcePath);
            }
            try {
                String content = Files.readString(sourcePath, StandardCharsets.UTF_8);
                sb.append("CLASS:").append(topLevel.getName()).append('\n')
                    .append(normalizeLf(content)).append('\n');
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed reading MCP tool source: " + sourcePath, ex);
            }
        }
        return sb.toString();
    }

    private JsonNode readToolSchema(String toolName) {
        Path filePath = mainResourcesRoot.resolve("mcp").resolve("tools").resolve(toolName + ".json");
        if (Files.isRegularFile(filePath)) {
            try {
                return jsonMapper.readTree(Files.readString(filePath, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed reading MCP tool schema file: " + filePath, ex);
            }
        }
        String resource = "mcp/tools/" + toolName + ".json";
        try (InputStream in = McpToolFingerprintCalculator.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("MCP tool schema resource not found on classpath: " + resource);
            }
            return jsonMapper.readTree(in);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading MCP tool schema: " + resource, ex);
        }
    }

    private String buildSchemaPayload(JsonNode node) {
        JsonNode canonical = canonicalizeSchemaNode(node, false);
        return jsonMapper.writeValueAsString(canonical);
    }

    /**
     * Produces a deterministic JSON tree sorted by object key, omitting prose {@code description}
     * and recorded {@code descriptionSha256} fields except when they are actual schema property
     * names inside {@code properties}.
     */
    private JsonNode canonicalizeSchemaNode(JsonNode node, boolean insidePropertiesMap) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(entry -> {
                String key = entry.getKey();
                if (!insidePropertiesMap && ("description".equals(key) || DESCRIPTION_SHA256_FIELD.equals(key))) {
                    return;
                }
                boolean childIsPropertiesMap = !insidePropertiesMap && "properties".equals(key);
                sorted.put(key, canonicalizeSchemaNode(entry.getValue(), childIsPropertiesMap));
            });
            ObjectNode out = jsonMapper.createObjectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            ArrayNode arr = jsonMapper.createArrayNode();
            for (JsonNode item : node) {
                arr.add(canonicalizeSchemaNode(item, false));
            }
            return arr;
        }
        return node;
    }

    private String buildDtoContractPayload(List<Class<?>> rootTypes) {
        return formatDtoPayload(describeDtoContractTree(rootTypes));
    }

    private Map<String, String> describeDtoContractTree(List<Class<?>> rootTypes) {
        if (rootTypes == null || rootTypes.isEmpty()) {
            return Map.of();
        }
        Deque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = new LinkedHashSet<>();
        for (Class<?> root : rootTypes) {
            enqueueIfProjectType(root, queue, visited);
        }

        Map<String, String> descriptors = new TreeMap<>();
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            descriptors.put(current.getName(), describeType(current, queue, visited));
        }
        return descriptors;
    }

    private String formatDtoPayload(Map<String, String> descriptors) {
        if (descriptors.isEmpty()) {
            return "DTO:NONE\n";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : descriptors.entrySet()) {
            sb.append(entry.getValue()).append('\n');
        }
        return sb.toString();
    }

    private String describeType(Class<?> type, Deque<Class<?>> queue, Set<Class<?>> visited) {
        StringBuilder sb = new StringBuilder();
        if (type.isRecord()) {
            sb.append("RECORD ").append(type.getName()).append('[');
            RecordComponent[] components = type.getRecordComponents();
            for (int i = 0; i < components.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                RecordComponent comp = components[i];
                sb.append(comp.getName()).append(':').append(canonicalTypeName(comp.getGenericType(), queue, visited));
                String jsonName = jsonPropertyName(comp);
                if (jsonName != null) {
                    sb.append("@json=").append(jsonName);
                }
            }
            sb.append(']');
            return sb.toString();
        }
        if (type.isEnum()) {
            sb.append("ENUM ").append(type.getName()).append('[');
            Object[] constants = type.getEnumConstants();
            Method wireMethod = findPublicNoArgMethod(type, "wire");
            if (constants != null) {
                for (int i = 0; i < constants.length; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    Enum<?> constant = (Enum<?>) constants[i];
                    sb.append(constant.name());
                    if (wireMethod != null) {
                        try {
                            Object wireVal = wireMethod.invoke(constant);
                            sb.append('=').append(wireVal);
                        } catch (ReflectiveOperationException ex) {
                            throw new IllegalStateException("Failed invoking wire() on " + type.getName(), ex);
                        }
                    }
                }
            }
            sb.append(']');
            return sb.toString();
        }
        if (type.isSealed()) {
            sb.append("SEALED ").append(type.getName()).append('[');
            Class<?>[] permitted = type.getPermittedSubclasses();
            Set<String> permittedNames = new TreeSet<>();
            if (permitted != null) {
                for (Class<?> sub : permitted) {
                    permittedNames.add(sub.getName());
                    enqueueIfProjectType(sub, queue, visited);
                }
            }
            sb.append(String.join(",", permittedNames)).append(']');
            return sb.toString();
        }
        sb.append(type.isInterface() ? "INTERFACE " : "CLASS ").append(type.getName()).append('[');
        Field[] fields = type.getDeclaredFields();
        List<Field> instanceFields = new ArrayList<>();
        for (Field f : fields) {
            if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                instanceFields.add(f);
            }
        }
        instanceFields.sort(Comparator.comparing(Field::getName));
        for (int i = 0; i < instanceFields.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Field f = instanceFields.get(i);
            sb.append(f.getName()).append(':').append(canonicalTypeName(f.getGenericType(), queue, visited));
            String jsonName = jsonPropertyName(f);
            if (jsonName != null) {
                sb.append("@json=").append(jsonName);
            }
        }
        sb.append(']');
        return sb.toString();
    }

    private String canonicalTypeName(Type type, Deque<Class<?>> queue, Set<Class<?>> visited) {
        if (type instanceof Class<?> cls) {
            if (cls.isArray()) {
                return canonicalTypeName(cls.getComponentType(), queue, visited) + "[]";
            }
            enqueueIfProjectType(cls, queue, visited);
            return cls.getName();
        }
        if (type instanceof ParameterizedType pt) {
            StringBuilder sb = new StringBuilder();
            sb.append(canonicalTypeName(pt.getRawType(), queue, visited)).append('<');
            Type[] args = pt.getActualTypeArguments();
            for (int i = 0; i < args.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(canonicalTypeName(args[i], queue, visited));
            }
            sb.append('>');
            return sb.toString();
        }
        if (type instanceof GenericArrayType gat) {
            return canonicalTypeName(gat.getGenericComponentType(), queue, visited) + "[]";
        }
        if (type instanceof WildcardType wt) {
            Type[] upper = wt.getUpperBounds();
            Type[] lower = wt.getLowerBounds();
            if (lower.length > 0) {
                return "? super " + canonicalTypeName(lower[0], queue, visited);
            }
            if (upper.length > 0 && upper[0] != Object.class) {
                return "? extends " + canonicalTypeName(upper[0], queue, visited);
            }
            return "?";
        }
        if (type instanceof TypeVariable<?> tv) {
            return tv.getName();
        }
        return type.getTypeName();
    }

    private void enqueueIfProjectType(Class<?> cls, Deque<Class<?>> queue, Set<Class<?>> visited) {
        if (cls == null || cls.isPrimitive() || cls.isArray()) {
            return;
        }
        if (!cls.getName().startsWith(PROJECT_PACKAGE_PREFIX)) {
            return;
        }
        if (visited.add(cls)) {
            queue.add(cls);
        }
    }

    private static Method findPublicNoArgMethod(Class<?> type, String name) {
        try {
            Method m = type.getMethod(name);
            return Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()) ? m : null;
        } catch (NoSuchMethodException ex) {
            return null;
        }
    }

    private static String jsonPropertyName(AnnotatedElement element) {
        JsonProperty ann = element.getAnnotation(JsonProperty.class);
        if (ann == null || ann.value().isBlank()) {
            return null;
        }
        return ann.value();
    }

    private static Class<?> topLevelClass(Class<?> cls) {
        Class<?> current = cls;
        while (current.getEnclosingClass() != null) {
            current = current.getEnclosingClass();
        }
        return current;
    }

    private static String normalizeLf(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    record ToolContractDetails(
        String toolName,
        String className,
        List<Path> sourceFiles,
        Path toolJsonPath,
        JsonNode schemaNode,
        List<String> dtoDescriptors,
        ToolFingerprint fingerprint
    ) {
    }

    record ToolFingerprint(
        String toolName,
        String className,
        String sourceSha256,
        String schemaSha256,
        String dtoContractSha256,
        String combinedSha256
    ) {
        Map<String, Object> toOrderedMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("className", className);
            m.put("sourceSha256", sourceSha256);
            m.put("schemaSha256", schemaSha256);
            m.put("dtoContractSha256", dtoContractSha256);
            m.put("combinedSha256", combinedSha256);
            return m;
        }
    }
}
