package io.github.niecrossroads.codesentinel.core.model;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 读取器在捕获时绑定版本，只能返回该快照内获准读取的内容。 */
public record ReviewSnapshot(String id, String base, String target, List<Change> changes, Reader reader) {
    public enum Side { OLD, NEW }

    public record Change(String oldPath, String newPath) {
        public Change {
            if (oldPath == null && newPath == null) {
                throw new IllegalArgumentException("变更至少需要一侧路径");
            }
            if (oldPath != null) Checks.path(oldPath);
            if (newPath != null) Checks.path(newPath);
        }
    }

    @FunctionalInterface
    public interface Reader {
        Optional<String> readFile(String path, Side side);
    }

    public ReviewSnapshot {
        Checks.text(id, "快照标识");
        Checks.text(base, "基准版本");
        Checks.text(target, "目标版本");
        changes = List.copyOf(changes);
        Objects.requireNonNull(reader);
    }

    public Reader readerFor(ReviewGroup group) {
        return (path, side) -> {
            Checks.path(path);
            if (!group.targets().contains(path) && !group.context().contains(path)) {
                throw new IllegalArgumentException("文件不属于当前审查组");
            }
            return reader.readFile(path, Objects.requireNonNull(side));
        };
    }
}
