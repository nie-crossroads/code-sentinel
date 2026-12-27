package io.github.codesentinel.core.model;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 读取器在捕获时绑定版本，只能返回该快照内获准读取的内容。 */
public record ReviewSnapshot(String id, String base, String target, List<Change> changes, Reader reader) {
    public enum Side { OLD, NEW }

    public enum Kind { ADDED, MODIFIED, DELETED, RENAMED }
    public enum Selection { INCLUDED, SKIPPED, FAILED }

    /** 非空区间从 1 计数，空区间的起点表示前一行（文件开头为 0）。 */
    public record Hunk(int oldStart, int oldCount, int newStart, int newCount) {
        public Hunk {
            if (oldCount < 0 || newCount < 0 || oldStart < (oldCount == 0 ? 0 : 1)
                    || newStart < (newCount == 0 ? 0 : 1) || (oldCount == 0 && newCount == 0)) {
                throw new IllegalArgumentException("变更行范围无效");
            }
        }
    }

    public record Change(String oldPath, String newPath, Selection selection, String reason, List<Hunk> hunks) {
        public Change(String oldPath, String newPath) {
            this(oldPath, newPath, Selection.INCLUDED, null, List.of());
        }

        public Change {
            if (oldPath == null && newPath == null) {
                throw new IllegalArgumentException("变更至少需要一侧路径");
            }
            if (oldPath != null) Checks.path(oldPath);
            if (newPath != null) Checks.path(newPath);
            hunks = List.copyOf(hunks);
            if (Objects.requireNonNull(selection) != Selection.INCLUDED) {
                Checks.text(reason, "排除或失败原因");
                if (!hunks.isEmpty()) throw new IllegalArgumentException("未纳入文件不能提供变更片段");
            }
        }

        public Kind kind() {
            if (oldPath == null) return Kind.ADDED;
            if (newPath == null) return Kind.DELETED;
            return oldPath.equals(newPath) ? Kind.MODIFIED : Kind.RENAMED;
        }

        public String path() {
            return newPath == null ? oldPath : newPath;
        }

        public Side side() {
            return newPath == null ? Side.OLD : Side.NEW;
        }
    }

    @FunctionalInterface
    public interface Reader {
        Optional<String> readFile(String path, Side side);

        /** 仅列出本侧已冻结、通过筛选的源文件。组内受限读取器默认不可枚举。 */
        default Set<String> paths(Side side) { return Set.of(); }

        /** 显式启用的全量快照才提供。仅用于本地语法分析，不属于工具可读的 Java 文件。 */
        default Map<String, String> mapperXml() { return Map.of(); }
    }

    public ReviewSnapshot {
        Checks.text(id, "快照标识");
        Checks.text(base, "基准版本");
        Checks.text(target, "目标版本");
        changes = List.copyOf(changes);
        Objects.requireNonNull(reader);
    }

    public Reader readerFor(ReviewGroup group) {
        // 重命名按新路径分组，只在旧侧授予原路径的访问权。
        var originalPaths = new HashSet<String>();
        for (var change : changes) {
            if (change.kind() == Kind.RENAMED && change.selection() == Selection.INCLUDED
                    && (group.targets().contains(change.newPath()) || group.context().contains(change.newPath()))) {
                originalPaths.add(change.oldPath());
            }
        }
        return (path, side) -> {
            Checks.path(path);
            if (!group.targets().contains(path) && !group.context().contains(path)
                    && !(side == Side.OLD && originalPaths.contains(path))) {
                throw new IllegalArgumentException("文件不属于当前审查组");
            }
            return reader.readFile(path, Objects.requireNonNull(side));
        };
    }
}
