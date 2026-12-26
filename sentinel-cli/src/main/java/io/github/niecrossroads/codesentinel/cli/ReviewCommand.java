package io.github.niecrossroads.codesentinel.cli;

import io.github.niecrossroads.codesentinel.core.model.ReviewRequest;
import io.github.niecrossroads.codesentinel.core.model.ReviewRequest.Format;
import io.github.niecrossroads.codesentinel.core.model.ReviewRequest.Scope;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(name = "review", description = "校验增量审查参数，默认范围为工作区。P0.1 尚未实现审查和预览。",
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

    @Option(names = "--format", paramLabel = "<formats>",
            description = "逗号分隔，默认 console,html,json，另预留 markdown（P1）")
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
        String action = request.preview() ? "范围预览" : "代码审查";
        spec.commandLine().getErr().println(action + "尚未实现。P0.1 仅校验参数，未读取仓库或生成报告。");
        return 2;
    }

    ReviewRequest toRequest() {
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
