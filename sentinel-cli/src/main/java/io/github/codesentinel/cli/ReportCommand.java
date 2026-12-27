package io.github.codesentinel.cli;

import io.github.codesentinel.git.GitSnapshotProvider;
import io.github.codesentinel.report.ConsoleWriter;
import io.github.codesentinel.report.ReportStore;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Path;

@Command(name = "report", description = "离线查看已保存的审查报告", synopsisHeading = "用法  ",
        commandListHeading = "%n命令%n", versionProvider = CodeSentinel.Version.class)
final class ReportCommand implements Runnable {
    @Spec private CommandSpec spec;

    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    private ReportStore store() throws IOException {
        return new ReportStore(GitSnapshotProvider.repositoryRoot(Path.of(".")));
    }

    @Command(name = "list", description = "按时间倒序列出历史报告", synopsisHeading = "用法  ",
            versionProvider = CodeSentinel.Version.class)
    int list() {
        var out = spec.commandLine().getOut();
        try {
            var entries = store().list();
            if (entries.isEmpty()) out.println("尚无已保存的报告。");
            for (var e : entries) {
                var risk = e.risks();
                out.printf("%s  %s  %s  %s / %s  高 %d 中 %d 低 %d  %s%s%n", e.createdAt(), e.runId(),
                        ConsoleWriter.display(e.scope()), ConsoleWriter.display(e.status()), ConsoleWriter.display(e.recommendation()),
                        risk.high(), risk.medium(), risk.low(), e.html() ? "HTML " : "", e.json() ? "JSON" : "");
            }
            return out.checkError() ? 2 : 0;
        } catch (IOException failure) {
            spec.commandLine().getErr().println("读取报告历史失败。" + ConsoleWriter.display(failure.getMessage()));
            return 2;
        }
    }

    @Command(name = "open", description = "打开最近一次已保存的 HTML，不回退到旧报告", synopsisHeading = "用法  ",
            versionProvider = CodeSentinel.Version.class)
    int open() {
        try {
            Path html = store().latestHtml();
            spec.commandLine().getOut().println(ConsoleWriter.display(html.toString()));
            browse(html);
            return 0;
        } catch (IOException failure) {
            spec.commandLine().getErr().println("无法打开报告。" + ConsoleWriter.display(failure.getMessage()));
            return 2;
        }
    }

    static void browse(Path file) throws IOException {
        try {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                throw new UnsupportedOperationException();
            }
            Desktop.getDesktop().browse(file.toUri());
        } catch (IOException | UnsupportedOperationException | SecurityException failure) {
            throw new IOException("请使用浏览器手动打开 " + file);
        }
    }
}
