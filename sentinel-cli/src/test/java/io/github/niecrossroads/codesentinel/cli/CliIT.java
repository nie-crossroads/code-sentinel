package io.github.niecrossroads.codesentinel.cli;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 在独立 JVM 上验收最终制品。临时仓库没有 HEAD，无需提交。 */
class CliIT {
    private static final Set<String> ENVIRONMENT = Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "PATH");

    @TempDir
    Path temp;

    @ParameterizedTest(name = "{0} codesentinel {1}")
    @CsvSource(delimiter = '|', textBlock = """
            S01 | --help                           | 0 | review
            S01 | --version                        | 0 | CodeSentinel
            S01 | review --help                    | 0 | --staged
            S02 | review --staged --base main      | 2 | 互斥
            S02 | review --commit abc123 --staged  | 2 | 互斥
            S02 | review --base main --commit abc  | 2 | 互斥
            S02 | review --format xml              | 2 | --format
            S02 | review --format json,xml         | 2 | --format
            S02 | review --head abc                | 2 | --base
            S02 | review --open --format json      | 2 | html
            P0.1 | review --staged --preview       | 2 | 预览尚未实现
            P0.1 | review --format json            | 2 | 审查尚未实现
            """)
    void verifyJar(String id, String args, int expected, String message) throws Exception {
        Path repo = Files.createDirectory(temp.resolve("test repo"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main")));
        Path reports = Files.createDirectories(repo.resolve(".codesentinel/reports"));
        List<Path> previous = List.of(reports.resolve("latest.html"), reports.resolve("latest.json"));
        for (Path file : previous) {
            Files.writeString(file, "上一次报告");
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000L));
        }

        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xlog:class+load=info:file=../classes.log", "-jar", System.getProperty("cli.jar")));
        command.addAll(List.of(args.split(" ")));
        int exit = run(repo, command);
        String out = Files.readString(temp.resolve("stdout"));
        String err = Files.readString(temp.resolve("stderr"));
        System.out.printf("%s  java -jar %s %s  -> %d%n%s%s", id, System.getProperty("cli.jar"), args, exit, out, err);
        assertEquals(expected, exit);
        assertEquals("", exit == 0 ? err : out);
        assertTrue((exit == 0 ? out : err).contains(message));
        if (args.equals("--version")) {
            assertEquals("CodeSentinel " + System.getProperty("cli.version"), out.strip());
        }
        for (Path file : previous) {
            assertEquals("上一次报告", Files.readString(file));
            assertEquals(1_700_000_000_000L, Files.getLastModifiedTime(file).toMillis());
        }
        // 覆盖整个短命进程，避免轮询端口漏掉瞬时监听。先确认日志来自实际入口。
        String classes = Files.readString(temp.resolve("classes.log"));
        assertTrue(classes.contains(CodeSentinel.class.getName() + " source:"));
        for (String type : List.of("org.springframework.ai.", "java.net.Socket ", "java.net.ServerSocket ",
                "java.nio.channels.SocketChannel ", "java.nio.channels.ServerSocketChannel ", "java.net.http.HttpClient ")) {
            assertFalse(classes.contains("] " + type), type);
        }
        System.out.println("旧报告内容及时间戳不变，未加载模型、TCP 连接或监听类。");
    }

    private int run(Path repo, List<String> command) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(command).directory(repo.toFile())
                .redirectOutput(temp.resolve("stdout").toFile()).redirectError(temp.resolve("stderr").toFile());
        builder.environment().keySet().removeIf(key -> !ENVIRONMENT.contains(key.toUpperCase(Locale.ROOT)));
        Process process = builder.start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("子进程未按时退出");
        }
        return process.exitValue();
    }
}
