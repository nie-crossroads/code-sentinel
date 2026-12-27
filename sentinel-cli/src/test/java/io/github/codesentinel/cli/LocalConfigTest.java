package io.github.codesentinel.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalConfigTest {
    @TempDir
    Path home;

    @Test
    void locatesConfigFromMavenAndInstalledArtifacts() {
        Path expected = home.resolve("codesentinel.local.yml");
        assertEquals(expected, LocalConfig.configPath(home.resolve("sentinel-cli/target/classes")));
        assertEquals(expected, LocalConfig.configPath(home.resolve("sentinel-cli/target/codesentinel.jar")));
        assertEquals(expected, LocalConfig.configPath(home.resolve("codesentinel.jar")));
    }

    @Test
    void preservesEnvironmentOnlyUsageWithoutLocalFile() throws IOException {
        var config = LocalConfig.load(home.resolve("codesentinel.local.yml"), Map.of(
                "CODESENTINEL_BASE_URL", "https://example.invalid", "CODESENTINEL_MODEL", "mock",
                "CODESENTINEL_API_KEY", "MOCK_EXCLUDED"));
        assertEquals(new LocalConfig.Model("https://example.invalid", "mock", "CODESENTINEL_API_KEY",
                "MOCK_EXCLUDED"), config.model());
        assertNull(config.database());
    }

    @Test
    void readsLocalModelAndReservedDatabaseWithPerFieldOverrides() throws IOException {
        var file = Files.writeString(home.resolve("codesentinel.local.yml"), """
                model:
                  baseUrl: https://local.invalid
                  name: mock
                  apiKeyEnv: CODESENTINEL_TEST_KEY
                database:
                  url: jdbc:postgresql://example.invalid:5432/test
                  username: ""
                  schema: sentinel
                  passwordEnv: CODESENTINEL_DB_PASSWORD
                """);
        var config = LocalConfig.load(file, Map.of("CODESENTINEL_TEST_KEY", "MOCK_EXCLUDED",
                "CODESENTINEL_DB_PASSWORD", "MOCK_EXCLUDED"));
        assertEquals(new LocalConfig.Model("https://local.invalid", "mock", "CODESENTINEL_TEST_KEY",
                "MOCK_EXCLUDED"), config.model());
        assertEquals(new LocalConfig.Database("jdbc:postgresql://example.invalid:5432/test", "",
                "CODESENTINEL_DB_PASSWORD", "sentinel", "MOCK_EXCLUDED"), config.database());
        assertFalse(config.toString().contains("MOCK_EXCLUDED"));
        var override = LocalConfig.load(file, Map.of("CODESENTINEL_MODEL", "other"));
        assertEquals("other", override.model().name());
        assertEquals("https://local.invalid", override.model().baseUrl());
        assertEquals("https://ci.invalid", LocalConfig.load(file,
                Map.of("CODESENTINEL_BASE_URL", "https://ci.invalid")).model().baseUrl());
    }

    @Test
    void loadsInlineCredentialsWithoutLoggingOrSerializingThem() throws IOException {
        var file = Files.writeString(home.resolve("codesentinel.local.yml"), """
                model:
                  baseUrl: https://local.invalid
                  name: mock
                  apiKey: "MOCK_EXCLUDED_API"
                database:
                  url: jdbc:postgresql://example.invalid:5432/test?currentSchema=sentinel
                  username: app
                  password: "MOCK_EXCLUDED_DB: #mock"
                  schema: sentinel
                """);
        var config = LocalConfig.load(file, Map.of());
        assertEquals("MOCK_EXCLUDED_API", config.model().apiKey());
        assertEquals("MOCK_EXCLUDED_DB: #mock", config.database().password());
        assertEquals("app", config.database().username());
        assertFalse(config.toString().contains("MOCK_EXCLUDED"));
        for (String output : new String[]{new JsonMapper().writeValueAsString(config),
                new YAMLMapper().writeValueAsString(config)}) {
            assertFalse(output.contains("MOCK_EXCLUDED"));
            assertFalse(output.contains("jdbc:postgresql"));
        }
        var overridden = LocalConfig.load(file, Map.of(
                "CODESENTINEL_API_KEY", "other", "CODESENTINEL_DB_PASSWORD", "other-db"));
        assertEquals("other", overridden.model().apiKey());
        assertEquals("other-db", overridden.database().password());
    }

    @Test
    void changingEndpointDoesNotForwardStoredKey() throws IOException {
        var file = Files.writeString(home.resolve("codesentinel.local.yml"), """
                model: {baseUrl: https://local.invalid, name: mock, apiKey: MOCK_EXCLUDED}
                """);
        var redirected = LocalConfig.load(file, Map.of("CODESENTINEL_BASE_URL", "https://ci.invalid"));
        assertNull(redirected.model().apiKey());
        var ci = LocalConfig.load(file, Map.of("CODESENTINEL_BASE_URL", "https://ci.invalid",
                "CODESENTINEL_API_KEY", "ci"));
        assertEquals("ci", ci.model().apiKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "model: {name: mock, name: MOCK_EXCLUDED}",
            "model: {apiKey: MOCK_EXCLUDED, apiKey: duplicate}",
            "database: {password: MOCK_EXCLUDED, unknown: invalid}",
            "model: {apiKeyEnv: MOCK_EXCLUDED}",
            "model: [MOCK_EXCLUDED",
            "model: {}\n---\nmodel: {name: MOCK_EXCLUDED}"
    })
    void rejectsInvalidSettingsWithoutEchoingInput(String yaml) throws IOException {
        var file = Files.writeString(home.resolve("codesentinel.local.yml"), yaml);
        var failure = assertThrows(IOException.class, () -> LocalConfig.load(file, Map.of()));
        assertFalse(failure.getMessage().contains("MOCK_EXCLUDED"));
        assertNull(failure.getCause());
    }

    @Test
    void rejectsOversizedFile() throws IOException {
        var file = Files.writeString(home.resolve("codesentinel.local.yml"), "#" + " ".repeat(65536));
        assertThrows(IOException.class, () -> LocalConfig.load(file, Map.of()));
    }
}
