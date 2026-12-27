package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.ReviewReport.FailOn;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.util.*;

record ReportOptions(Set<Format> formats, boolean open, FailOn threshold) {
    static Set<Format> formats(String input) {
        var result = EnumSet.noneOf(Format.class);
        for (String value : input.split(",", -1)) {
            try {
                result.add(Format.valueOf(value.strip().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("--format 不支持空值或未知格式，请使用 console、html、json");
            }
        }
        return result;
    }

    static FailOn threshold(String value) {
        try {
            return FailOn.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("policy.failOn 或 --fail-on 仅支持 none、high、medium、low");
        }
    }

    static ReportOptions resolve(String yaml, String format, boolean open, String failOn, boolean ci) {
        String configured = "console,html,json";
        boolean auto = false;
        FailOn threshold = FailOn.NONE;
        if (yaml != null && !yaml.isBlank()) {
            try {
                var root = YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build().readTree(yaml);
                if (!root.isObject()) throw invalid();
                var report = section(root, "report", Set.of("formats", "openBrowser"));
                var policy = section(root, "policy", Set.of("failOn"));
                if (report.has("formats")) {
                    var list = report.get("formats");
                    if (!list.isArray() || list.isEmpty()) throw invalid();
                    var values = new StringJoiner(",");
                    for (var item : list) {
                        if (!item.isString() || item.asString().contains(",")) throw invalid();
                        values.add(item.asString());
                    }
                    configured = values.toString();
                    if (formats(configured).contains(Format.MARKDOWN)) throw invalid();
                }
                if (report.has("openBrowser")) {
                    if (!report.get("openBrowser").isBoolean()) throw invalid();
                    auto = report.get("openBrowser").asBoolean();
                }
                if (policy.has("failOn")) {
                    if (!policy.get("failOn").isString()) throw invalid();
                    threshold = threshold(policy.get("failOn").asString());
                }
            } catch (JacksonException e) {
                throw invalid();
            }
        }
        Set<Format> requested = formats(format == null ? configured : format);
        boolean launch = open || auto && !ci && format == null;
        if (launch && !requested.contains(Format.HTML)) throw new IllegalArgumentException("打开报告要求生成 HTML");
        return new ReportOptions(requested, launch, failOn == null ? threshold : threshold(failOn));
    }

    private static JsonNode section(JsonNode root, String name, Set<String> keys) {
        var node = root.path(name);
        if (!node.isMissingNode() && (!node.isObject() || !keys.containsAll(node.propertyNames()))) throw invalid();
        return node;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请检查 codesentinel.yml 的 report.formats、report.openBrowser 和 policy.failOn");
    }
}
