package io.github.codesentinel.git;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 只执行固定的 Git 只读命令。禁止索引刷新、文件监视器、替换对象和缺失对象的网络访问。 */
final class GitProcess {
    private static final int METADATA_LIMIT = 32 * 1024 * 1024;
    private final Path root;
    private final String executable;

    private GitProcess(Path root, String executable) {
        this.root = root;
        this.executable = executable;
    }

    static GitProcess open(Path directory) throws IOException {
        String name = java.io.File.separatorChar == '\\' ? "git.exe" : "git";
        // 不让 Windows 从业务仓库的当前目录隐式查找同名程序。
        String search = System.getenv("PATH");
        if (search == null) throw new IOException("未配置 PATH，无法定位 Git");
        for (String folder : search.split(java.io.File.pathSeparator)) {
            Path git;
            try {
                git = Path.of(folder.replace("\"", "")).resolve(name);
            } catch (InvalidPathException ignored) {
                continue;
            }
            if (!git.isAbsolute() || !Files.isRegularFile(git) || !Files.isExecutable(git)) continue;
            var probe = new GitProcess(directory.toRealPath(), git.toString());
            String top;
            try {
                top = probe.text("rev-parse", "--show-toplevel");
            } catch (IOException e) {
                throw new IOException("无法定位 Git 工作区，请在可信的非裸 Git 仓库中运行", e);
            }
            if (!top.endsWith("\n") || top.length() == 1) throw new IOException("Git 工作区路径无效");
            return new GitProcess(Path.of(top.substring(0, top.length() - 1)).toRealPath(), git.toString());
        }
        throw new IOException("未找到 Git，请检查 PATH");
    }

    Path root() {
        return root;
    }

    String text(String... args) throws IOException {
        return execute((in, out) -> {
            out.close();
            byte[] bytes = in.readNBytes(METADATA_LIMIT + 1);
            if (bytes.length > METADATA_LIMIT) throw new IOException("Git 清单超过 32 MiB 上限");
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                throw new IOException("Git 路径或元数据不是有效的 UTF-8", e);
            }
        }, args);
    }

    interface Exchange<T> {
        T run(InputStream in, OutputStream out) throws IOException;
    }

    <T> T execute(Exchange<T> exchange, String... args) throws IOException {
        var command = new ArrayList<>(List.of(executable, "--no-pager", "--no-optional-locks",
                "--no-replace-objects", "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false",
                "-c", "protocol.allow=never", "-c", "core.hooksPath=/dev/null", "-C", root.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> k.toUpperCase(Locale.ROOT).startsWith("GIT_")
                || k.toUpperCase(Locale.ROOT).startsWith("CODESENTINEL_"));
        env.put("GIT_NO_LAZY_FETCH", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("LC_ALL", "C");
        var process = builder.start();
        var task = new FutureTask<T>(() -> {
            T result;
            try (var in = new BufferedInputStream(process.getInputStream()); var out = process.getOutputStream()) {
                result = exchange.run(in, out);
            }
            int code = process.waitFor();
            if (code != 0) throw new Failure(args[0], code);
            return result;
        });
        Thread.ofPlatform().daemon().name("codesentinel-git").start(task);
        try {
            return task.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Git 操作被中断", e);
        } catch (TimeoutException e) {
            throw new IOException("Git 操作超时，请检查仓库后重试", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Git 输出解析失败", e.getCause());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            task.cancel(true);
        }
    }

    static final class Failure extends IOException {
        final int code;
        Failure(String command, int code) {
            super("Git " + command + " 失败，退出码 " + code);
            this.code = code;
        }
    }
}
