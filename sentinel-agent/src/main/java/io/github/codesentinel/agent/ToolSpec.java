package io.github.codesentinel.agent;

import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

import static java.util.Map.entry;

/** 单一白名单同时生成供应商声明、Spring 工具和入参校验。问号后缀表示可省略。 */
record ToolSpec(String name, String description, List<Integer> lines, List<String> signatures, String... fields) {
    ToolSpec(String name, String description, String... fields) {
        this(name, description, List.of(), List.of(), fields);
    }
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final ToolSpec RESOLVE = new ToolSpec("resolveFinding",
            "先写简短事实依据。合法条件下会违约选 violated 并 confirm，已保护选 protected、证据不足选 unproven，后两者均 withdraw。全部审完 next=finish，否则 next=continue",
            "reason", "assessment", "decision", "next?");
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
            RESOLVE,
            new ToolSpec("finishReview", "全部目标已审且所有候选已复核，显式结束", "snapshotId"));

    static List<ToolSpec> direct(CompactAddition file, List<String> signatures) {
        var lines = file.numberedLines().entrySet().stream().filter(e -> !e.getValue().isBlank())
                .map(Map.Entry::getKey).toList();
        var fields = new ArrayList<>(List.of("line", "rule", "severity", "title", "trigger", "impact", "advice", "verify"));
        if (!signatures.isEmpty()) fields.add("symbol?");
        return List.of(new ToolSpec("submitFinding", "选择出现问题的非空目标行。只填写已声明的参数，rule 为简短的缺陷类别标识",
                        lines, signatures, fields.toArray(String[]::new)),
                RESOLVE, new ToolSpec("finishReview", "通读全部变更后没有待报告问题，说明判定依据并显式结束", "reason"));
    }

    static final List<ToolSpec> FULL = List.of(
            new ToolSpec("submitFinding", "选择本片目标的 file 编号和原文行号 line，引用根因所在的非空行",
                    "file", "line", "rule", "severity", "title", "trigger", "impact", "advice", "verify"),
            RESOLVE, new ToolSpec("finishReview", "本片所有目标已审完且无待复核候选，简述依据并结束", "reason"));

    private static final Map<String, List<String>> VALUES = Map.ofEntries(
            entry("severity", List.of("high", "medium", "low")), entry("side", List.of("new", "old")),
            entry("assessment", List.of("violated", "protected", "unproven")),
            entry("decision", List.of("confirm", "withdraw")), entry("next", List.of("finish", "continue")));
    private static final Set<String> NUMBERS = Set.of("start", "end", "line", "offset", "file");

    ToolDefinition definition() {
        var properties = new LinkedHashMap<String, Object>();
        var required = new ArrayList<String>();
        for (String field : fields) {
            var key = field.replace("?", "");
            if (!field.endsWith("?")) required.add(key);
            var choices = choices(key);
            var type = NUMBERS.contains(key) ? "integer" : "string";
            properties.put(key, choices.isEmpty() ? Map.of("type", type) : Map.of("type", type, "enum", choices));
        }
        return ToolDefinition.builder().name(name).description(description).inputSchema(JSON.writeValueAsString(
                Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false))).build();
    }

    private List<?> choices(String key) {
        return switch (key) {
            case "line" -> lines;
            case "symbol" -> signatures;
            default -> VALUES.getOrDefault(key, List.of());
        };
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
            if (value == null) throw new InvalidField("缺少字段 " + key);
            if (NUMBERS.contains(key)) {
                if (!value.isInt() || value.asInt() < (key.equals("offset") ? 0 : 1))
                    throw new InvalidField(key + " 应为范围内的整数");
                if (key.equals("line") && !lines.isEmpty() && !lines.contains(value.asInt()))
                    throw new InvalidField("line 必须取自 addedLines 的非空行号");
            } else if (!value.isString() || value.asString().isBlank() || value.asString().length() > 2048
                    || !choices(key).isEmpty() && !choices(key).contains(value.asString())) {
                if (key.equals("symbol")) throw new InvalidField("请省略 symbol 或逐字复制可用签名");
                throw new InvalidField(key + " 应为非空短字符串" + (VALUES.containsKey(key) ? "，限选 " + VALUES.get(key) : ""));
            }
            present++;
        }
        if (present != args.size()) throw new InvalidField(!lines.isEmpty() && signatures.isEmpty()
                ? "仅按非空行号定位，省略 symbol、path 等未声明参数" : "含未声明的字段");
        return args;
    }

    // 只引用本地声明，绝不把原始参数或 Jackson 异常带进诊断。
    static final class InvalidField extends IllegalArgumentException {
        InvalidField(String message) { super(message); }
    }
}
