package cz.humblej.squares.app;

import cz.humblej.identity.client.AuthenticationException;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class DiagnosticsTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @After
    public void stopLogging() {
        Diagnostics.close();
    }

    @Test
    public void recordsCategoriesWithoutExceptionDetailsOrServerProblemCodes() throws Exception {
        Path directory = temp.newFolder("logs").toPath();
        Diagnostics.start(directory);
        Diagnostics.start(directory);
        Diagnostics.failure(Diagnostics.Event.SYNC_REQUEST,
                new AuthenticationException("secret-token", new IOException("secret-url"),
                        false, 503, "secret-code"));
        Diagnostics.failure(Diagnostics.Event.ACCOUNT,
                new AuthenticationException("secret-password", null, true));
        Diagnostics.failure(Diagnostics.Event.SYNC_REQUEST,
                new AuthenticationException("secret", new IOException("secret")));
        Diagnostics.failure(Diagnostics.Event.DATABASE_SAVE);
        Diagnostics.close();
        String log = new String(Files.readAllBytes(directory.resolve("squares-0.log")),
                StandardCharsets.UTF_8);
        assertTrue(log.contains("START version=" + BuildInfo.buildId()));
        assertEquals(log.indexOf("START"), log.lastIndexOf("START"));
        assertTrue(log.contains("SYNC_REQUEST kind=HTTP status=503"));
        assertTrue(log.contains("ACCOUNT kind=AUTH"));
        assertTrue(log.contains("SYNC_REQUEST kind=IO"));
        assertTrue(log.contains("DATABASE_SAVE"));
        assertFalse(log.contains("secret"));
    }

    @Test
    public void unavailableDirectoryDoesNotBreakStartupOrLaterLogging() throws Exception {
        Diagnostics.start(temp.newFile("blocked").toPath());
        Diagnostics.failure(Diagnostics.Event.DATABASE_OPEN);
        Path directory = temp.newFolder("working").toPath();
        Diagnostics.start(directory);
        assertTrue(Files.size(directory.resolve("squares-0.log")) > 0);
    }

    @Test
    public void rotatesAtOneMiBAndDropsOldestFile() throws Exception {
        Path directory = temp.newFolder("rotation").toPath();
        for (int i = 0; i < 3; i++) {
            Files.write(directory.resolve("squares-" + i + ".log"), new byte[1024 * 1024]);
        }
        Diagnostics.start(directory);
        Diagnostics.failure(Diagnostics.Event.SYNC_STORAGE);
        Diagnostics.close();
        assertTrue(Files.size(directory.resolve("squares-0.log")) < 1024);
        assertTrue(Files.size(directory.resolve("squares-1.log")) >= 1024 * 1024);
        assertFalse(Files.exists(directory.resolve("squares-3.log")));
    }
}
