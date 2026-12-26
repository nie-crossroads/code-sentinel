package io.github.niecrossroads.codesentinel.core.model;

public final class Checks {
    private Checks() {}

    static void text(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }

    // 快照统一使用仓库相对路径。实际文件边界和符号链接由快照适配器检查。
    public static void path(String path) {
        text(path, "文件路径");
        if (path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0 || path.indexOf(':') >= 0) {
            throw new IllegalArgumentException("需要仓库相对路径");
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("文件路径包含无效分段");
            }
        }
    }
}
