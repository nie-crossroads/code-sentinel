package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.review.FileSelector;

import javax.xml.XMLConstants;
import javax.xml.stream.*;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;

import static io.github.codesentinel.core.model.CodeEvidence.*;
import static javax.xml.stream.XMLStreamConstants.*;

/** 本地解析显式提供的 MyBatis 上下文。原 XML、表名、原始 SQL 和值都不进入证据。 */
public final class MapperStatements {
    private record Statement(Reason reason, String summary) {}
    private record Key(String namespace, String id) {}
    private static final Statement AMBIGUOUS = new Statement(Reason.AMBIGUOUS, "Mapper 重名或重载，无法唯一关联 SQL");
    private static final Statement UNKNOWN = new Statement(Reason.DYNAMIC, "Mapper 动态片段或语法未解析，写入列及条件未知");
    private static final Set<String> TAGS = Set.of("update", "delete", "insert", "select");
    private static final Pattern COLUMN = Pattern.compile("(?i)^(?:[a-z_]\\w*\\.)?([a-z_][a-z_0-9]{0,40})\\s*=");
    private static final Pattern WHERE = Pattern.compile("\\bwhere\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern UPDATE = Pattern.compile(
            "(?i)^update\\s+[\\w.]+\\s+(?:(?:as\\s+)?\\w+\\s+)?set\\s+");
    private final Map<Key, Statement> index = new HashMap<>();

    public MapperStatements(Map<String, String> xml) {
        if (xml.isEmpty()) return;
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException("禁止读取外部资源"); });
        for (var file : xml.entrySet()) {
            if (!FileSelector.mapperXml(file.getKey())) continue;
            try {
                String text = file.getValue();
                var reader = factory.createXMLStreamReader(new StringReader(text.startsWith("\uFEFF") ? text.substring(1) : text));
                try {
                    var statements = parse(reader);
                    statements.forEach((key, value) -> index.merge(key, value, (a, b) -> AMBIGUOUS));
                } finally {
                    reader.close();
                }
            } catch (XMLStreamException ignored) {
                // 放弃整个文档，不把半份解析结果或携带 XML 原文的异常送入报告。
            }
        }
    }

    private static Map<Key, Statement> parse(XMLStreamReader reader) throws XMLStreamException {
        var result = new HashMap<Key, Statement>();
        String namespace = null, tag = null, id = null;
        int depth = 0;
        var sql = new StringBuilder();
        boolean dynamic = false;
        while (reader.hasNext()) {
            switch (reader.next()) {
                case DTD -> {
                    // MyBatis 常用外部 DOCTYPE 声明可以出现，但不加载。拒绝内部实体子集。
                    if (reader.getText().contains("[")) return Map.of();
                }
                case ENTITY_REFERENCE -> { return Map.of(); }
                case START_ELEMENT -> {
                    if (++depth > 64 || reader.getNamespaceURI() != null) return Map.of();
                    if (depth == 1) {
                        namespace = reader.getAttributeValue(null, "namespace");
                        if (!reader.getLocalName().equals("mapper") || namespace == null || namespace.length() > 512)
                            return Map.of();
                    } else if (depth == 2) {
                        tag = reader.getLocalName();
                        id = reader.getAttributeValue(null, "id");
                        dynamic = reader.getAttributeValue(null, "databaseId") != null
                                || reader.getAttributeValue(null, "lang") != null;
                        sql.setLength(0);
                    } else dynamic = true;
                }
                case CHARACTERS, CDATA -> {
                    if (!dynamic && depth == 2) {
                        if (sql.length() + reader.getTextLength() > 8192) dynamic = true;
                        else sql.append(reader.getText());
                    }
                }
                case END_ELEMENT -> {
                    if (depth-- == 2 && TAGS.contains(tag) && id != null && id.length() <= 256) {
                        if (result.size() >= 4096) return Map.of();
                        result.merge(new Key(namespace, id), dynamic ? UNKNOWN : summarize(tag, sql.toString()),
                                (a, b) -> AMBIGUOUS);
                    }
                }
            }
        }
        return result;
    }

    /** 同时落到接口和已解析的调用点，便于在 Service 组核对真实决策行。 */
    public void inspect(SourceUnit file, Node at, MethodDeclaration method, String symbol,
                        String caller, List<CodeEvidence> output) {
        if (index.isEmpty() || symbol == null || method.getBody().isPresent()
                || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || !type.isInterface() || !type.isTopLevelType()) return;
        String namespace = type.getFullyQualifiedName().orElse(null);
        String name = method.getNameAsString();
        var sql = index.get(new Key(namespace, name));
        if (sql == null) return;
        if (type.getMethodsByName(name).size() != 1) sql = AMBIGUOUS;
        output.add(file.evidence(at, Kind.MAPPER_SQL, symbol, caller, sql.reason(), sql.summary()));
    }

    private static Statement summarize(String tag, String sql) {
        String top = outerSql(sql);
        if (top == null) return UNKNOWN;
        String action = tag.toUpperCase(Locale.ROOT);
        if (!top.toUpperCase(Locale.ROOT).startsWith(action + " ")) return UNKNOWN;
        if (!tag.equals("update") && !tag.equals("delete")) return new Statement(Reason.NONE, action);
        var where = WHERE.matcher(top);
        int end = where.find() ? where.start() : top.length();
        String filter = end == top.length() ? "未见外层 WHERE，核对影响范围及读取入口" : "有外层 WHERE";
        if (tag.equals("delete")) return new Statement(Reason.NONE, action + "，" + filter);
        var update = UPDATE.matcher(top);
        if (!update.find() || update.end() >= end) return UNKNOWN;
        var columns = new StringJoiner(",");
        for (String assignment : top.substring(update.end(), end).split(",")) {
            var match = COLUMN.matcher(assignment.strip());
            if (!match.find()) return UNKNOWN;
            if (columns.length() + match.group(1).length() > 80) {
                columns.add("…");
                break;
            }
            columns.add(match.group(1));
        }
        return new Statement(Reason.NONE, "UPDATE 赋值列 " + columns + "，" + filter);
    }

    // 屏蔽绑定参数、字符串和嵌套子查询，子查询里的 WHERE 不约束外层 UPDATE。
    private static String outerSql(String sql) {
        if (sql.contains("${") || sql.contains("/*") || sql.contains("--") || sql.contains("\\")) return null;
        var top = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '#' && sql.startsWith("#{", i)) {
                i = sql.indexOf('}', i + 2);
                if (i < 0) return null;
                c = '?';
            } else if (c == '\'' || c == '"') {
                i = sql.indexOf(c, i + 1);
                if (i < 0) return null;
                c = '?';
            } else if (c == '`') {
                int end = sql.indexOf(c, i + 1);
                if (end < 0 || !sql.substring(i + 1, end).matches("[A-Za-z_][A-Za-z0-9_]*")) return null;
                if (depth == 0) top.append(sql, i + 1, end);
                i = end;
                continue;
            } else if (c == '(') {
                if (depth++ == 0) top.append('?');
            } else if (c == ')') {
                if (--depth < 0) return null;
                c = ' ';
            } else if (c == '#' || c == ';' && !sql.substring(i + 1).isBlank()) return null;
            if (depth == 0) top.append(c);
        }
        return depth == 0 ? top.toString().strip().replaceAll("\\s+", " ") : null;
    }
}
