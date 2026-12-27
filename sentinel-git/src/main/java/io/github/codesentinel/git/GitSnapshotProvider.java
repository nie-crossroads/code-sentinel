package io.github.codesentinel.git;

import io.github.codesentinel.core.model.Checks;
import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.core.model.ReviewSnapshot;
import io.github.codesentinel.core.port.SnapshotProvider;
import io.github.codesentinel.core.review.FileSelector;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static io.github.codesentinel.core.model.ReviewRequest.Scope.FULL;
import static io.github.codesentinel.core.model.ReviewRequest.Scope.STAGED;
import static io.github.codesentinel.core.model.ReviewRequest.Scope.WORKSPACE;

/** 本地模式共享一致性检查。暂存模式从不枚举或打开工作区文件。 */
public final class GitSnapshotProvider implements SnapshotProvider {
    private static final int ATTEMPTS = 3;
    private final Path directory;
    private final Consumer<String> onRead;
    private final Runnable beforeCheck;
    private final boolean includeMapperXml;

    public GitSnapshotProvider(Path directory) {
        this(directory, false);
    }

    public GitSnapshotProvider(Path directory, boolean includeMapperXml) {
        this(directory, path -> {}, () -> {}, includeMapperXml);
    }

    GitSnapshotProvider(Path directory, Consumer<String> onRead, Runnable beforeCheck) {
        this(directory, onRead, beforeCheck, false);
    }

    GitSnapshotProvider(Path directory, Consumer<String> onRead, Runnable beforeCheck, boolean includeMapperXml) {
        this.directory = directory;
        this.onRead = onRead;
        this.beforeCheck = beforeCheck;
        this.includeMapperXml = includeMapperXml;
    }

    @Override
    public ReviewSnapshot capture(ReviewRequest request) throws IOException {
        return captureLocal(request, false).snapshot();
    }

    public record Local(Path root, String branch, ReviewSnapshot snapshot, String settings) {}

    public static Path repositoryRoot(Path directory) throws IOException {
        return GitProcess.open(directory).root();
    }

    public Local captureLocal(ReviewRequest request, boolean readSettings) throws IOException {
        boolean full = request.scope() == FULL;
        if (includeMapperXml && !full) throw new IllegalArgumentException("只有全量工作区审查支持 Mapper XML");
        if (request.scope() != STAGED && request.scope() != WORKSPACE && !full) {
            throw new IllegalArgumentException("仅支持暂存区、工作区变更和全量工作区快照");
        }
        GitProcess git = GitProcess.open(directory);
        boolean workspace = request.scope() != STAGED;
        try {
            for (int i = 0; i < ATTEMPTS; i++) {
                var inventory = GitInventory.scan(git, workspace);
                // 全量只使用磁盘最终版本，避免读取旧侧或让历史正文占用快照预算。
                var base = full ? Map.<String, GitInventory.Entry>of() : inventory.baseline(git);
                var stamps = workspace ? WorkspaceFiles.inspect(git.root(), inventory, full, includeMapperXml)
                        : Map.<String, WorkspaceFiles.Stamp>of();
                var budget = new FrozenFile.Budget();
                var ids = new LinkedHashSet<String>();
                collect(base, ids);
                if (!workspace) collect(inventory.index(), ids);
                var blobs = GitBlobs.read(git, ids, budget);
                var oldFiles = objects(base, blobs);
                var newFiles = workspace ? workspace(git.root(), inventory, stamps, budget)
                        : objects(inventory.index(), blobs);
                if (full) newFiles.keySet().removeIf(path -> !WorkspaceFiles.javaSource(path));
                var xml = includeMapperXml ? mapperFiles(git.root(), inventory, stamps, budget) : null;
                String config = readSettings ? settings(git, inventory, workspace, stamps) : null;
                beforeCheck.run();
                if (workspace && !stamps.equals(WorkspaceFiles.inspect(git.root(), inventory, full, includeMapperXml))) continue;
                if (!inventory.equals(GitInventory.scan(git, workspace))) continue;
                return new Local(git.root(), inventory.branch(),
                        SnapshotFileReader.freeze(full ? GitInventory.EMPTY : inventory.head(), workspace, oldFiles, newFiles, xml), config);
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("快照包含无效路径或无法识别的 Git 元数据", e);
        }
        throw new IOException("采集期间 HEAD、索引或工作区持续变化，已尝试 " + ATTEMPTS + " 次，请稍后重试");
    }

    // Java 优先。不能以不完整的 XML 集合作唯一映射判断，超限或读取失败时明确拒绝本次选项。
    private Map<String, FrozenFile> mapperFiles(Path root, GitInventory inventory,
            Map<String, WorkspaceFiles.Stamp> stamps, FrozenFile.Budget budget) throws IOException {
        var files = new TreeMap<String, FrozenFile>();
        for (var item : stamps.entrySet()) {
            var path = item.getKey();
            var stamp = item.getValue();
            if (!FileSelector.mapperXml(path)) continue;
            var entry = inventory.index().get(path);
            if (entry != null && !entry.regular() || stamp.type() == WorkspaceFiles.Type.LINK
                    || stamp.type() == WorkspaceFiles.Type.SPECIAL) continue;
            if (stamp.type() != WorkspaceFiles.Type.REGULAR || budget.reserve(stamp.size()) != null) {
                throw new IOException("Mapper XML 无法读取或超过快照大小限制");
            }
            onRead.accept(path);
            var file = FrozenFile.decode(WorkspaceFiles.read(root, path, stamp));
            if (file.text() == null) throw new IOException("Mapper XML 需要 UTF-8 文本");
            files.put(path, file);
        }
        return files;
    }

    // 共享偏好与目标在同一轮冻结，配置正文不进入源文件读取器和模型工具。
    private String settings(GitProcess git, GitInventory inventory, boolean workspace,
                            Map<String, WorkspaceFiles.Stamp> stamps) throws IOException {
        String path = "codesentinel.yml";
        var entry = inventory.index().get(path);
        FrozenFile file;
        if (workspace) {
            var stamp = stamps.get(path);
            if (stamp == null) return null;
            if (stamp.type() != WorkspaceFiles.Type.REGULAR || stamp.size() > 65536) {
                throw new IOException("codesentinel.yml 需要不超过 64 KiB 的普通文件");
            }
            file = FrozenFile.decode(WorkspaceFiles.read(git.root(), path, stamp));
        } else {
            if (entry == null || entry.intentToAdd()) return null;
            if (!entry.regular()) throw new IOException("codesentinel.yml 不能是符号链接或子模块");
            file = GitBlobs.read(git, Set.of(entry.oid()), new FrozenFile.Budget(65536)).get(entry.oid());
        }
        if (file.text() == null) throw new IOException("codesentinel.yml 需要不超过 64 KiB 的 UTF-8 文本");
        return file.text();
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
