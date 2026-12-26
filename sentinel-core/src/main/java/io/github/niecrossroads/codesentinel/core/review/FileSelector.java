package io.github.niecrossroads.codesentinel.core.review;

import java.util.Locale;
import java.util.Set;

/** 路径规则必须先于源文件读取执行，目标与上下文使用相同边界。 */
public final class FileSelector {
    private static final Set<String> OUTPUT = Set.of("target", "build", "out", "dist", "generated",
            "generated-sources", "generated-test-sources", "node_modules", ".gradle", ".codesentinel");
    private static final Set<String> PRIVATE = Set.of(".git", ".ssh", ".aws", ".gnupg", "secrets", "secret",
            "credentials", "keys", "private-keys", "id_rsa", "id_ed25519", "codesentinel.local.yml");
    private static final Set<String> KEY_TYPES = Set.of("pem", "key", "p12", "pfx", "jks", "keystore", "crt");
    private static final Set<String> BINARY = Set.of("bin", "dat", "class", "jar", "war", "zip", "gz", "exe",
            "dll", "so", "png", "jpg", "jpeg", "pdf", "gif", "ico", "webp", "woff", "woff2");

    private FileSelector() {}

    /** 返回内置排除原因。通过路径筛选后仍须校验文件类型、大小和内容编码。 */
    public static String exclusion(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        for (String part : lower.split("/", -1)) {
            if (PRIVATE.contains(part) || part.equals(".env") || part.startsWith(".env.")
                    || part.startsWith("credentials.") || part.startsWith("secrets.")
                    || part.startsWith("application-local.") || KEY_TYPES.contains(extension(part))) {
                return "敏感路径";
            }
            if (OUTPUT.contains(part)) return "生成物或工具输出目录";
        }
        if (BINARY.contains(extension(lower))) return "二进制文件";
        if (!lower.endsWith(".java")) return "非 Java 源文件";
        return null;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }
}
