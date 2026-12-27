package io.github.codesentinel.cli;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** 只从工具的安装位置加载本机配置。凭据不参与日志和 JSON/YAML 输出。 */
record LocalConfig(Model model, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) Database database) {
    private static final String FILE = "codesentinel.local.yml";
    private static final int MAX_BYTES = 64 * 1024;

    record Model(String baseUrl, String name, String apiKeyEnv,
                 @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey) {
        Model {
            apiKeyEnv = variable(apiKeyEnv, "CODESENTINEL_API_KEY");
        }

        @Override
        public String toString() {
            return "Model[已隐藏]";
        }
    }

    record Database(String url, String username, String passwordEnv, String schema,
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        Database {
            passwordEnv = variable(passwordEnv, "CODESENTINEL_DB_PASSWORD");
        }

        @Override
        public String toString() {
            return "Database[已隐藏]";
        }
    }

    private static String variable(String name, String fallback) {
        if (name == null) return fallback;
        if (!name.matches("CODESENTINEL_[A-Z0-9_]+")) {
            throw new IllegalArgumentException("凭据必须引用 CODESENTINEL_ 开头的环境变量");
        }
        return name;
    }

    static LocalConfig load() throws IOException {
        try {
            var location = LocalConfig.class.getProtectionDomain().getCodeSource().getLocation();
            return load(configPath(Path.of(location.toURI()).toRealPath()), System.getenv());
        } catch (URISyntaxException e) {
            throw new IOException("无法确定本机配置位置");
        }
    }

    static Path configPath(Path location) {
        // Maven 的可执行 JAR 和 IDE 的 target/classes 共享工程根目录。独立分发时与 JAR 同目录。
        Path dir = location.getParent();
        if (dir.endsWith(Path.of("sentinel-cli", "target"))) dir = dir.getParent().getParent();
        return dir.resolve(FILE);
    }

    static LocalConfig load(Path file, Map<String, String> env) throws IOException {
        var local = Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? new LocalConfig(null, null) : read(file);
        var model = local.model == null ? new Model(null, null, null, null) : local.model;
        String base = env.getOrDefault("CODESENTINEL_BASE_URL", model.baseUrl);
        // 临时切换端点时，不能将本机文件中保存的密钥发送给其他服务。
        String localKey = Objects.equals(base, model.baseUrl) ? model.apiKey : null;
        var resolved = new Model(base, env.getOrDefault("CODESENTINEL_MODEL", model.name),
                model.apiKeyEnv, env.getOrDefault(model.apiKeyEnv, localKey));
        var db = local.database;
        if (db != null && env.containsKey(db.passwordEnv)) {
            db = new Database(db.url, db.username, db.passwordEnv, db.schema, env.get(db.passwordEnv));
        }
        return new LocalConfig(resolved, db);
    }

    private static LocalConfig read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("需要普通配置文件");
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) throw new IOException("本机配置超过 64 KiB");
            var mapper = YAMLMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .build();
            var config = mapper.readValue(data, LocalConfig.class);
            if (config == null) throw new IOException("本机配置为空");
            return config;
        } catch (JacksonException invalid) {
            // 解析器的原始错误可能包含配置原文。
            throw new IOException("本机配置格式错误");
        }
    }
}
