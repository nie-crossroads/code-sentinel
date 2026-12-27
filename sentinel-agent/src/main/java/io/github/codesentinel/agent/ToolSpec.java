package io.github.codesentinel.agent;

import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

import static java.util.Map.entry;

/** 单一白名单同时生成供应商声明、Spring 工具和入参校验。问号后缀表示可省略。 */
record ToolSpec(String name, String description, String... fields) {
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    static final List<ToolSpec> ALL = List.of(
            new ToolSpec("readFile", "读取指定侧连续原文，起止行从 1 计，最多 40 行", "path", "side", "start", "end"),
            new ToolSpec("readDiff", "读取目标变更及新旧行。可从第 offset 个块开始，首块为 0", "path", "offset?"),
            new ToolSpec("findFiles", "按路径子串查找本组文件", "query"),
            new ToolSpec("searchCode", "按字面量搜索指定侧的本组代码", "query", "side"),
            new ToolSpec("findDefinition", "以完整签名查声明", "symbol", "side"),
            new ToolSpec("findReferences", "以完整签名查调用及直接实现", "symbol", "side"),
            new ToolSpec("findRelatedTests", "查关联测试，未执行测试", "path"),
            new ToolSpec("submitFinding", "提交一个变更引入的候选。snippet 逐字摘自原文，可附起始行和完整方法签名",
                    "snapshotId", "rule", "severity", "title", "path", "side", "snippet", "trigger",
                    "impact", "advice", "verify", "line?", "symbol?"),
            new ToolSpec("resolveFinding", "复核上一条候选，reason 说明反证检查结果与成立前提", "decision", "reason"),
            new ToolSpec("finishReview", "全部目标已审且所有候选已复核，显式结束", "snapshotId"));

    private static final Map<String, List<String>> VALUES = Map.ofEntries(
            entry("severity", List.of("high", "medium", "low")), entry("side", List.of("new", "old")),
            entry("decision", List.of("confirm", "withdraw")));
    private static final Set<String> NUMBERS = Set.of("start", "end", "line", "offset");

    ToolDefinition definition() {
        var properties = new LinkedHashMap<String, Object>();
        var required = new ArrayList<String>();
        for (String field : fields) {
            var key = field.replace("?", "");
            if (!field.endsWith("?")) required.add(key);
            properties.put(key, VALUES.containsKey(key) ? Map.of("type", "string", "enum", VALUES.get(key))
                    : Map.of("type", NUMBERS.contains(key) ? "integer" : "string"));
        }
        return ToolDefinition.builder().name(name).description(description).inputSchema(JSON.writeValueAsString(
                Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false))).build();
    }

    JsonNode parse(String raw) {
        if (raw == null || raw.length() > 16384) throw new IllegalArgumentException();
        var args = JSON.readTree(raw);
        if (args == null || !args.isObject()) throw new IllegalArgumentException();
        int present = 0;
        for (String field : fields) {
            String key = field.replace("?", "");
            var value = args.get(key);
            if (value == null && field.endsWith("?")) continue;
            if (value == null) throw new IllegalArgumentException();
            if (NUMBERS.contains(key)) {
                if (!value.isInt() || value.asInt() < (key.equals("offset") ? 0 : 1)) throw new IllegalArgumentException();
            } else if (!value.isString() || value.asString().isBlank() || value.asString().length() > 2048
                    || VALUES.containsKey(key) && !VALUES.get(key).contains(value.asString())) {
                throw new IllegalArgumentException();
            }
            present++;
        }
        if (present != args.size()) throw new IllegalArgumentException();
        return args;
    }
}
