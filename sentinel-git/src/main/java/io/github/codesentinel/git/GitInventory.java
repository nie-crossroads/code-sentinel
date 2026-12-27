package io.github.codesentinel.git;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 路径以 NUL 分隔，空格、制表符和换行都属于路径本身。 */
record GitInventory(String head, String branch, Map<String, Entry> index, Set<String> untracked) {
    static final String EMPTY = "EMPTY_TREE";
    // --debug 仅用于索引的 stat 和扩展标志。格式未知时拒绝猜测，绝不退回 git status 或执行 clean 过滤器。
    private static final Pattern STAT = Pattern.compile(
            "  ctime: \\d+:\\d+\\n  mtime: (\\d+):(\\d+)\\n  dev: [^\\n]*\\n  uid: [^\\n]*\\n  size: (\\d+)\\s+flags: ([0-9a-fA-F]+)\\n");

    record Entry(String mode, String oid, Instant modified, long size, int flags) {
        boolean regular() { return mode.equals("100644") || mode.equals("100755"); }
        boolean skipWorktree() { return (flags & 0x40000000) != 0; }
        boolean intentToAdd() { return (flags & 0x20000000) != 0; }
        boolean matchesStat(WorkspaceFiles.Stamp stamp) {
            return regular() && stamp.type() == WorkspaceFiles.Type.REGULAR && stamp.size() == size
                    && stamp.mode().equals(mode) && stamp.modified().equals(modified);
        }
    }

    static GitInventory scan(GitProcess git, boolean workspace) throws IOException {
        String head = head(git);
        var entries = new TreeMap<String, Entry>();
        String listing = git.text("ls-files", "--stage", "--debug", "-z", "--full-name");
        var stat = STAT.matcher(listing);
        for (int start = 0; start < listing.length();) {
            int end = listing.indexOf('\0', start);
            int tab = listing.indexOf('\t', start);
            if (tab < start || end <= tab) throw new IOException("Git 索引记录损坏");
            String[] header = listing.substring(start, tab).split(" ");
            if (header.length != 3) throw new IOException("Git 索引格式无效");
            if (!header[2].equals("0")) throw new IOException("Git 索引存在未解决的合并冲突，请先解决冲突");
            String path = listing.substring(tab + 1, end);
            if (!stat.region(end + 1, listing.length()).lookingAt()) throw new IOException("无法解析 Git 索引元数据");
            var modified = Instant.ofEpochSecond(Long.parseLong(stat.group(1)), Long.parseLong(stat.group(2)));
            entries.put(path, new Entry(header[0], header[1], modified,
                    Long.parseLong(stat.group(3)), Integer.parseUnsignedInt(stat.group(4), 16)));
            start = stat.end();
        }
        Set<String> others = Set.of();
        if (workspace) {
            String names = git.text("ls-files", "--others", "--exclude-standard", "--exclude=/.codesentinel/",
                    "-z", "--full-name");
            if (!names.isEmpty()) {
                // 未跟踪的嵌套仓库以目录形式列出，不进入其中。
                others = Set.copyOf(Arrays.stream(names.split("\0"))
                        .map(path -> path.endsWith("/") ? path.substring(0, path.length() - 1) : path).toList());
            }
        }
        String branch;
        try {
            branch = git.text("symbolic-ref", "--quiet", "--short", "HEAD").strip();
        } catch (GitProcess.Failure failure) {
            if (failure.code != 1) throw failure;
            branch = "HEAD";
        }
        return new GitInventory(head, branch, entries, others);
    }

    Map<String, Entry> baseline(GitProcess git) throws IOException {
        var entries = new TreeMap<String, Entry>();
        if (head.equals(EMPTY)) return entries;
        String raw = git.text("ls-tree", "-rz", "--full-tree", head);
        for (String line : raw.split("\0")) {
            if (line.isEmpty()) continue;
            int tab = line.indexOf('\t');
            if (tab < 0) throw new IOException("Git 基准树记录无效");
            String[] header = line.substring(0, tab).split(" ");
            entries.put(line.substring(tab + 1), new Entry(header[0], header[2], null, -1, 0));
        }
        return entries;
    }

    private static String head(GitProcess git) throws IOException {
        try {
            return git.text("rev-parse", "--verify", "--quiet", "HEAD^{commit}").strip();
        } catch (GitProcess.Failure failure) {
            if (failure.code != 1) throw failure;
            String ref = git.text("symbolic-ref", "--quiet", "HEAD").strip();
            if (!ref.startsWith("refs/heads/")) throw failure;
            try {
                git.text("show-ref", "--verify", "--quiet", ref);
            } catch (GitProcess.Failure absent) {
                if (absent.code == 1) return EMPTY;
                throw absent;
            }
            throw new IOException("HEAD 存在但无法读取提交对象");
        }
    }
}
