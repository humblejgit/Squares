package cz.humblej.squares.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.config.ConfigDataResourceNotFoundException;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DatabaseConfigurationTest {
    private static final String SECRET = UUID.randomUUID().toString().replace("-", "").repeat(2);
    private static final String LOCAL = "  local!" + UUID.randomUUID() + "  ";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4-alpine")
            .withPassword(SECRET);

    @TempDir
    Path tree;

    @AfterEach
    void credentialsStayOutOfLogs(CapturedOutput output) {
        assertFalse(output.getAll().contains(SECRET));
        assertFalse(output.getAll().contains(LOCAL.strip()));
    }

    @Test
    void configTreeStartsFlywayWithCurrentAndLegacySecret() throws Exception {
        for (String ending : new String[] {"", "\n"}) {
            writeSecret(SECRET + ending);
            try (var context = start(tree, null, true)) {
                checkPassword(context, SECRET);
                var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
                assertEquals(java.util.List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10"), jdbc.queryForList(
                        "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class));
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM account_block_history_start", Integer.class));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM account_blocks", Integer.class));
                assertEquals("MISSING", jdbc.queryForObject("SELECT expire_account(gen_random_uuid())", String.class));
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V4__create_account_blocks.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V5__account_block_transitions.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V6__create_unscored_game_submissions.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V7__installation_events.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V8__revoke_during_block.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V9__prepare_account_removal.sql")).size());
                assertEquals(1, java.util.Collections.list(getClass().getClassLoader()
                        .getResources("db/migration/V10__track_game_history_revisions.sql")).size());
                assertEquals(-1038607319, jdbc.queryForObject("""
                        SELECT checksum FROM flyway_schema_history
                        WHERE version='9' AND script='V9__prepare_account_removal.sql' AND success
                        """, Integer.class));
                assertEquals(304763215, jdbc.queryForObject("""
                        SELECT checksum FROM flyway_schema_history
                        WHERE version='8' AND script='V8__revoke_during_block.sql' AND success
                        """, Integer.class));
                assertEquals(-171586797, jdbc.queryForObject("""
                        SELECT checksum FROM flyway_schema_history
                        WHERE version='7' AND script='V7__installation_events.sql' AND success
                        """, Integer.class));
            }
        }
    }

    @Test
    void localEnvironmentPreservesWhitespace() {
        try (var context = start(null, LOCAL, false)) {
            checkPassword(context, LOCAL);
        }
    }

    @Test
    void importedSecretWinsOverLocalPlaceholder() throws Exception {
        writeSecret(SECRET);
        try (var context = start(tree, LOCAL, false)) {
            checkPassword(context, SECRET);
        }
    }

    @Test
    void rejectsMissingPassword() {
        reject(null, null);
    }

    @Test
    void rejectsBlankLocalPassword() {
        reject(null, " \t ");
    }

    @Test
    void requiredDirectoryMustExist() {
        assertThrows(ConfigDataResourceNotFoundException.class,
                () -> start(tree.resolve("absent"), null, false));
    }

    @Test
    void rejectsMissingFile() {
        reject(tree, null);
    }

    @Test
    void rejectsEmptyFile() throws Exception {
        writeSecret("");
        reject(tree, null);
    }

    @Test
    void rejectsWhitespaceFile() throws Exception {
        writeSecret(" \t \n");
        reject(tree, null);
    }

    private void writeSecret(String value) throws Exception {
        Files.writeString(tree.resolve("spring.datasource.password"), value);
    }

    private void reject(Path directory, String local) {
        var failure = assertThrows(IllegalStateException.class, () -> start(directory, local, false));
        assertTrue(failure.getMessage().startsWith("Missing or blank spring.datasource.password"));
    }

    private void checkPassword(ConfigurableApplicationContext context, String expected) {
        // Do not put expected/actual credentials into assertion diagnostics.
        assertTrue(expected.equals(context.getBean(DataSourceProperties.class).getPassword()));
        assertEquals("squares-server", context.getEnvironment().getProperty("spring.application.name"));
    }

    private ConfigurableApplicationContext start(Path directory, String local, boolean migrate) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        var variables = new java.util.HashMap<String, Object>();
        if (directory != null) {
            variables.put("SPRING_CONFIG_IMPORT", "configtree:" + directory.toString().replace('\\', '/') + "/");
        }
        if (local != null) {
            variables.put("SQUARES_DATABASE_PASSWORD", local);
        }
        sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
        sources.addFirst(new MapPropertySource("isolated", Map.of(
                "spring.config.location", "classpath:/application.yaml",
                "spring.datasource.url", POSTGRES.getJdbcUrl(),
                "spring.datasource.username", POSTGRES.getUsername(),
                "spring.flyway.enabled", migrate)));
        SpringApplication app = new SpringApplication(DatabaseTestApplication.class);
        app.setEnvironment(environment);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        app.setRegisterShutdownHook(false);
        return app.run();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(DatabaseConfiguration.class)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class DatabaseTestApplication {
    }
}
