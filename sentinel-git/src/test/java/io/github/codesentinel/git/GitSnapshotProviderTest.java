package io.github.codesentinel.git;

import io.github.codesentinel.core.model.ReviewGroup;
import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.core.model.ReviewSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.codesentinel.core.model.ReviewRequest.Scope.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.*;
import static io.github.codesentinel.core.model.ReviewSnapshot.Side.*;
import static org.junit.jupiter.api.Assertions.*;

class GitSnapshotProviderTest {
    private static final String FEE = "src/main/java/example/FeeCalculator.java";
    private static final String HELPER = "src/main/java/example/FeePolicy.java";
    private static final String EXTRA = "src/main/java/example/OnlyInWorkspace.java";
    private static final String PREFIX = "package example;\nimport java.math.*;\n\nclass FeeCalculator {\n"
            + "    BigDecimal fee(double amount) {\n        // 金额\n";
    private static final String BASE = PREFIX + "        return BigDecimal.valueOf(amount);\n    }\n}\n";
    private static final String STAGE = PREFIX + "        return new BigDecimal(amount); // STAGED_ONLY\n    }\n}\n";
    private static final String DISK = PREFIX + "        return BigDecimal.valueOf(amount); // WORKTREE_ONLY\n    }\n}\n";
    private static final String POLICY = "class FeePolicy {}\n";

    @TempDir Path temp;
    private Path repo;

    private void init(String format) throws Exception {
        repo = Files.createDirectory(temp.resolve("示例 repo"));
        git("init", "--quiet", "--template=", "--initial-branch=main", "--object-format=" + format);
        git("config", "core.autocrlf", "false");
    }

    @AfterEach
    void releaseWindowsObjects() throws IOException {
        if (java.io.File.separatorChar != '\\' || repo == null || !Files.exists(repo.resolve(".git/objects"))) return;
        try (var paths = Files.walk(repo.resolve(".git/objects"))) {
            paths.filter(Files::isRegularFile).forEach(path -> path.toFile().setWritable(true));
        }
    }

    private String git(String... args) throws Exception {
        return gitInput("", args);
    }

    private String gitInput(String stdin, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "--no-optional-locks", "-c", "core.fsmonitor=false",
                "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgSign=false",
                "-c", "core.hooksPath=/dev/null", "-c", "core.quotePath=false"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true);
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        var process = builder.start();
        try (var in = process.getOutputStream()) {
            in.write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), text);
        return text;
    }

    private void write(String path, String text) {
        try {
            Files.createDirectories(repo.resolve(path).getParent());
            Files.writeString(repo.resolve(path), text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void baseline() throws Exception {
        write(FEE, BASE);
        write(HELPER, POLICY);
        write(".gitignore", "ignored/\n.codesentinel/\n");
        git("add", "--", FEE, HELPER, ".gitignore");
        git("commit", "-qm", "Fixture baseline");
    }

    private ReviewRequest request(ReviewRequest.Scope scope, boolean preview) {
        return new ReviewRequest(scope, null, null, preview, false, Set.of(ReviewRequest.Format.JSON),
                Set.of("java"), new ReviewRequest.Budget(1, Duration.ofSeconds(5)));
    }

    private ReviewSnapshot capture(ReviewRequest.Scope scope) throws IOException {
        return new GitSnapshotProvider(repo).capture(request(scope, true));
    }

    @Test
    void mapperContextIsOptInFrozenAndHiddenFromTargetsAndTools() throws Exception {
        init("sha256");
        baseline();
        String path = "src/main/resources/mapper/items.xml";
        write(path, "<mapper namespace='demo.Items'/>");
        write("OtherMapper.xml", "<mapper namespace='demo.Other'/>");
        write("ignored/IgnoredMapper.xml", "ignored");
        write("target/BuildMapper.xml", "generated");
        write("keys/SecretMapper.xml", "sensitive");
        write("pom.xml", "non-mapper");
        var reads = new ArrayList<String>();
        var plain = new GitSnapshotProvider(repo, reads::add, () -> {}).capture(request(FULL, true));
        assertTrue(plain.reader().mapperXml().isEmpty());
        assertTrue(reads.stream().noneMatch(p -> p.endsWith(".xml")));
        reads.clear();
        var provider = new GitSnapshotProvider(repo, reads::add, () -> {}, true);
        var full = provider.capture(request(FULL, true));
        assertEquals(Set.of(FEE, HELPER, path, "OtherMapper.xml"), Set.copyOf(reads));
        assertEquals(plain.changes(), full.changes());
        assertNotEquals(plain.id(), full.id());
        assertEquals(Set.of(FEE, HELPER), full.reader().paths(NEW));
        assertEquals(Set.of(path, "OtherMapper.xml"), full.reader().mapperXml().keySet());
        assertTrue(full.reader().readFile(path, NEW).isEmpty());
        var group = new ReviewGroup("a", Set.of(FEE), Set.of(), Set.of("java"), request(FULL, true).budget());
        assertTrue(full.readerFor(group).mapperXml().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> provider.capture(request(STAGED, true)));
        write(path, "<mapper namespace='demo.Replaced'/>");
        assertEquals("<mapper namespace='demo.Items'/>", full.reader().mapperXml().get(path));
        assertNotEquals(full.id(), provider.capture(request(FULL, true)).id());
        assertEquals(plain.id(), capture(FULL).id());
        write(path, "x".repeat(1024 * 1024 + 1));
        assertThrows(IOException.class, () -> provider.capture(request(FULL, true)));
    }

    private String state() throws Exception {
        return git("status", "--short") + git("ls-files", "--stage") + git("show-ref")
                + Files.readString(repo.resolve(FEE)) + Files.readString(repo.resolve(HELPER))
                + Files.readString(repo.resolve(EXTRA));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sha1", "sha256"})
    void partialStagingIsReadOnlyAndIsolatesAllContext(String format) throws Exception {
        init(format);
        baseline();
        write(FEE, STAGE);
        git("add", "--", FEE);
        write(FEE, DISK);
        write(HELPER, POLICY + "// WORKTREE_HELPER_ONLY\n");
        write(EXTRA, "class OnlyInWorkspace {}\n");
        write("ignored/Hidden.java", "hidden");
        String before = state();
        byte[] index = Files.readAllBytes(repo.resolve(".git/index"));
        var staged = new GitSnapshotProvider(repo.resolve("src")).capture(request(STAGED, true));
        var workspace = capture(WORKSPACE);
        assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
        assertEquals(before, state());
        assertEquals(git("rev-parse", "HEAD").strip(), staged.base());
        assertEquals(1, staged.changes().size());
        var change = staged.changes().getFirst();
        assertEquals(FEE, change.path());
        assertEquals(List.of(new Hunk(7, 1, 7, 1)), change.hunks());
        assertEquals(3, workspace.changes().size());
        assertNotEquals(staged.id(), workspace.id());
        assertTrue(workspace.reader().readFile("ignored/Hidden.java", NEW).isEmpty());
        var group = new ReviewGroup("fees", Set.of(FEE), Set.of(HELPER, EXTRA), Set.of("java"), request(STAGED, true).budget());
        var reader = staged.readerFor(group);
        assertEquals(git("show", ":" + FEE), reader.readFile(FEE, NEW).orElseThrow());
        assertEquals(STAGE, reader.readFile(FEE, NEW).orElseThrow());
        assertEquals(BASE, reader.readFile(FEE, OLD).orElseThrow());
        assertEquals(POLICY, reader.readFile(HELPER, NEW).orElseThrow());
        assertEquals(Optional.empty(), reader.readFile(EXTRA, NEW));
        assertEquals(DISK, workspace.readerFor(group).readFile(FEE, NEW).orElseThrow());
        String helper = Files.readString(repo.resolve(HELPER));
        write(HELPER, "external editing");
        assertEquals(staged.id(), capture(STAGED).id());
        assertNotEquals(workspace.id(), capture(WORKSPACE).id());
        git("add", "--", HELPER);
        assertEquals(POLICY, reader.readFile(HELPER, NEW).orElseThrow());
        assertEquals(helper, workspace.readerFor(group).readFile(HELPER, NEW).orElseThrow());
        System.out.printf("A01/A10 %s staged=1 workspace=3 line=7 old/new OK, leaked markers=0, unchanged index/refs/source%n", format);
    }

    @Test
    void emptyIndexDoesNotFallBackToDiskOrIntentToAdd() throws Exception {
        init("sha1");
        baseline();
        write(FEE, DISK);
        write(EXTRA, "class Untracked {}");
        git("add", "-N", "--", EXTRA);
        assertTrue(capture(STAGED).changes().isEmpty());
        assertEquals(2, capture(WORKSPACE).changes().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sha1", "sha256"})
    void fullUsesOnlyCurrentJavaSourcesAndKeepsCleanTrackedFiles(String format) throws Exception {
        init(format);
        baseline();
        assertTrue(capture(WORKSPACE).changes().isEmpty());
        assertEquals(Set.of(FEE, HELPER), capture(FULL).reader().paths(NEW));
        write(FEE, STAGE);
        write("Removed.java", "class Removed {}");
        git("add", "--", FEE, "Removed.java");
        Files.delete(repo.resolve("Removed.java"));
        write(FEE, DISK);
        write(EXTRA, "class OnlyInWorkspace {}\r\n// second");
        write("ignored/Hidden.java", "hidden");
        write("target/Generated.java", "generated");
        write("secrets/Key.java", "secret");
        write("README.md", "not a target");
        write("codesentinel.yml", "policy: {failOn: high}");
        var before = state();
        byte[] index = Files.readAllBytes(repo.resolve(".git/index"));
        var reads = new ArrayList<String>();
        var provider = new GitSnapshotProvider(repo.resolve("src"), reads::add, () -> {});
        var local = provider.captureLocal(request(FULL, false), true);
        var full = local.snapshot();
        assertEquals("policy: {failOn: high}", local.settings());
        assertEquals("EMPTY_TREE", full.base());
        assertEquals("workspace", full.target());
        assertEquals(List.of(FEE, HELPER, EXTRA), reads);
        assertEquals(Set.of(FEE, HELPER, EXTRA), full.reader().paths(NEW));
        assertTrue(full.reader().paths(OLD).isEmpty());
        assertEquals(DISK, full.reader().readFile(FEE, NEW).orElseThrow());
        assertEquals(5, full.changes().size());
        assertTrue(full.changes().stream().allMatch(c -> c.kind() == Kind.ADDED));
        assertEquals(List.of("secrets/Key.java", "target/Generated.java"), full.changes().stream()
                .filter(c -> c.selection() == Selection.SKIPPED).map(Change::path).toList());
        assertEquals(List.of(new Hunk(0, 0, 1, 9)), full.changes().stream()
                .filter(c -> FEE.equals(c.path())).findFirst().orElseThrow().hunks());
        assertEquals(List.of(new Hunk(0, 0, 1, 2)), full.changes().stream()
                .filter(c -> EXTRA.equals(c.path())).findFirst().orElseThrow().hunks());
        assertEquals(full.id(), capture(FULL).id());
        assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
        assertEquals(before, state());
        write(FEE, "class Changed {}");
        assertEquals(DISK, full.reader().readFile(FEE, NEW).orElseThrow());
        assertNotEquals(full.id(), capture(FULL).id());
    }

    @Test
    void initialUsesEmptyTreeAndNewSide() throws Exception {
        init("sha256");
        write(FEE, STAGE);
        git("add", "--", FEE);
        write(FEE, DISK);
        var snapshot = capture(STAGED);
        assertEquals("EMPTY_TREE", snapshot.base());
        var file = snapshot.changes().getFirst();
        assertEquals(Kind.ADDED, file.kind());
        assertEquals(NEW, file.side());
        assertEquals(List.of(new Hunk(0, 0, 1, 9)), file.hunks());
        assertTrue(snapshot.reader().readFile(FEE, OLD).isEmpty());
        assertEquals(STAGE, snapshot.reader().readFile(FEE, NEW).orElseThrow());
        assertEquals(DISK, capture(WORKSPACE).reader().readFile(FEE, NEW).orElseThrow());
    }

    @Test
    void stagedPolicyAndBranchComeFromFrozenInventory() throws Exception {
        init("sha256");
        String settings = "policy: {failOn: high}";
        write("codesentinel.yml", settings);
        git("add", "--", "codesentinel.yml");
        write("codesentinel.yml", "policy: {failOn: none}");
        var provider = new GitSnapshotProvider(repo);
        var staged = provider.captureLocal(new ReviewRequest(STAGED, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of(), new ReviewRequest.Budget(1, Duration.ofSeconds(1))), true);
        assertEquals(settings, staged.settings());
        assertEquals("main", staged.branch());
        assertEquals(repo.toRealPath(), staged.root());
        assertTrue(staged.snapshot().reader().readFile("codesentinel.yml", NEW).isEmpty());
        var workspace = provider.captureLocal(new ReviewRequest(WORKSPACE, null, null, false, false,
                Set.of(ReviewRequest.Format.JSON), Set.of(), new ReviewRequest.Budget(1, Duration.ofSeconds(1))), true);
        assertEquals("policy: {failOn: none}", workspace.settings());
    }

    @Test
    void exclusionsPrecedeAnyContentAccessForBothModes() throws Exception {
        init("sha1");
        write(FEE, STAGE);
        var excluded = List.of("target/Generated.java", "a/generated/Out.java", ".env", "secrets/Key.java",
                "sample.pem", "image.bin", ".codesentinel/reports/latest.json", "docs/readme.txt");
        for (String name : excluded) write(name, "EXCLUDED_" + name);
        git("add", "-f", "--", ".");
        for (var scope : List.of(STAGED, WORKSPACE)) {
            var reads = new ArrayList<String>();
            var provider = new GitSnapshotProvider(repo, reads::add, () -> {});
            var preview = provider.capture(request(scope, true));
            var actual = provider.capture(request(scope, false));
            assertEquals(preview.id(), actual.id());
            assertEquals(preview.changes(), actual.changes());
            assertEquals(List.of(FEE, FEE), reads);
            var plan = new ReviewPlan(request(scope, true), preview);
            assertEquals(1, plan.count(Selection.INCLUDED));
            assertEquals(excluded.size(), plan.count(Selection.SKIPPED));
            for (String path : excluded) {
                assertTrue(preview.reader().readFile(path, NEW).isEmpty());
                assertTrue(actual.reader().readFile(path, OLD).isEmpty());
                assertTrue(preview.changes().stream().anyMatch(c -> path.equals(c.path()) && !c.reason().isBlank()));
            }
            System.out.printf("A04 %s included=1 skipped=%d excluded reads=0, preview and review identical%n", scope, excluded.size());
        }
    }

    @Test
    void preservesOldAndNewPathsAndDeletedLines() throws Exception {
        init("sha1");
        baseline();
        String renamed = "src/退款 service/新 名称.java";
        Files.createDirectories(repo.resolve(renamed).getParent());
        git("mv", "--", FEE, renamed);
        git("rm", "--", HELPER);
        write(renamed, DISK);
        for (var scope : List.of(STAGED, WORKSPACE)) {
            var snapshot = capture(scope);
            var moved = snapshot.changes().stream().filter(c -> c.kind() == Kind.RENAMED).findFirst().orElseThrow();
            assertEquals(FEE, moved.oldPath());
            assertEquals(renamed, moved.newPath());
            var group = new ReviewGroup("rename", Set.of(renamed), Set.of(), Set.of("java"), request(scope, true).budget());
            assertEquals(BASE, snapshot.readerFor(group).readFile(moved.oldPath(), OLD).orElseThrow());
            assertEquals(scope == STAGED ? BASE : DISK, snapshot.reader().readFile(renamed, NEW).orElseThrow());
            var deleted = snapshot.changes().stream().filter(c -> c.kind() == Kind.DELETED).findFirst().orElseThrow();
            assertEquals(OLD, deleted.side());
            assertEquals(HELPER, deleted.oldPath());
            assertEquals(List.of(new Hunk(1, 1, 0, 0)), deleted.hunks());
            assertTrue(snapshot.reader().readFile(HELPER, NEW).isEmpty());
        }
    }

    @Test
    void conflictStopsBeforeAnyReads() throws Exception {
        init("sha256");
        baseline();
        String first = git("rev-parse", ":" + FEE).strip();
        String second = git("rev-parse", ":" + HELPER).strip();
        gitInput("0 " + "0".repeat(first.length()) + "\t" + FEE + "\n100644 " + first + " 2\t" + FEE
                + "\n100644 " + second + " 3\t" + FEE + "\n", "update-index", "--index-info");
        String before = git("ls-files", "--stage");
        for (var scope : List.of(STAGED, WORKSPACE, FULL)) {
            var provider = new GitSnapshotProvider(repo, path -> fail("不应读入正文"), () -> {});
            var error = assertThrows(IOException.class, () -> provider.capture(request(scope, false)));
            assertTrue(error.getMessage().contains("冲突"), error.getMessage());
        }
        assertEquals(before, git("ls-files", "--stage"));
    }

    @ParameterizedTest
    @EnumSource(value = ReviewRequest.Scope.class, names = {"WORKSPACE", "FULL"})
    void retriesTransientEditsAndRejectsUnstableWorkspace(ReviewRequest.Scope scope) throws Exception {
        init("sha1");
        write(FEE, STAGE);
        var attempts = new AtomicInteger();
        var transientChange = new GitSnapshotProvider(repo, path -> {}, () -> {
            if (attempts.incrementAndGet() == 1) write(FEE, DISK);
        });
        assertEquals(DISK, transientChange.capture(request(scope, true)).reader().readFile(FEE, NEW).orElseThrow());
        assertEquals(2, attempts.get());
        attempts.set(0);
        var unstable = new GitSnapshotProvider(repo, path -> {}, () -> write(FEE, "x".repeat(attempts.incrementAndGet())));
        var error = assertThrows(IOException.class, () -> unstable.capture(request(scope, true)));
        assertTrue(error.getMessage().contains("持续变化"));
        assertEquals(3, attempts.get());
    }

    @Test
    void retriesAfterIndexIsReplacedAndUsesOnlyTheNewVersion() throws Exception {
        init("sha256");
        write(FEE, STAGE);
        git("add", "--", FEE);
        var first = Files.readAllBytes(repo.resolve(".git/index"));
        write(FEE, DISK);
        git("add", "--", FEE);
        var second = Files.readAllBytes(repo.resolve(".git/index"));
        Files.write(repo.resolve(".git/index"), first);
        var attempts = new AtomicInteger();
        var provider = new GitSnapshotProvider(repo, path -> {}, () -> {
            if (attempts.incrementAndGet() == 1) {
                try {
                    Files.write(repo.resolve(".git/index"), second);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
        var snapshot = provider.capture(request(STAGED, true));
        assertEquals(2, attempts.get());
        assertEquals(DISK, snapshot.reader().readFile(FEE, NEW).orElseThrow());
        assertEquals(capture(STAGED).id(), snapshot.id());
    }

    @Test
    void doesNotFollowIndexLinksOrRunConfiguredFilters() throws Exception {
        init("sha1");
        baseline();
        String link = gitInput("../outside.java", "hash-object", "-w", "--stdin").strip();
        git("update-index", "--add", "--cacheinfo", "120000," + link + ",Link.java");
        git("config", "filter.mock.clean", "echo invoked > FILTER_RAN && cat");
        write(".gitattributes", "*.java filter=mock\n");
        write(FEE, DISK);
        var reads = new ArrayList<String>();
        var provider = new GitSnapshotProvider(repo, reads::add, () -> {});
        var staged = provider.capture(request(STAGED, true));
        assertEquals(Selection.SKIPPED, staged.changes().getFirst().selection());
        assertTrue(staged.reader().readFile("Link.java", NEW).isEmpty());
        assertFalse(reads.contains("Link.java"));
        assertEquals(DISK, provider.capture(request(WORKSPACE, true)).reader().readFile(FEE, NEW).orElseThrow());
        assertFalse(Files.exists(repo.resolve("FILTER_RAN")));
    }

    @Test
    void unchangedOversizedContextDoesNotInventTargets() throws Exception {
        init("sha1");
        write("Big.java", "a".repeat(1024 * 1024 + 1));
        git("add", "--", "Big.java");
        git("commit", "-qm", "Oversized fixture");
        for (var scope : List.of(STAGED, WORKSPACE)) {
            var snapshot = capture(scope);
            assertEquals(List.of(), snapshot.changes());
            assertTrue(snapshot.reader().readFile("Big.java", NEW).isEmpty());
        }
        var full = capture(FULL);
        assertEquals(Selection.FAILED, full.changes().getFirst().selection());
        assertTrue(full.reader().paths(NEW).isEmpty());
    }

    @Test
    void unavailableAndBinaryFilesAreNeverReadable() throws Exception {
        init("sha1");
        write("Binary.java", "A\0B");
        write("Big.java", "a".repeat(1024 * 1024 + 1));
        Files.write(repo.resolve("Bad.java"), new byte[]{(byte) 0xff});
        git("add", ".");
        for (var scope : List.of(STAGED, WORKSPACE, FULL)) {
            var snapshot = capture(scope);
            var plan = new ReviewPlan(request(scope, true), snapshot);
            assertTrue(plan.failed());
            assertFalse(plan.empty());
            assertEquals(2, plan.count(Selection.FAILED));
            assertEquals(1, plan.count(Selection.SKIPPED));
            for (var change : snapshot.changes()) {
                assertTrue(snapshot.reader().readFile(change.path(), NEW).isEmpty());
                assertNotNull(change.reason());
            }
        }
    }
}
