package com.lrj.platform.eval;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 只读解析 AgentScope Python runner 输出的统一 shadow-report artifact。
 * Java eval-service 不重新执行 Agent shadow，也不成为该报告的在线权威。
 */
public class AgentScopeShadowReportReader {

    private final ObjectMapper mapper;

    public AgentScopeShadowReportReader(ObjectMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper);
    }

    public ShadowReportSummary read(InputStream input) {
        try {
            JsonNode root = mapper.readTree(input);
            String schemaVersion = requiredText(root, "schema_version");
            if (!"4".equals(schemaVersion)) {
                throw new IllegalArgumentException(
                        "unsupported shadow report schema_version: " + schemaVersion);
            }
            String suite = requiredText(root, "suite");
            Instant generatedAt = Instant.parse(requiredText(root, "generated_at"));
            int runs = requiredPositiveInt(root, "runs_per_case");
            JsonNode dataset = requiredObject(root, "dataset");
            String datasetSchema = requiredText(dataset, "schemaVersion");
            if (!"agent-evaluation-dataset-ref.v1".equals(datasetSchema)) {
                throw new IllegalArgumentException(
                        "unsupported shadow report dataset schema: " + datasetSchema);
            }
            String datasetId = requiredText(dataset, "datasetId");
            String datasetVersion = requiredText(dataset, "version");
            if (!datasetVersion.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException(
                        "shadow report dataset version must be a SHA-256 digest");
            }
            requiredText(dataset, "kind");
            JsonNode gate = requiredObject(root, "gate");
            boolean passed = requiredBoolean(gate, "passed");
            List<String> regressions = strings(gate.path("regressions"));
            JsonNode samples = root.path("samples");
            if (!samples.isArray()) {
                throw new IllegalArgumentException("shadow report samples must be an array");
            }
            return new ShadowReportSummary(
                    suite,
                    generatedAt,
                    runs,
                    datasetId,
                    datasetVersion,
                    passed,
                    regressions,
                    samples.size());
        } catch (JacksonException exception) {
            throw new IllegalArgumentException("invalid AgentScope shadow report JSON", exception);
        }
    }

    private static JsonNode requiredObject(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.isObject()) {
            throw new IllegalArgumentException("shadow report field is required: " + field);
        }
        return value;
    }

    private static String requiredText(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.isString() || value.stringValue().isBlank()) {
            throw new IllegalArgumentException("shadow report field is required: " + field);
        }
        return value.stringValue();
    }

    private static int requiredPositiveInt(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.canConvertToInt() || value.asInt() < 1) {
            throw new IllegalArgumentException("shadow report field must be positive: " + field);
        }
        return value.asInt();
    }

    private static boolean requiredBoolean(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.isBoolean()) {
            throw new IllegalArgumentException("shadow report field must be boolean: " + field);
        }
        return value.asBoolean();
    }

    private static List<String> strings(JsonNode value) {
        if (!value.isArray()) {
            throw new IllegalArgumentException("shadow report regressions must be an array");
        }
        List<String> result = new ArrayList<>();
        value.forEach(item -> {
            if (!item.isString()) {
                throw new IllegalArgumentException("shadow report regression must be text");
            }
            result.add(item.stringValue());
        });
        return List.copyOf(result);
    }

    public record ShadowReportSummary(
            String suite,
            Instant generatedAt,
            int runsPerCase,
            String datasetId,
            String datasetVersion,
            boolean passed,
            List<String> regressions,
            int sampleCount
    ) {}
}
