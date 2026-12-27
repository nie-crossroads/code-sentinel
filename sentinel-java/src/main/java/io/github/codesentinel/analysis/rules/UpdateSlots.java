package io.github.codesentinel.analysis.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 只接受完整的参数化单表 UPDATE。无法证明位置对应时不返回部分结果。 */
final class UpdateSlots {
    record Slot(String clause, String column) {}

    private static final int MAX_LENGTH = 4096;
    private static final int MAX_SLOTS = 16;
    private static final String ID = "[\\p{L}_][\\p{L}\\p{Nd}_]*+";
    private static final String SYMBOLS = ".,=?;";
    private static final Pattern TOKEN = Pattern.compile(ID + "|\"" + ID + "\"|`" + ID + "`|[" + SYMBOLS + "]");
    private static final Set<String> RESERVED = Set.of("UPDATE", "SET", "WHERE", "AND", "OR", "FROM", "AS",
            "JOIN", "SELECT", "INSERT", "DELETE", "RETURNING", "NULL", "DEFAULT", "NOT", "IS");

    private final List<String> tokens;
    private int at;
    private String schema;
    private String table;

    private UpdateSlots(List<String> tokens) {
        this.tokens = tokens;
    }

    static List<Slot> parse(String sql) {
        if (sql == null || sql.length() > MAX_LENGTH || sql.indexOf('\0') >= 0) return List.of();
        return new UpdateSlots(tokenize(sql)).read();
    }

    private List<Slot> read() {
        if (!take("UPDATE")) return List.of();
        table = name();
        if (table == null) return List.of();
        if (take(".")) {
            schema = table;
            table = name();
            if (table == null) return List.of();
        }
        var slots = new ArrayList<Slot>();
        if (!clause("SET", ",", slots) || !clause("WHERE", "AND", slots)) return List.of();
        take(";");
        return at == tokens.size() ? List.copyOf(slots) : List.of();
    }

    private boolean clause(String clause, String separator, List<Slot> slots) {
        if (!take(clause)) return false;
        do {
            if (slots.size() >= MAX_SLOTS) return false;
            String column = column();
            if (column == null || !take("=") || !take("?")) return false;
            if (clause.equals("SET") && slots.stream().anyMatch(s -> s.column().equalsIgnoreCase(column))) return false;
            slots.add(new Slot(clause, column));
        } while (take(separator));
        return true;
    }

    private String column() {
        String part = name();
        if (part == null) return null;
        if (take(".")) {
            String prefix = part;
            part = name();
            if (part == null) return null;
            if (take(".")) {
                if (schema == null || !matches(prefix, schema)) return null;
                prefix = part;
                part = name();
            }
            if (!matches(prefix, table) || part == null) return null;
        }
        return quoted(part) ? part.substring(1, part.length() - 1) : part;
    }

    private static boolean matches(String prefix, String target) {
        return quoted(target) ? target.equals(prefix) : target.equalsIgnoreCase(prefix);
    }

    private static boolean quoted(String token) {
        return token.charAt(0) == '"' || token.charAt(0) == '`';
    }

    private String name() {
        if (at == tokens.size()) return null;
        String token = tokens.get(at);
        if (SYMBOLS.indexOf(token.charAt(0)) >= 0 || RESERVED.contains(token.toUpperCase(Locale.ROOT))) return null;
        at++;
        return token;
    }

    private boolean take(String value) {
        if (at == tokens.size() || !value.equalsIgnoreCase(tokens.get(at))) return false;
        at++;
        return true;
    }

    // 注释作为词间分隔处理，不能把被注释隔开的标识符拼成一个词，也不能把注释里的 ? 算入位置。
    private static List<String> tokenize(String sql) {
        var tokens = new ArrayList<String>();
        var matcher = TOKEN.matcher(sql);
        int p = 0;
        while (p < sql.length()) {
            if (" \t\r\n\f".indexOf(sql.charAt(p)) >= 0) {
                p++;
            } else if (sql.startsWith("--", p)) {
                p += 2;
                // 某些方言可能把 --1 解析为连续两个减号。
                if (p < sql.length() && " \t\r\n".indexOf(sql.charAt(p)) < 0) return List.of();
                while (p < sql.length() && sql.charAt(p) != '\r' && sql.charAt(p) != '\n') p++;
            } else if (sql.startsWith("/*", p)) {
                // 拒绝可执行注释、提示和嵌套注释，避免不同驱动解析出不同占位符。
                if (sql.startsWith("/*!", p) || sql.startsWith("/*+", p)
                        || sql.regionMatches(true, p, "/*M!", 0, 4)) return List.of();
                int end = sql.indexOf("*/", p + 2);
                if (end < 0 || sql.indexOf("/*", p + 2, end + 1) >= 0) return List.of();
                p = end + 2;
            } else {
                if (!matcher.region(p, sql.length()).lookingAt()) return List.of();
                tokens.add(matcher.group());
                p = matcher.end();
            }
        }
        return tokens;
    }
}
