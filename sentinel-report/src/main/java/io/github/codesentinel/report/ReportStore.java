package io.github.codesentinel.report;

import io.github.codesentinel.core.model.ReviewReport.Risks;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

import static io.github.codesentinel.report.JsonWriter.MAPPER;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** 每次运行占有独立目录。latest.run 是最近一次完成交付的唯一依据，不能按扩展名分别回退。 */
public final class ReportStore {
    private static final String DATE = "[0-9]{4}-[0-9]{2}-[0-9]{2}";
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final int MAX_BYTES = 128 * 1024 * 1024;
    private final Path root;

    public record Entry(String schemaVersion, String runId, String createdAt, String scope, String status,
                        String recommendation, Risks risks, boolean html, boolean json) {}

    public ReportStore(Path repository) throws IOException {
        root = repository.toRealPath().resolve(".codesentinel").resolve("reports");
    }

    public Path save(ReportDocument document, Set<Format> formats) throws IOException {
        boolean html = formats.contains(Format.HTML), data = formats.contains(Format.JSON);
        if (!html && !data) throw new IllegalArgumentException("缺少报告文件格式");
        String id = document.runId();
        if (!id.matches(ID)) throw new IOException("运行标识无效");
        String day = Instant.parse(document.createdAt()).atZone(ZoneId.systemDefault()).toLocalDate().toString();
        if (ensure(root.getParent(), true)) {
            Files.writeString(root.getParent().resolve(".gitignore"), "*\n", StandardOpenOption.CREATE_NEW);
        }
        ensure(root, true);
        Path date = root.resolve(day);
        ensure(date, true);
        Path dir = Files.createDirectory(date.resolve(id));
        ensure(dir, false);
        var entry = new Entry(document.schemaVersion(), id, document.createdAt(), document.scope(),
                document.status(), document.recommendation(), document.risks(), html, data);
        String json = new JsonWriter().render(document);
        if (data) write(dir.resolve("report.json"), json);
        if (html) write(dir.resolve("report.html"), new HtmlWriter().render(json));
        publish(dir, entry, day + "/" + id);
        return dir;
    }

    // 同一 JVM 的重叠锁会抛出异常，进程间再由文件锁串行发布。准备失败不破坏历史。
    private static synchronized void publish(Path dir, Entry entry, String key) throws IOException {
        Path root = dir.getParent().getParent();
        ensure(root, false);
        Path lock = root.resolve(".publish.lock");
        checkRegularIfPresent(lock);
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
             var ignored = channel.lock()) {
            var pending = new LinkedHashMap<Path,Path>();
            var backups = new LinkedHashMap<Path,Path>();
            try {
                for (String ext : List.of("json", "html")) {
                    Path latest = root.resolve("latest." + ext);
                    checkRegularIfPresent(latest);
                    Path report = dir.resolve("report." + ext);
                    boolean requested = ext.equals("json") ? entry.json() : entry.html();
                    pending.put(latest, requested ? copy(report) : null);
                }
                Path pointer = root.resolve("latest.run");
                checkRegularIfPresent(pointer);
                write(dir.resolve("run.json"), MAPPER.writeValueAsString(entry));
                for (var item : pending.entrySet()) {
                    Path dest = item.getKey();
                    if (Files.exists(dest, NOFOLLOW_LINKS)) backups.put(dest, copy(dest));
                    else backups.put(dest, null);
                    if (item.getValue() == null) Files.deleteIfExists(dest);
                    else move(item.getValue(), dest);
                }
                write(pointer, key);
            } catch (IOException failure) {
                Files.deleteIfExists(dir.resolve("run.json"));
                for (var item : backups.entrySet()) {
                    if (item.getValue() == null) Files.deleteIfExists(item.getKey());
                    else move(item.getValue(), item.getKey());
                }
                throw failure;
            } finally {
                for (Path path : pending.values()) if (path != null) Files.deleteIfExists(path);
                for (Path path : backups.values()) if (path != null) Files.deleteIfExists(path);
            }
        }
    }

    public List<Entry> list() throws IOException {
        if (!available()) return List.of();
        var entries = new ArrayList<Entry>();
        try (var days = Files.newDirectoryStream(root)) {
            for (Path day : days) {
                if (!day.getFileName().toString().matches(DATE)) continue;
                ensure(day, false);
                try (var runs = Files.newDirectoryStream(day)) {
                    for (Path dir : runs) {
                        if (!dir.getFileName().toString().matches(ID)) continue;
                        ensure(dir, false);
                        if (Files.exists(dir.resolve("run.json"), NOFOLLOW_LINKS)) entries.add(entry(dir));
                    }
                }
            }
        }
        entries.sort(Comparator.comparing((Entry e) -> Instant.parse(e.createdAt())).reversed()
                .thenComparing(Entry::runId));
        return List.copyOf(entries);
    }

    public Path latestHtml() throws IOException {
        if (!available() || Files.notExists(root.resolve("latest.run"), NOFOLLOW_LINKS)) {
            throw new IOException("尚无已保存的报告");
        }
        String key = read(root.resolve("latest.run"), 128);
        if (!key.matches(DATE + "/" + ID)) throw new IOException("最近报告索引无效");
        Path dir = root.resolve(key);
        ensure(dir.getParent(), false);
        ensure(dir, false);
        return html(dir);
    }

    public Path html(Path directory) throws IOException {
        if (!directory.normalize().startsWith(root) || !directory.equals(directory.normalize())
                || !root.relativize(directory).toString().replace('\\', '/').matches(DATE + "/" + ID)) {
            throw new IOException("报告目录无效");
        }
        ensure(root.getParent(), false);
        ensure(root, false);
        ensure(directory.getParent(), false);
        ensure(directory, false);
        var entry = entry(directory);
        if (!entry.html()) throw new IOException("本次仅生成 JSON，HTML 不存在。运行 " + entry.runId());
        var path = directory.resolve("report.html");
        String data = new HtmlWriter().extract(read(path, MAX_BYTES));
        try {
            var report = MAPPER.readTree(data);
            if (!entry.runId().equals(report.path("runId").asString(""))
                    || !entry.schemaVersion().equals(report.path("schemaVersion").asString(""))) {
                throw new IOException("HTML 与运行标识或协议不匹配");
            }
        } catch (JacksonException invalid) {
            throw new IOException("HTML 中的报告数据无效");
        }
        return path;
    }

    private static Entry entry(Path dir) throws IOException {
        try {
            var entry = MAPPER.readValue(read(dir.resolve("run.json"), 8192), Entry.class);
            if (entry == null || !"1.0".equals(entry.schemaVersion())) throw new IOException("报告协议不兼容");
            if (!dir.getFileName().toString().equals(entry.runId()) || entry.risks() == null
                    || entry.scope() == null || entry.status() == null || entry.recommendation() == null
                    || entry.createdAt() == null || !entry.html() && !entry.json()) throw new IOException("运行记录无效");
            Instant.parse(entry.createdAt());
            return entry;
        } catch (JacksonException | java.time.DateTimeException invalid) {
            throw new IOException("运行记录无法解析");
        }
    }

    private boolean available() throws IOException {
        if (Files.notExists(root.getParent(), NOFOLLOW_LINKS)) return false;
        ensure(root.getParent(), false);
        if (Files.notExists(root, NOFOLLOW_LINKS)) return false;
        ensure(root, false);
        return true;
    }

    private static boolean ensure(Path path, boolean create) throws IOException {
        boolean created = false;
        if (create) {
            try {
                Files.createDirectory(path);
                created = true;
            } catch (FileAlreadyExistsException ignored) { /* 校验已有目录 */ }
        }
        var stat = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!stat.isDirectory() || stat.isOther() || stat.isSymbolicLink() || !path.equals(path.toRealPath())) {
            throw new IOException("报告路径不能经过链接或非目录");
        }
        return created;
    }

    private static void checkRegularIfPresent(Path path) throws IOException {
        if (!Files.notExists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw new IOException("需要普通报告文件，拒绝链接或目录");
        }
    }

    private static String read(Path path, int limit) throws IOException {
        checkRegularIfPresent(path);
        try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("报告超过读取上限");
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static Path copy(Path source) throws IOException {
        checkRegularIfPresent(source);
        Path tmp = Files.createTempFile(source.getParent(), ".copy-", ".tmp");
        try (var in = Files.newInputStream(source, NOFOLLOW_LINKS);
             var out = Files.newOutputStream(tmp, NOFOLLOW_LINKS)) {
            in.transferTo(out);
            return tmp;
        } catch (IOException failure) {
            Files.deleteIfExists(tmp);
            throw failure;
        }
    }

    private static void write(Path path, String value) throws IOException {
        var temp = Files.createTempFile(path.getParent(), ".save-", ".tmp");
        try {
            Files.writeString(temp, value, NOFOLLOW_LINKS);
            if (Files.size(temp) > MAX_BYTES) throw new IOException("报告超过 128 MiB");
            if (!value.equals(read(temp, MAX_BYTES))) throw new IOException("报告写入校验失败");
            move(temp, path);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void move(Path temp, Path target) throws IOException {
        Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING);
    }
}
