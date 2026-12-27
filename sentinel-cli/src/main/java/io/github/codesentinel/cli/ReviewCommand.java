package io.github.codesentinel.cli;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.core.review.GroupPlanner;
import io.github.codesentinel.core.review.ReviewEngine;
import io.github.codesentinel.core.port.GroupReviewer;
import io.github.codesentinel.core.model.ReviewPlan;
import io.github.codesentinel.core.model.ReviewRequest;
import io.github.codesentinel.git.GitSnapshotProvider;
import io.github.codesentinel.core.model.ReviewRequest.Format;
import io.github.codesentinel.core.model.ReviewRequest.Scope;
import io.github.codesentinel.core.model.ReviewSnapshot.Selection;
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

@Command(name = "review", description = "审查 Java / Spring 变更，默认工作区。云端取证须显式授权。",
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
            description = "默认输出到终端，单独指定 json 可导出结果")
    private String format = "console,html,json";

    @Option(names = "--open", description = "生成 HTML 后打开报告")
    private boolean open;

    @Option(names = "--allow-cloud", description = "授权将本轮目标、相关路径、符号及源码片段发送到环境变量指定的模型")
    private boolean allowCloud;

    @Option(names = "--concurrency", description = "并发组数，默认 4")
    private int concurrency = 4;

    @Option(names = "--timeout-seconds", description = "每组超时秒数，含重试，默认 120")
    private int timeout = 120;

    @Option(names = "--max-rounds", description = "每组模型调用上限，默认 16")
    private int rounds = 16;

    @Option(names = "--max-tokens", description = "整轮累计 Token 停止阈值，默认 200000")
    private long tokens = 200_000;

    // 离线测试由测试进程注入实现。仓库内容和命令行均不能指定自定义客户端。
    GroupReviewer reviewer;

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
        if (open || !json && !request.formats().contains(Format.CONSOLE)) {
            command.getErr().println("当前仅支持终端或 --format json，HTML 和 --open 将在 P0.5 接入。");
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
            if (!preview && !plan.empty()) return review(plan, json);
            var output = new PlanOutput(plan);
            command.getOut().print(json ? output.json() : output.console());
            if (command.getOut().checkError()) {
                command.getErr().println("范围清单输出失败。");
                return 2;
            }
            if (plan.failed()) {
                command.getErr().println(output.message());
                return 2;
            }
            return 0;
        } catch (IOException e) {
            command.getErr().println("无法建立快照：" + e.getMessage());
            return 2;
        }
    }

    private int review(ReviewPlan plan, boolean json) {
        var command = spec.commandLine();
        var out = command.getOut();
        var err = command.getErr();
        String model = "offline";
        String provider = "offline";
        var selected = reviewer;
        if (selected == null && plan.count(Selection.INCLUDED) > 0) {
            String url = System.getenv("CODESENTINEL_BASE_URL");
            model = System.getenv("CODESENTINEL_MODEL");
            String key = System.getenv("CODESENTINEL_API_KEY");
            if (!allowCloud || url == null || url.isBlank() || model == null || model.isBlank() || key == null || key.isBlank()) {
                var output = new PlanOutput(plan);
                out.print(json ? output.json() : output.console());
                out.flush();
                err.println(output.message());
                return 2;
            }
            try {
                var base = java.net.URI.create(url);
                selected = ApplicationWiring.cloud(base, model, key, plan.request().budget().timeoutPerGroup());
                provider = base.getHost();
            } catch (IllegalArgumentException invalid) {
                err.println("请检查 CODESENTINEL_BASE_URL（HTTPS 基础地址）、CODESENTINEL_MODEL 与密钥。");
                return 2;
            }
            err.printf("正在审查 %s，向 %s 的 %s 发送目标和相关上下文的路径、符号及源码片段。%n",
                    PlanOutput.lower(plan.request().scope()), provider, model);
        }
        var run = new ReviewEngine(new JavaCodeAnalyzer(), selected).review(plan);
        var output = new ReviewOutput(plan, run, provider, model);
        out.print(json ? output.json() : output.console());
        if (out.checkError()) {
            err.println("审查结果输出失败。");
            return 2;
        }
        if (run.report().coverage().failed() > 0) {
            err.println("审查未完成，请检查失败原因和预算后重试。");
            return 2;
        }
        return 0;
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
                new ReviewRequest.Budget(concurrency, Duration.ofSeconds(timeout), rounds, tokens));
    }
}
