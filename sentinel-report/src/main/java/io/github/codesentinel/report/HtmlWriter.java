package io.github.codesentinel.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class HtmlWriter {
    private static final String MARKER = "@@DATA@@";
    private final String template;

    public HtmlWriter() throws IOException {
        try (var in = HtmlWriter.class.getResourceAsStream("/templates/review.html")) {
            if (in == null) throw new IOException("缺少报告模板");
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public String render(String json) {
        // script 的结束标签在 JSON 字符串内依然有效，必须在嵌入之前消除。
        return template.replace(MARKER, json.replace("&", "\\u0026").replace("<", "\\u003c").replace(">", "\\u003e"));
    }

    /** 历史文件来自不受信任的仓库。只允许本版本固定模板，且数据段不能逃离 JSON 容器。 */
    String extract(String html) throws IOException {
        int begin = template.indexOf(MARKER);
        int end = html.length() - (template.length() - begin - MARKER.length());
        if (end <= begin) throw new IOException("报告内容不完整");
        String data = html.substring(begin, end);
        if (!html.equals(render(data))) throw new IOException("报告模板不兼容或文件已被修改");
        return data;
    }
}
