package io.github.codesentinel.git;

import io.github.codesentinel.core.model.ReviewSnapshot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static io.github.codesentinel.core.model.ReviewSnapshot.Selection.INCLUDED;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side;

/** 交给工具的对象只持有内存中的文本，没有回读 Git 或磁盘的途径。 */
final class SnapshotFileReader implements ReviewSnapshot.Reader {
    private final Map<String, String> oldFiles;
    private final Map<String, String> newFiles;
    private final Map<String, String> mapperXml;

    private SnapshotFileReader(Map<String, String> oldFiles, Map<String, String> newFiles, Map<String, String> mapperXml) {
        this.oldFiles = Map.copyOf(oldFiles);
        this.newFiles = Map.copyOf(newFiles);
        this.mapperXml = Map.copyOf(mapperXml);
    }

    static ReviewSnapshot freeze(String head, boolean workspace, Map<String, FrozenFile> before,
                                 Map<String, FrozenFile> after, Map<String, FrozenFile> mapperXml) {
        String target = workspace ? "workspace" : "index";
        MessageDigest digest = FrozenFile.digest();
        update(digest, head, target);
        var oldText = freezeSide(digest, "old", before);
        var newText = freezeSide(digest, "new", after);
        var xml = mapperXml == null ? Map.<String, String>of() : freezeSide(digest, "mapper-xml", mapperXml);
        List<ReviewSnapshot.Change> changes = DiffParser.compare(before, after, workspace);
        for (var change : changes) {
            if (change.selection() != INCLUDED) {
                if (change.oldPath() != null) oldText.remove(change.oldPath());
                if (change.newPath() != null) newText.remove(change.newPath());
            }
        }
        return new ReviewSnapshot(HexFormat.of().formatHex(digest.digest()), head, target, changes,
                new SnapshotFileReader(oldText, newText, xml));
    }

    private static Map<String, String> freezeSide(MessageDigest digest, String side, Map<String, FrozenFile> files) {
        var texts = new TreeMap<String, String>();
        update(digest, side);
        files.forEach((path, file) -> {
            update(digest, path, file.version(), file.selection().name(), file.reason() == null ? "" : file.reason());
            if (file.selection() == INCLUDED) texts.put(path, file.text());
        });
        return texts;
    }

    private static void update(MessageDigest digest, String... fields) {
        for (String field : fields) {
            digest.update(field.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
    }

    @Override
    public Map<String, String> mapperXml() {
        return mapperXml;
    }

    @Override
    public Set<String> paths(Side side) {
        return (side == Side.OLD ? oldFiles : newFiles).keySet();
    }

    @Override
    public Optional<String> readFile(String path, Side side) {
        return Optional.ofNullable(switch (side) {
            case OLD -> oldFiles.get(path);
            case NEW -> newFiles.get(path);
        });
    }
}
