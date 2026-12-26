package io.github.niecrossroads.codesentinel.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 单个 Git 进程批量访问固定的对象 ID，先看大小再决定是否读取原文。 */
final class GitBlobs {
    static Map<String, FrozenFile> read(GitProcess git, Set<String> ids, FrozenFile.Budget budget) throws IOException {
        if (ids.isEmpty()) return Map.of();
        return git.execute((in, out) -> {
            var blobs = new HashMap<String, FrozenFile>();
            for (String id : ids) {
                if (!id.matches("[0-9a-f]+")) throw new IOException("索引中的对象标识无效");
                long size = query(in, out, "info", id);
                if (size < 0) {
                    blobs.put(id, FrozenFile.fail("无法读取 Git 对象"));
                    continue;
                }
                var failure = budget.reserve(size);
                if (failure != null) {
                    blobs.put(id, failure);
                    continue;
                }
                if (query(in, out, "contents", id) != size) throw new IOException("Git 对象长度异常");
                byte[] bytes = in.readNBytes((int) size);
                if (bytes.length != size || in.read() != '\n') throw new IOException("Git 对象不完整");
                blobs.put(id, FrozenFile.decode(bytes));
            }
            return blobs;
        }, "cat-file", "--batch-command");
    }

    private static long query(InputStream in, OutputStream out, String command, String id) throws IOException {
        out.write((command + " " + id + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        var header = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n';) {
            if (c < 0 || header.size() > 256) throw new IOException("Git 对象响应异常");
            header.write(c);
        }
        String[] fields = header.toString(StandardCharsets.US_ASCII).split(" ");
        if (!fields[0].equals(id)) throw new IOException("Git 对象与快照不符");
        if (fields.length != 3 || !fields[1].equals("blob")) return -1;
        return Long.parseLong(fields[2]);
    }
}
