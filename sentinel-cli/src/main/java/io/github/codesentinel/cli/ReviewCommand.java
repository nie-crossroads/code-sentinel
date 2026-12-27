package io.github.codesentinel.cli;

import io.github.codesentinel.analysis.JavaCodeAnalyzer;
import io.github.codesentinel.agent.SpringAiGroupReviewer;
import io.github.codesentinel.core.model.ReviewReport;
import io.github.codesentinel.core.model.ReviewRun;
import io.github.codesentinel.report.*;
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
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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

        @Option(names = "--full", description = "审查 Git 工作区全部 Java 文件，包含未改动的文件，按空树比较")
        boolean full;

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
            description = "默认 console,html,json。单独指定 json 时标准输出只含 JSON")
    private String format;

    @Option(names = "--fail-on", description = "达到此风险级别时退出 1，可选 none、high、medium、low")
    private String failOn;

    @Option(names = "--open", description = "生成 HTML 后打开报告")
    private boolean open;

    @Option(names = "--allow-cloud", description = "授权向本机配置的模型发送目标源码、相关路径和上下文，全量模式包含完整 Java 源码")
    private boolean allowCloud;

    @Option(names = "--resume", description = "恢复相同工作区、快照、模型和配置的全量审查，仍需 --allow-cloud")
    private boolean resume;

    @Option(names = "--no-checkpoint", description = "全量审查不读写本机断点")
    private boolean noCheckpoint;

    @Option(names = "--mapper-xml", description = "全量本地关联 Mapper XML。配合 --allow-cloud 将发送 SQL 结构摘要")
    private boolean mapperXml;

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
        if (request.formats().contains(Format.MARKDOWN) || (preview || evidence) && format != null
                && !json && !request.formats().equals(Set.of(Format.CONSOLE))) {
            command.getErr().println("预览和证据清单只支持 console 或 json，正式审查另支持 html。");
            return 2;
        }
        long start = System.nanoTime();
        try {
            var local = new GitSnapshotProvider(Path.of("."), mapperXml).captureLocal(request, !preview && !evidence);
            var snapshot = local.snapshot();
            if (!preview && !evidence) {
                ReportOptions options;
                try {
                    options = ReportOptions.resolve(local.settings(), format, open, failOn, System.getenv("CI") != null);
                } catch (IllegalArgumentException invalid) {
                    command.getErr().println("配置错误：" + invalid.getMessage());
                    return 2;
                }
                request = new ReviewRequest(request.scope(), null, null, false, options.open(), options.formats(),
                        request.rules(), request.budget());
                return review(new ReviewPlan(request, snapshot), local, options.threshold(), start);
            }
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
            if (plan.failed()) {
                command.getErr().println(output.message());
                return 2;
            }
            return 0;
        } catch (IOException e) {
            String reason = "无法建立快照：" + PlanOutput.display(e.getMessage());
            command.getErr().println(reason);
            if (json && !preview && !evidence) {
                var report = new ReviewReport(UUID.randomUUID().toString(), request, null, reason, List.of(), List.of(), 0L);
                var run = new ReviewRun(report, new ReviewRun.Usage(0,0,0,0,0,0,0,null), List.of());
                command.getOut().println(new JsonWriter().render(ReportDocument.from(run, null,
                        metadata(request, "未知", "未知", "offline", "offline", start), ReviewReport.FailOn.NONE)));
            }
            return 2;
        }
    }

    private ReportDocument.Metadata metadata(ReviewRequest request, String project, String branch, String provider, String model, long start) {
        String version = request.scope() == Scope.FULL ? SpringAiGroupReviewer.FULL_PROMPT_VERSION : SpringAiGroupReviewer.PROMPT_VERSION;
        return new ReportDocument.Metadata(project, branch, provider, model, version,
                JavaCodeAnalyzer.RULES_VERSION, "JavaParser 3.28.2", reviewer != null, Instant.now(), (System.nanoTime() - start) / 1_000_000);
    }

    private int review(ReviewPlan plan, GitSnapshotProvider.Local local, ReviewReport.FailOn threshold, long start) {
        var formats = plan.request().formats();
        boolean json = formats.equals(Set.of(Format.JSON));
        var command = spec.commandLine();
        var err = command.getErr();
        String model = "offline";
        String provider = "offline";
        String endpoint = "offline";
        var selected = reviewer;
        if (selected == null && plan.count(Selection.INCLUDED) > 0) {
            if (!allowCloud) return unavailable(plan, json, null);
            LocalConfig.Model config;
            try {
                config = LocalConfig.load().model();
            } catch (IOException invalid) {
                return unavailable(plan, json, "无法读取 codesentinel.local.yml，请检查文件权限、YAML 格式和配置字段。");
            }
            model = config.name();
            if (config.baseUrl() == null || config.baseUrl().isBlank() || model == null || model.isBlank()) {
                return unavailable(plan, json, "请在 codesentinel.local.yml 设置 model.baseUrl 和 model.name，"
                        + "或设置 CODESENTINEL_BASE_URL 和 CODESENTINEL_MODEL。");
            }
            String key = config.apiKey();
            if (key == null || key.isBlank()) {
                return unavailable(plan, json, "未提供模型密钥，请检查本机 model.apiKey 或密钥环境变量（默认 CODESENTINEL_API_KEY）。"
                        + "通过环境变量切换模型地址时需同时提供密钥。");
            }
            try {
                var base = java.net.URI.create(config.baseUrl());
                selected = ApplicationWiring.cloud(base, model, key, plan.request().budget().timeoutPerGroup());
                provider = base.getHost();
                endpoint = base.toString();
            } catch (IllegalArgumentException invalid) {
                return unavailable(plan, json, "请检查模型的 HTTPS 基础地址、模型名和密钥配置。");
            }
            err.printf("正在审查 %s，向 %s 的 %s 发送%s。%n", PlanOutput.lower(plan.request().scope()), provider, model,
                    mapperXml ? "全部纳入的 Java 源码及 Mapper SQL 结构摘要" :
                    plan.request().scope() == Scope.FULL ? "全部纳入的 Java 源码和相关上下文" : "目标和相关上下文的路径、符号及源码片段");
        }
        boolean record = !noCheckpoint && plan.request().scope() == Scope.FULL && plan.count(Selection.INCLUDED) > 0;
        if (resume && !record) return unavailable(plan, json, "当前无可恢复的全量目标。");
        var info = metadata(plan.request(), "", local.branch(), provider, model, start);
        try (var store = record ? new CheckpointStore(Path.of(System.getProperty("user.home")), local.root(),
                CheckpointStore.identity(plan, info, endpoint, local.settings(), mapperXml), resume) : null) {
            var run = new ReviewEngine(new JavaCodeAnalyzer(), selected).review(plan, store);
            int code = deliver(plan, local, threshold, start, provider, model, run);
            if ("断点写入失败".equals(run.usage().stopReason())) {
                err.println("断点写入失败，已停止新请求。上一次有效断点可能滞后，请先核对报告和剩余预算。");
                return 2;
            }
            if (store != null && code != 2) store.clear();
            if (store != null && code == 2) err.println("已保留本机断点。使用相同参数追加 --resume 可续扫，累计用量沿用原预算。");
            return code;
        } catch (IllegalArgumentException invalid) {
            if (!resume) throw invalid;
            return unavailable(plan, json, "断点无效或快照、模型、审查配置已变化，请去掉 --resume 重新审查。");
        } catch (IOException | java.io.UncheckedIOException | SecurityException failure) {
            err.println("断点读写失败，请检查用户目录权限、可用空间或并发任务。新任务可用 --no-checkpoint 禁用断点。");
            return 2;
        }
    }

    private int deliver(ReviewPlan plan, GitSnapshotProvider.Local local, ReviewReport.FailOn threshold, long start,
                        String provider, String model, ReviewRun run) {
        var formats = plan.request().formats();
        boolean json = formats.equals(Set.of(Format.JSON));
        var out = spec.commandLine().getOut();
        var err = spec.commandLine().getErr();
        var document = ReportDocument.from(run, plan.snapshot(), metadata(plan.request(), java.util.Objects.toString(local.root().getFileName(), "/"),
                local.branch(), provider, model, start), threshold);
        if (json) out.println(new JsonWriter().render(document));
        if (formats.contains(Format.CONSOLE)) out.print(new ConsoleWriter().render(document));
        if (formats.contains(Format.JSON) || formats.contains(Format.HTML)) {
            boolean saved = false;
            try {
                var store = new ReportStore(local.root());
                var directory = store.save(document, formats);
                saved = true;
                if (!json) {
                    if (formats.contains(Format.HTML)) out.println("HTML  " + PlanOutput.display(directory.resolve("report.html").toString()));
                    if (formats.contains(Format.JSON)) out.println("JSON  " + PlanOutput.display(directory.resolve("report.json").toString()));
                }
                if (plan.request().open()) ReportCommand.browse(store.html(directory));
            } catch (IOException | SecurityException failure) {
                out.flush();
                err.println((saved ? "报告已保存，无法打开。" : "本次报告写入失败，请检查 .codesentinel 目录与写入权限。")
                        + PlanOutput.display(String.valueOf(failure.getMessage())));
                return 2;
            }
        }
        if (out.checkError()) {
            err.println("审查结果输出失败。");
            return 2;
        }
        if (run.report().coverage().failed() > 0) {
            err.println("审查未完成，请检查失败原因和预算后重试。");
            return 2;
        }
        return run.report().exitCode(threshold);
    }

    private int unavailable(ReviewPlan plan, boolean json, String reason) {
        var output = new PlanOutput(plan, reason);
        var command = spec.commandLine();
        command.getOut().print(json ? output.json() : output.console());
        command.getOut().flush();
        command.getErr().println(output.message());
        return 2;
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
        } else if (range != null && range.full) {
            scope = Scope.FULL;
        }
        if (mapperXml && scope != Scope.FULL) throw new IllegalArgumentException("--mapper-xml 仅支持 --full");
        if ((resume || noCheckpoint) && (scope != Scope.FULL || evidence || preview || resume && noCheckpoint)) {
            throw new IllegalArgumentException("--resume 和 --no-checkpoint 互斥，仅用于 --full 正式审查");
        }
        if (resume && !allowCloud) throw new IllegalArgumentException("--resume 仍需显式指定 --allow-cloud");
        if (failOn != null) ReportOptions.threshold(failOn);
        var formats = ReportOptions.formats(format == null ? "console,html,json" : format);
        return new ReviewRequest(scope, base, target, preview, open, formats, Set.of("java", "springTransaction"),
                new ReviewRequest.Budget(concurrency, Duration.ofSeconds(timeout), rounds, tokens));
    }
}
