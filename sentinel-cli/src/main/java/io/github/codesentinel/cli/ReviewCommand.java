package io.github.codesentinel.cli;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.review.GroupPlanner;
import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.git.GitSnapshotProvider;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import io.github.codesentinel.core.model.ReviewRequest.Scope;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(name = "review", description = "冻结增量范围，默认查看工作区。用 --preview 预览，模型审查尚未接入。",
        synopsisHeading = "用法  ", optionListHeading = "%n选项%n", sortOptions = false,
        versionProvider = CodeSentinel.Version.class, exitCodeOnExecutionException = 2)
final class ReviewCommand implements Callable<Integer> {
    @Spec
    private CommandSpec spec;

    @ArgGroup(exclusive = true, multiplicity = "0..1")
    private Range range;

    static final class Range {
        @Option(names = "--staged", description = "仅审查暂存区")
        boolean staged;

        @Option(names = "--base", paramLabel = "<ref>", description = "与基准分支的共同祖先比较（P1）")
        String base;

        @Option(names = "--commit", paramLabel = "<ref>", description = "仅审查指定提交（P1）")
        String commit;
    }

    @Option(names = "--head", paramLabel = "<ref>", description = "与 --base 配合使用，默认 HEAD")
    private String head;

    @Option(names = "--preview", description = "只预览范围，不调用模型")
    private boolean preview;

    @Option(names = "--evidence", description = "只提取本地 Java 证据，清单含源码片段，不调用模型")
    private boolean evidence;

    @Option(names = "--format", paramLabel = "<formats>",
            description = "预览默认输出到终端，单独指定 json 可导出清单")
    private String format = "console,html,json";

    @Option(names = "--open", description = "生成 HTML 后打开报告")
    private boolean open;

    @Override
    public Integer call() {
        ReviewRequest request;
        try {
            request = toRequest();
        } catch (IllegalArgumentException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
        var command = spec.commandLine();
        if (request.scope() == Scope.BASE || request.scope() == Scope.COMMIT) {
            command.getErr().println("提交与分支审查尚未实现，请使用工作区或 --staged。");
            return 2;
        }
        boolean json = request.formats().equals(Set.of(Format.JSON));
        if (!json && !request.formats().contains(Format.CONSOLE)) {
            command.getErr().println("当前仅支持终端清单或 --format json，报告生成尚未实现。");
            return 2;
        }
        try {
            var snapshot = new GitSnapshotProvider(Path.of(".")).capture(request);
            var plan = new ReviewPlan(request, snapshot);
            if (evidence) {
                var analysis = new JavaCodeAnalyzer().analyze(snapshot);
                var output = new EvidenceOutput(plan, analysis, new GroupPlanner().plan(plan, analysis));
                command.getOut().print(json ? output.json() : output.console());
                if (command.getOut().checkError()) {
                    command.getErr().println("证据清单输出失败。");
                    return 2;
                }
                if (output.failed()) {
                    command.getErr().println("部分文件未能采集或分析，请查看失败原因。");
                    return 2;
                }
                return 0;
            }
            var output = new PlanOutput(plan);
            command.getOut().print(json ? output.json() : output.console());
            if (command.getOut().checkError()) {
                command.getErr().println("范围清单输出失败。");
                return 2;
            }
            if (plan.failed() || (!request.preview() && !plan.empty())) {
                command.getErr().println(output.message());
                return 2;
            }
            return 0;
        } catch (IOException e) {
            command.getErr().println("无法建立快照：" + e.getMessage());
            return 2;
        }
    }

    ReviewRequest toRequest() {
        if (evidence && (preview || open)) {
            throw new IllegalArgumentException("--evidence 不能和 --preview 或 --open 同时使用");
        }
        String base = range == null ? null : range.base;
        if (head != null && base == null) {
            throw new IllegalArgumentException("--head 必须与 --base 一起使用");
        }
        Scope scope = Scope.WORKSPACE;
        String target = null;
        if (base != null) {
            scope = Scope.BASE;
            target = head == null ? "HEAD" : head;
        } else if (range != null && range.commit != null) {
            scope = Scope.COMMIT;
            target = range.commit;
        } else if (range != null && range.staged) {
            scope = Scope.STAGED;
        }
        var formats = EnumSet.noneOf(Format.class);
        for (String value : format.split(",", -1)) {
            try {
                formats.add(Format.valueOf(value.strip().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("--format 不支持空值或未知格式，请使用 console、html、json 或 markdown");
            }
        }
        return new ReviewRequest(scope, base, target, preview, open, formats, Set.of("java", "springTransaction"),
                new ReviewRequest.Budget(4, Duration.ofSeconds(120)));
    }
}
