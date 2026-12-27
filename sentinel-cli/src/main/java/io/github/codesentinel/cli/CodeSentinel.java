package io.github.codesentinel.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Set;

@Command(name = "codesentinel", subcommands = { ReviewCommand.class, ReportCommand.class },
        header = "码哨 CodeSentinel · Java / Spring 只读代码审查",
        synopsisHeading = "用法  ", optionListHeading = "%n选项%n", commandListHeading = "%n命令%n",
        footer = "%n运行 codesentinel review --help 查看范围与输出选项。",
        versionProvider = CodeSentinel.Version.class, exitCodeOnExecutionException = 2)
public final class CodeSentinel implements Runnable {
    @Spec
    private CommandSpec spec;

    @Option(names = {"-h", "--help"}, usageHelp = true, scope = CommandLine.ScopeType.INHERIT,
            description = "显示帮助")
    private boolean help;

    @Option(names = {"-V", "--version"}, versionHelp = true, scope = CommandLine.ScopeType.INHERIT,
            description = "显示版本")
    private boolean version;

    public static void main(String[] args) {
        var command = commandLine();
        if (System.console() == null) {
            command.setOut(new PrintWriter(System.out, true, StandardCharsets.UTF_8));
            command.setErr(new PrintWriter(System.err, true, StandardCharsets.UTF_8));
        }
        System.exit(command.execute(args));
    }

    static CommandLine commandLine() {
        return new CommandLine(new CodeSentinel())
                .setExpandAtFiles(false)
                .setParameterExceptionHandler((error, args) -> {
                    var command = error.getCommandLine();
                    String message = switch (error) {
                        case CommandLine.MutuallyExclusiveArgsException conflict ->
                                "--staged、--full、--base、--commit 互斥，请只选择一种范围";
                        case CommandLine.MissingParameterException missing when !missing.getMissing().isEmpty()
                                && missing.getMissing().getFirst() instanceof OptionSpec option ->
                                option.longestName() + " 缺少参数值";
                        case CommandLine.OverwrittenOptionException duplicate
                                when duplicate.getOverwritten() instanceof OptionSpec option ->
                                option.longestName() + " 只能指定一次";
                        case CommandLine.MaxValuesExceededException duplicate ->
                                "--staged、--full、--base、--commit 只能指定一次";
                        case CommandLine.UnmatchedArgumentException unknown when args.length > 0
                                && Set.of("scan", "init").contains(args[0]) ->
                                args[0] + " 命令尚未实现";
                        case CommandLine.UnmatchedArgumentException unknown -> "无法识别命令或选项";
                        default -> error.getMessage();
                    };
                    command.getErr().println("参数错误：" + message);
                    command.getErr().println("请运行 " + command.getCommandSpec().qualifiedName() + " --help 查看用法。");
                    return 2;
                });
    }

    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    static final class Version implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            String version = CodeSentinel.class.getPackage().getImplementationVersion();
            return new String[]{"CodeSentinel " + (version == null ? "开发版（未打包）" : version)};
        }
    }
}
