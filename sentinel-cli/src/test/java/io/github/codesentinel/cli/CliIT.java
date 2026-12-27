package io.github.codesentinel.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

/** 在独立 JVM 上验收最终制品。临时仓库没有 HEAD，无需提交。 */
class CliIT {
    private static final Set<String> ENVIRONMENT = Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "PATH", "LANG", "LC_ALL");

    @TempDir
    Path temp;

    @AfterEach
    void releaseWindowsObjects() throws IOException {
        if (java.io.File.separatorChar != '\\') return;
        try (var paths = Files.walk(temp)) {
            paths.filter(Files::isRegularFile).forEach(path -> path.toFile().setWritable(true));
        }
    }

    @ParameterizedTest(name = "{0} codesentinel {1}")
    @CsvSource(delimiter = '|', textBlock = """
            S01 | --help                           | 0 | review
            S01 | --version                        | 0 | CodeSentinel
            S01 | review --help                    | 0 | --staged
            S01 | review --help                    | 0 | --full
            S02 | review --full --staged           | 2 | 互斥
            S02 | review --full --resume           | 2 | --allow-cloud
            S02 | review --full --resume --preview | 2 | --resume
            S02 | review --mapper-xml              | 2 | --full
            S02 | review --full --commit abc       | 2 | 互斥
            S02 | review --staged --base main      | 2 | 互斥
            S02 | review --commit abc123 --staged  | 2 | 互斥
            S02 | review --base main --commit abc  | 2 | 互斥
            S02 | review --format xml              | 2 | --format
            S02 | review --format json,xml         | 2 | --format
            S02 | review --head abc                | 2 | --base
            S02 | review --open --format json      | 2 | html
            A02 | review --staged --preview        | 0 | 暂存区没有待审查的变更
            A02 | review --staged                  | 0 | empty / none
            A02 | review --staged --format json    | 0 | empty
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
        if (id.equals("A02") && !args.contains("--preview")) {
            var data = new JsonMapper().readTree(Files.readString(reports.resolve("latest.json")));
            assertEquals("empty", data.get("status").asString());
            assertEquals(0, data.at("/usage/requests").asInt());
            assertEquals(!args.contains("--format json"), Files.exists(reports.resolve("latest.html")));
            if (args.contains("--format json")) assertEquals(data, new JsonMapper().readTree(out));
        } else {
            for (Path file : previous) {
                assertEquals("上一次报告", Files.readString(file));
                assertEquals(1_700_000_000_000L, Files.getLastModifiedTime(file).toMillis());
            }
        }
        // 覆盖整个短命进程，避免轮询端口漏掉瞬时监听。先确认日志来自实际入口。
        String classes = Files.readString(temp.resolve("classes.log"));
        assertTrue(classes.contains(CodeSentinel.class.getName() + " source:"));
        for (String type : List.of("org.springframework.ai.", "java.net.Socket ", "java.net.ServerSocket ",
                "java.nio.channels.ServerSocketChannel ", "java.net.http.HttpClient ")) {
            assertFalse(classes.contains("] " + type), type);
        }
        // S01/S02 不接触快照。采集快照时 JDK 的文件通道也会加载 SocketChannel 类型。
        if (id.equals("S01") || id.equals("S02")) assertFalse(classes.contains("] java.nio.channels.SocketChannel "));
        System.out.println("仅正式审查更新最近报告，未加载模型、HTTP 客户端或监听类。");
    }

    @Test
    void onlyCurrentPromptTemplatesArePackaged() throws IOException {
        try (var jar = new JarFile(System.getProperty("cli.jar"))) {
            var templates = jar.stream().filter(entry -> !entry.isDirectory())
                    .filter(entry -> entry.getName().startsWith("prompts/")).toList();
            assertEquals(List.of("prompts/pro/direct.md", "prompts/pro/full.md", "prompts/pro/plan.md", "prompts/pro/review.md",
                            "prompts/pro/tools.md", "prompts/pro/verify.md"),
                    templates.stream().map(entry -> entry.getName()).sorted().toList());
            for (var template : templates) assertTrue(template.getSize() > 0, template.getName());
        }
    }

    @Test
    void localConfigIsNeverPackaged() throws IOException {
        try (var jar = new JarFile(System.getProperty("cli.jar"))) {
            assertFalse(jar.stream().anyMatch(entry -> entry.getName().endsWith("codesentinel.local.yml")));
        }
    }

    @Test
    void loadsOnlyTheToolsConfigAfterCloudAuthorization() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("reviewed repo"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main")));
        Files.writeString(repo.resolve("Demo.java"), "class Demo {}");
        Files.writeString(repo.resolve("codesentinel.local.yml"), "model: {apiKey: MOCK_EXCLUDED}");
        assertEquals(0, run(repo, List.of("git", "add", "-f", "--", ".")));

        Path home = Files.createDirectory(temp.resolve("tool home"));
        Path jar = Files.copy(Path.of(System.getProperty("cli.jar")), home.resolve("codesentinel.jar"));
        Path config = Files.writeString(home.resolve("codesentinel.local.yml"), """
                model:
                  baseUrl: https://example.invalid
                  name: mock
                database:
                  schema: sentinel
                """);
        // 子进程没有密钥。能走到密钥检查即表明已从工具目录加载模型，且未使用被审仓库的配置。
        var missingKey = jsonUsing(jar, repo, 2, "--allow-cloud");
        assertTrue(missingKey.get("message").asString().contains("CODESENTINEL_API_KEY"));
        assertEquals(1, missingKey.at("/coverage/failed").asInt());
        assertEquals(1, missingKey.at("/coverage/skipped").asInt());

        Files.writeString(config, "database: {password: MOCK_EXCLUDED, unknown: invalid}");
        var invalid = jsonUsing(jar, repo, 2, "--allow-cloud");
        assertTrue(invalid.get("message").asString().contains("无法读取 codesentinel.local.yml"));
        assertEquals("preview", jsonUsing(jar, repo, 0, "--preview", "--allow-cloud").get("status").asString());
        assertFalse(Files.readString(temp.resolve("classes.log")).contains(LocalConfig.class.getName() + " source:"));
        assertEquals("evidence", jsonUsing(jar, repo, 0, "--evidence", "--allow-cloud").get("status").asString());
        assertFalse(Files.readString(temp.resolve("classes.log")).contains(LocalConfig.class.getName() + " source:"));
        assertTrue(jsonUsing(jar, repo, 2).get("message").asString().contains("--allow-cloud"));
        assertFalse(Files.readString(temp.resolve("classes.log")).contains(LocalConfig.class.getName() + " source:"));
    }

    @Test
    void initialCommitAndExclusionsShareTheSameJsonPlan() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("test repo"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main", "--object-format=sha256")));
        String source = "金额 校验.java";
        Files.writeString(repo.resolve(source), "\n\n\n\n\n\nclass Amount {} // STAGED_ONLY\n");
        Files.writeString(repo.resolve(".env"), "MOCK_EXCLUDED");
        Files.createDirectories(repo.resolve("generated"));
        Files.writeString(repo.resolve("generated/Skip.java"), "MOCK_EXCLUDED");
        Files.write(repo.resolve("data.bin"), new byte[]{0, 1});
        assertEquals(0, run(repo, List.of("git", "add", "--force", "--", ".")));
        Files.writeString(repo.resolve(source), "class Amount {} // WORKTREE_ONLY\n");
        Files.writeString(repo.resolve("Extra.java"), "class Extra {}");
        var previous = Files.createDirectories(repo.resolve(".codesentinel/reports")).resolve("latest.json");
        Files.writeString(previous, "old result");
        var index = Files.readAllBytes(repo.resolve(".git/index"));

        var preview = json(repo, 0, "--staged", "--preview");
        var review = json(repo, 2, "--staged");
        var workspace = json(repo, 0, "--preview");
        var full = json(repo, 0, "--full", "--preview");
        assertTrue(full.get("estimatedTargetTokens").asLong() > 0);
        assertEquals(200000, full.get("maxTokens").asLong());
        assertEquals("full", full.get("scope").asString());
        assertEquals(2, full.at("/summary/included").asInt());
        assertFalse(full.toString().contains("WORKTREE_ONLY"));
        assertEquals(full.get("files"), json(repo, 2, "--full").get("files"));
        assertEquals("full", json(repo, 0, "--full", "--evidence").get("scope").asString());
        assertEquals("EMPTY_TREE", preview.get("base").asString());
        assertEquals("preview", preview.get("status").asString());
        assertEquals("failed", review.get("status").asString());
        assertTrue(review.get("message").asString().contains("--allow-cloud"));
        assertEquals(preview.get("snapshotId"), review.get("snapshotId"));
        assertEquals(preview.get("files"), review.get("files"));
        assertEquals(1, preview.at("/summary/included").asInt());
        assertEquals(3, preview.at("/summary/skipped").asInt());
        assertEquals(2, workspace.at("/summary/included").asInt());
        var target = preview.get("files").valueStream().filter(f -> f.get("path").asString().equals(source))
                .findFirst().orElseThrow();
        assertTrue(target.get("oldPath").isNull());
        assertEquals("added", target.get("kind").asString());
        assertEquals("new", target.get("side").asString());
        assertEquals(7, target.at("/hunks/0/newCount").asInt());
        assertEquals("old result", Files.readString(previous));
        assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
    }

    @Test
    void evidenceReadsOnlyTheSelectedSnapshotAndCountsFailures() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("java"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main", "--object-format=sha256")));
        String staged = "class Price { int amount() { return 123; } }";
        String working = "class Price { int amount() { return 456; } }";
        Files.writeString(repo.resolve("Price.java"), staged);
        Files.createDirectories(repo.resolve("secrets"));
        Files.writeString(repo.resolve("secrets/Token.java"), "MOCK_EXCLUDED");
        assertEquals(0, run(repo, List.of("git", "add", "-f", "--", ".")));
        Files.writeString(repo.resolve("Price.java"), working);
        Files.writeString(repo.resolve("Broken.java"), "???");
        byte[] index = Files.readAllBytes(repo.resolve(".git/index"));
        var plan = json(repo, 0, "--preview", "--staged");
        var evidence = json(repo, 0, "--evidence", "--staged");
        assertEquals(plan.get("snapshotId"), evidence.get("snapshotId"));
        assertFalse(plan.toString().contains("return 123"));
        assertTrue(evidence.toString().contains("return 123"));
        assertFalse(evidence.toString().contains("return 456"));
        assertEquals("evidence", evidence.get("status").asString());
        assertEquals(1, evidence.at("/summary/skipped").asInt());
        assertEquals("Price.java", evidence.at("/groups/0/targets/0").asString());
        var workspace = json(repo, 2, "--evidence");
        assertEquals("failed", workspace.get("status").asString());
        assertEquals(1, workspace.at("/summary/failed").asInt());
        assertEquals(1, workspace.at("/summary/analyzed").asInt());
        assertTrue(workspace.toString().contains("return 456"));
        assertFalse(workspace.toString().contains("return 123"));
        assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
        assertEquals(working, Files.readString(repo.resolve("Price.java")));
        assertFalse(Files.exists(repo.resolve(".codesentinel")));
    }

    @Test
    void a01AndA06RunThePackagedAgentWithAnOfflineModel() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("agent"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main")));
        String staged = """
                package example;
                import java.math.BigDecimal;
                import java.math.RoundingMode;
                class Pair {
                    BigDecimal fee(double amount) {
                        return new BigDecimal(amount).setScale(2, RoundingMode.CEILING);
                    }
                    BigDecimal tax(double amount) {
                        return new BigDecimal(amount).setScale(2, RoundingMode.CEILING);
                    }
                }
                """;
        Path file = repo.resolve("Pair.java");
        Files.writeString(file, staged);
        Files.createDirectory(repo.resolve("secrets"));
        Files.writeString(repo.resolve("secrets/Key.java"), "class Key { int MOCK_EXCLUDED; }");
        assertEquals(0, run(repo, List.of("git", "-c", "core.autocrlf=false", "add", "-f", "--", ".")));
        byte[] index = Files.readAllBytes(repo.resolve(".git/index"));
        String fixed = staged.replace("new BigDecimal(amount)", "BigDecimal.valueOf(amount)") + "// WORKTREE_ONLY";
        Files.writeString(file, fixed);
        var result = offline(repo, true);
        assertEquals("complete", result.get("status").asString());
        assertEquals("v15", result.get("promptVersion").asString());
        assertEquals(1, result.at("/coverage/reviewed").asInt());
        assertEquals(1, result.at("/coverage/skipped").asInt());
        assertEquals(2, result.get("findings").size());
        assertEquals(6, result.at("/findings/0/line").asInt());
        assertEquals(9, result.at("/findings/1/line").asInt());
        assertEquals(2, result.at("/findings/0/sources").size());
        assertEquals("rule", result.at("/findings/1/sources/0").asString());
        // 两个方法体随完整新增文件一并提供，按签名定位后只需提交与复核。
        assertEquals(2, result.at("/usage/requests").asInt());
        var work = offline(repo, false);
        assertEquals("clear", work.get("recommendation").asString());
        assertEquals(0, work.get("findings").size());
        assertNotEquals(result.get("snapshotId"), work.get("snapshotId"));
        assertEquals(fixed, Files.readString(file));
        assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
        var reports = repo.resolve(".codesentinel/reports");
        assertEquals(work, new JsonMapper().readTree(Files.readString(reports.resolve("latest.json"))));
        assertFalse(Files.exists(reports.resolve("latest.html")));
        assertEquals(2, new io.github.codesentinel.report.ReportStore(repo).list().size());
    }

    private JsonNode offline(Path repo, boolean staged) throws Exception {
        String testClasses = Path.of(FixtureReview.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfixture.staged=" + staged, "-cp", testClasses + java.io.File.pathSeparator + System.getProperty("cli.jar"),
                FixtureReview.class.getName(), "review", "--format", "json"));
        if (staged) command.add("--staged");
        int exit = run(repo, command);
        String output = Files.readString(temp.resolve("stdout"));
        assertEquals(0, exit, output);
        assertFalse(output.contains("MOCK_EXCLUDED") || output.contains("WORKTREE_ONLY"));
        return new JsonMapper().readTree(output);
    }

    @Test
    void r01AndR02ReadPolicyFromIndexAndKeepStdoutMachineReadable() throws Exception {
        var repo = Files.createDirectory(temp.resolve("订单 demo"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main")));
        var settings = Files.writeString(repo.resolve("codesentinel.yml"), "policy: {failOn: high}");
        String injection = "</script><img src=x onerror='window.injected=true'>";
        Files.writeString(repo.resolve("支付 demo.java"), """
                class Payment {
                    void pay(int account) {
                        charge(account); // %s
                    }
                    void charge(int account) {}
                }
                """.formatted(injection));
        assertEquals(0, run(repo, List.of("git", "add", "--", ".")));
        Files.writeString(settings, "policy: {failOn: none}");
        var testClasses = Path.of(FixtureReview.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var base = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", testClasses + java.io.File.pathSeparator + System.getProperty("cli.jar"),
                FixtureReview.class.getName(), "review", "--staged");
        var reports = repo.resolve(".codesentinel/reports");
        assertEquals(1, run(repo, base));
        var result = new JsonMapper().readTree(Files.readString(reports.resolve("latest.json")));
        assertTrue(result.at("/policy/blocked").asBoolean());
        assertEquals("hold", result.get("recommendation").asString());
        assertFalse(Files.readString(reports.resolve("latest.html")).contains(injection));
        var jsonOnly = new ArrayList<>(base);
        jsonOnly.addAll(List.of("--format", "json", "--fail-on", "none"));
        assertEquals(0, run(repo, jsonOnly));
        assertEquals("", Files.readString(temp.resolve("stderr")));
        assertEquals(Files.readString(reports.resolve("latest.json")), Files.readString(temp.resolve("stdout")).strip());
        assertTrue(Files.readString(reports.resolve("latest.json")).contains(injection));
        assertFalse(Files.exists(reports.resolve("latest.html")));
        var history = new ArrayList<>(List.of(base.getFirst(), "-jar", System.getProperty("cli.jar"), "report", "list"));
        assertEquals(0, run(repo, history));
        assertEquals(2, Files.readAllLines(temp.resolve("stdout")).size());
        history.set(history.size()-1, "open");
        assertEquals(2, run(repo, history));
        assertTrue(Files.readString(temp.resolve("stderr")).contains("HTML 不存在"));
    }

    @Test
    void excludedOnlyIsEmptyAndReadFailureIsAnError() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("empty"));
        assertEquals(0, run(repo, List.of("git", "init", "-q", "--template=", "-b", "main")));
        Files.writeString(repo.resolve(".env"), "MOCK_EXCLUDED");
        var empty = json(repo, 0);
        assertEquals("empty", empty.get("status").asString());
        assertEquals("none", empty.get("recommendation").asString());
        assertEquals(1, empty.at("/summary/skipped").asInt());
        Files.write(repo.resolve("Bad.java"), new byte[]{(byte) 0xff});
        var failed = json(repo, 2, "--preview");
        assertEquals("failed", failed.get("status").asString());
        assertEquals(1, failed.at("/summary/failed").asInt());
        assertTrue(Files.readString(temp.resolve("stderr")).contains("失败"));
    }

    private JsonNode json(Path repo, int expected, String... options) throws Exception {
        return jsonUsing(Path.of(System.getProperty("cli.jar")), repo, expected, options);
    }

    private JsonNode jsonUsing(Path jar, Path repo, int expected, String... options) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xlog:class+load=info:file=../classes.log", "-jar", jar.toString(),
                "review", "--format", "json"));
        command.addAll(List.of(options));
        int exit = run(repo, command);
        var out = Files.readString(temp.resolve("stdout"));
        var err = Files.readString(temp.resolve("stderr"));
        assertEquals(expected, exit, err);
        assertEquals(exit == 0, err.isEmpty());
        assertFalse((out + err).contains("MOCK_EXCLUDED"));
        assertFalse(out.contains("STAGED_ONLY") || out.contains("WORKTREE_ONLY"));
        assertFalse(Files.readString(temp.resolve("classes.log")).contains("] org.springframework.ai."));
        return new JsonMapper().readTree(out);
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
