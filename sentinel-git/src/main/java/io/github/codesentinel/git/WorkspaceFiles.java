package io.github.codesentinel.git;

import io.github.codesentinel.core.model.Checks;
import io.github.codesentinel.core.review.FileSelector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class WorkspaceFiles {
    enum Type { REGULAR, LINK, SPECIAL, UNREADABLE }
    record Stamp(Type type, long size, Instant modified, Object key, String mode) {
        static Stamp unavailable(Type type) {
            return new Stamp(type, 0, null, null, "");
        }
    }

    static boolean javaSource(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".java");
    }

    static Map<String, Stamp> inspect(Path root, GitInventory inventory, boolean full, boolean includeMapperXml) {
        var paths = new TreeSet<>(inventory.index().keySet());
        paths.addAll(inventory.untracked());
        var files = new TreeMap<String, Stamp>();
        for (String path : paths) {
            if (full && !javaSource(path) && !path.equals("codesentinel.yml")
                    && !(includeMapperXml && FileSelector.mapperXml(path))) continue;
            Checks.path(path);
            var entry = inventory.index().get(path);
            if (entry != null && entry.skipWorktree()) continue;
            try {
                files.put(path, inspectFile(root, path, entry));
            } catch (NoSuchFileException e) {
                // 已删除文件不出现在新侧。
            } catch (IOException | SecurityException e) {
                files.put(path, Stamp.unavailable(Type.UNREADABLE));
            }
        }
        return files;
    }

    private static Stamp inspectFile(Path root, String path, GitInventory.Entry entry) throws IOException {
        Path current = root;
        for (String part : path.split("/")) {
            current = current.resolve(part);
            var stat = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (stat.isSymbolicLink() || stat.isOther()) return Stamp.unavailable(Type.LINK);
        }
        var stat = Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!stat.isRegularFile()) return Stamp.unavailable(Type.SPECIAL);
        String mode = entry == null ? "100644" : entry.mode();
        if (java.io.File.separatorChar == '/' && FileSelector.exclusion(path) == null) {
            mode = Files.isExecutable(current) ? "100755" : "100644";
        }
        return new Stamp(Type.REGULAR, stat.size(), stat.lastModifiedTime().toInstant(), stat.fileKey(), mode);
    }

    static byte[] read(Path root, String path, Stamp expected) throws IOException {
        // 再检查父目录，不跟随最后一级符号链接。外层还会复核整份清单。
        Path file = root.resolve(path);
        if (!file.getParent().toRealPath().equals(file.getParent())) throw new IOException("路径经过链接");
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes((int) expected.size() + 1);
            if (bytes.length != expected.size()) throw new IOException("文件长度发生变化");
            return bytes;
        }
    }
}
