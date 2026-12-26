package io.github.niecrossroads.codesentinel.git;

import io.github.niecrossroads.codesentinel.core.model.Checks;
import io.github.niecrossroads.codesentinel.core.model.ReviewRequest;
import io.github.niecrossroads.codesentinel.core.model.ReviewSnapshot;
import io.github.niecrossroads.codesentinel.core.port.SnapshotProvider;
import io.github.niecrossroads.codesentinel.core.review.FileSelector;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static io.github.niecrossroads.codesentinel.core.model.ReviewRequest.Scope.STAGED;
import static io.github.niecrossroads.codesentinel.core.model.ReviewRequest.Scope.WORKSPACE;

/** 两种模式共享基线与一致性检查。暂存模式从不枚举或打开工作区文件。 */
public final class GitSnapshotProvider implements SnapshotProvider {
    private static final int ATTEMPTS = 3;
    private final Path directory;
    private final Consumer<String> onRead;
    private final Runnable beforeCheck;

    public GitSnapshotProvider(Path directory) {
        this(directory, path -> {}, () -> {});
    }

    GitSnapshotProvider(Path directory, Consumer<String> onRead, Runnable beforeCheck) {
        this.directory = directory;
        this.onRead = onRead;
        this.beforeCheck = beforeCheck;
    }

    @Override
    public ReviewSnapshot capture(ReviewRequest request) throws IOException {
        if (request.scope() != STAGED && request.scope() != WORKSPACE) {
            throw new IllegalArgumentException("仅支持暂存区和工作区快照");
        }
        GitProcess git = GitProcess.open(directory);
        boolean workspace = request.scope() == WORKSPACE;
        try {
            for (int i = 0; i < ATTEMPTS; i++) {
                var inventory = GitInventory.scan(git, workspace);
                var base = inventory.baseline(git);
                var stamps = workspace ? WorkspaceFiles.inspect(git.root(), inventory)
                        : Map.<String, WorkspaceFiles.Stamp>of();
                var budget = new FrozenFile.Budget();
                var ids = new LinkedHashSet<String>();
                collect(base, ids);
                if (!workspace) collect(inventory.index(), ids);
                var blobs = GitBlobs.read(git, ids, budget);
                var oldFiles = objects(base, blobs);
                var newFiles = workspace ? workspace(git.root(), inventory, stamps, budget)
                        : objects(inventory.index(), blobs);
                beforeCheck.run();
                if (workspace && !stamps.equals(WorkspaceFiles.inspect(git.root(), inventory))) continue;
                if (!inventory.equals(GitInventory.scan(git, workspace))) continue;
                return SnapshotFileReader.freeze(inventory.head(), workspace, oldFiles, newFiles);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("快照包含无效路径或无法识别的 Git 元数据", e);
        }
        throw new IOException("采集期间 HEAD、索引或工作区持续变化，已尝试 " + ATTEMPTS + " 次，请稍后重试");
    }

    private void collect(Map<String, GitInventory.Entry> entries, Set<String> ids) {
        entries.forEach((path, entry) -> {
            Checks.path(path);
            if (!entry.intentToAdd() && entry.regular() && FileSelector.exclusion(path) == null
                    && ids.add(entry.oid())) onRead.accept(path);
        });
    }

    private static Map<String, FrozenFile> objects(Map<String, GitInventory.Entry> entries,
                                                    Map<String, FrozenFile> blobs) {
        var result = new TreeMap<String, FrozenFile>();
        entries.forEach((path, entry) -> {
            if (entry.intentToAdd()) return;
            String reason = entry.regular() ? FileSelector.exclusion(path) : "符号链接或子模块";
            var file = reason == null ? blobs.get(entry.oid()) : FrozenFile.skip(entry.oid(), reason);
            // 失败时仍保留对象身份，未变化的超限上下文不能变成暂存目标。
            result.put(path, file.withGitIdentity(entry.mode(), entry.oid()));
        });
        return result;
    }

    private Map<String, FrozenFile> workspace(Path root, GitInventory inventory,
                                               Map<String, WorkspaceFiles.Stamp> stamps, FrozenFile.Budget budget) {
        var files = new TreeMap<String, FrozenFile>();
        stamps.forEach((path, stamp) -> {
            var entry = inventory.index().get(path);
            String reason = FileSelector.exclusion(path);
            if (stamp.type() == WorkspaceFiles.Type.LINK || stamp.type() == WorkspaceFiles.Type.SPECIAL
                    || entry != null && !entry.regular()) {
                reason = "符号链接、子模块或特殊文件";
            }
            if (reason != null) {
                // 排除项只能通过索引缓存的统计信息判断是否可能变化，不能为确认变更读取其正文。
                boolean same = entry != null && (entry.regular() ? entry.matchesStat(stamp)
                        : stamp.type() != WorkspaceFiles.Type.REGULAR);
                String version = same ? entry.mode() + ":" + entry.oid() : "disk:" + stamp.modified() + ":" + stamp.size();
                files.put(path, FrozenFile.skip(version, reason));
            } else if (stamp.type() == WorkspaceFiles.Type.UNREADABLE) {
                files.put(path, FrozenFile.fail("无法读取文件属性"));
            } else {
                var failure = budget.reserve(stamp.size());
                if (failure != null) {
                    files.put(path, entry != null && entry.matchesStat(stamp)
                            ? failure.withGitIdentity(entry.mode(), entry.oid()) : failure);
                    return;
                }
                try {
                    onRead.accept(path);
                    files.put(path, FrozenFile.decode(WorkspaceFiles.read(root, path, stamp)).withMode(stamp.mode()));
                } catch (IOException | SecurityException e) {
                    files.put(path, FrozenFile.fail("工作区文件读取失败"));
                }
            }
        });
        inventory.index().forEach((path, entry) -> {
            if (entry.skipWorktree()) {
                files.put(path, FrozenFile.skip(entry.mode() + ":" + entry.oid(), "稀疏检出范围外"));
            }
        });
        return files;
    }
}
