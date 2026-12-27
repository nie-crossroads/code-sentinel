package io.github.codesentinel.report;

import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.codesentinel.report.JsonWriter.MAPPER;

/** A08 使用固定的退款案例，不向正式 CLI 提供伪造审查结果的开关。 */
public final class OrderExample {
    static ReportDocument sample() throws Exception {
        try (var in = OrderExample.class.getResourceAsStream("/order-v1.json")) {
            return MAPPER.readValue(in, ReportDocument.class);
        }
    }

    public static void main(String[] args) throws Exception {
        var directory = Files.createDirectories(Path.of(args[0]));
        var report = sample();
        var json = new JsonWriter().render(report);
        Files.writeString(directory.resolve("order.json"), json);
        Files.writeString(directory.resolve("order.html"), new HtmlWriter().render(json));
        Files.writeString(directory.resolve("order.log"), new ConsoleWriter().render(report));
    }
}
