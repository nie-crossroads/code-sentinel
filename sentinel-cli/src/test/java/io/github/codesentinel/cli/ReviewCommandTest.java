package io.github.codesentinel.cli;

import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import io.github.codesentinel.core.model.ReviewRequest.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReviewCommandTest {
    private ReviewRequest parse(String... args) {
        var parsed = CodeSentinel.commandLine().parseArgs(args);
        var review = assertInstanceOf(ReviewCommand.class, parsed.subcommand().commandSpec().userObject());
        return review.toRequest();
    }

    @Test
    void createsTypedLocalRequests() {
        var defaults = parse("review");
        assertEquals(Scope.WORKSPACE, defaults.scope());
        assertEquals(Set.of(Format.CONSOLE, Format.HTML, Format.JSON), defaults.formats());
        assertFalse(defaults.preview());
        var staged = parse("review", "--staged", "--preview", "--format", "json");
        assertEquals(Scope.STAGED, staged.scope());
        assertTrue(staged.preview());
        assertEquals(Set.of(Format.JSON), staged.formats());
    }

    @Test
    void preservesRevisionArgumentsWithoutAssumingHashLength() {
        assertEquals("HEAD", parse("review", "--base", "main").head());
        var comparison = parse("review", "--base", "main", "--head", "abc123", "--format", "json,markdown");
        assertEquals(Scope.BASE, comparison.scope());
        assertEquals("main", comparison.base());
        assertEquals("abc123", comparison.head());
        assertEquals(Set.of(Format.JSON, Format.MARKDOWN), comparison.formats());
        String commit = "a".repeat(64);
        var request = parse("review", "--commit", commit);
        assertEquals(Scope.COMMIT, request.scope());
        assertEquals(commit, request.head());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            review --format=                | --format
            review --format                 | --format 缺少参数值
            review --format json --format xml | --format 只能指定一次
            review --staged --staged        | 只能指定一次
            review --format json,           | --format
            review --format html,,json      | --format
            review --base=                  | --base
            review --commit=                | --commit
            review --head= --base main      | --head
            review --head abc --commit def  | --head
            review --preview --open         | --open
            review --preview --evidence     | --evidence
            review --evidence --open        | --evidence
            review --staged --head abc      | --base
            review --unknown                | 无法识别
            review --concurrency 0          | 并发数
            review --concurrency 33         | 并发数
            review --timeout-seconds -1     | 超时
            review --max-rounds 0           | 轮数
            review --max-tokens 0           | Token
            review --commit abc             | 尚未实现
            review --base main              | 尚未实现
            review --fail-on critical       | --fail-on
            review --format markdown        | 只支持
            review --preview --format html  | 只支持
            report unknown                  | 无法识别
            scan --path src                 | 尚未实现
            init                            | 尚未实现
            """)
    void rejectsInvalidOrUnavailableOperations(String args, String expected) {
        var out = new StringWriter();
        var err = new StringWriter();
        int code = CodeSentinel.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err))
                .execute(args.split(" "));
        assertEquals(2, code);
        assertEquals("", out.toString());
        assertTrue(err.toString().contains(expected), err.toString());
    }
}
