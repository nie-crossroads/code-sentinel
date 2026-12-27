package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.port.ReviewCheckpoint;
import io.github.codesentinel.report.ReportDocument;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 每个工作区一个进度槽。位于用户私有目录，不接受被审项目提供的路径、历史报告或模型会话。 */
final class CheckpointStore implements ReviewCheckpoint, AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final int LIMIT = 32 * 1024 * 1024;
    private final FileChannel lock;
    private final Path file;
    private final String identity;
    private final boolean resume;

    record Document(String identity, State state) {}

    static String identity(ReviewPlan plan, ReportDocument.Metadata info, String endpoint, String settings, boolean mapper) {
        var budget = plan.request().budget();
        // 总预算允许显式调高，计费仍从旧值开始。格式、密钥和报告时间不影响审查决策。
        return digest(List.of("full-02", plan.snapshot().id(), info.branch(), info.example(), endpoint, info.model(),
                info.promptVersion(), info.rulesVersion(), info.parserVersion(), new TreeSet<>(plan.request().rules()),
                Objects.toString(settings, ""), mapper, budget.maxRounds(), budget.timeoutPerGroup().toSeconds(), budget.concurrency()));
    }

    private static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    CheckpointStore(Path home, Path root, String identity, boolean resume) throws IOException {
        this.identity = identity;
        this.resume = resume;
        var dir = home.toRealPath().resolve(".codesentinel").resolve("checkpoints");
        if (dir.startsWith(root.toRealPath())) throw new IOException("断点目录不能位于被审仓库内");
        for (var part : List.of(dir.getParent(), dir)) {
            if (Files.notExists(part, NOFOLLOW_LINKS)) {
                var attrs = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                        ? new java.nio.file.attribute.FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------"))} : new java.nio.file.attribute.FileAttribute<?>[0];
                try { Files.createDirectory(part, attrs); } catch (FileAlreadyExistsException raced) { /* 下方复查 */ }
            }
            if (!Files.isDirectory(part, NOFOLLOW_LINKS) || !part.toRealPath().equals(part)) throw new IOException("断点目录无效");
        }
        String slot = digest(root.toRealPath().toString());
        file = dir.resolve(slot + ".json");
        lock = FileChannel.open(dir.resolve(slot + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
        try {
            if (lock.tryLock() == null) throw new IOException("另一个进程正在审查同一工作区");
        } catch (IOException | OverlappingFileLockException e) {
            lock.close();
            throw new IOException("请等待同一工作区正在进行的审查结束");
        }
    }

    @Override public State restore() {
        if (!resume) return null;
        if (Files.notExists(file, NOFOLLOW_LINKS)) throw new IllegalArgumentException("没有可恢复的全量断点，请去掉 --resume 重新审查");
        Document doc;
        try (var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new IOException();
            doc = JSON.readValue(bytes, Document.class);
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("无法读取断点，请检查文件或去掉 --resume 重新审查");
        }
        if (doc == null || doc.state() == null || !identity.equals(doc.identity())) {
            throw new IllegalArgumentException("断点与当前快照、模型或配置不匹配，请去掉 --resume 重新审查");
        }
        return doc.state();
    }

    @Override public void save(State state) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(new Document(identity, state));
            if (bytes.length > LIMIT) throw new IOException("断点超过大小限制");
            var temp = Files.createTempFile(file.getParent(), "progress-", ".tmp");
            try {
                Files.write(temp, bytes, StandardOpenOption.WRITE, StandardOpenOption.SYNC, NOFOLLOW_LINKS);
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void clear() throws IOException { Files.deleteIfExists(file); }
    @Override public void close() throws IOException { lock.close(); }
}
