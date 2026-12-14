package cz.humblej.squares.app;

import cz.humblej.identity.client.AuthenticationException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Only fixed event names and trusted metadata may enter the desktop log. */
public final class Diagnostics {
    public enum Event {
        DATABASE_OPEN, DATABASE_SAVE, SYNC_STORAGE, SYNC_DECODE,
        ACCOUNT, SYNC_REQUEST, SUBMISSION_REJECTED
    }

    private static final Logger LOG = Logger.getAnonymousLogger();

    static {
        LOG.setUseParentHandlers(false);
    }

    private Diagnostics() {
    }

    static synchronized void start(Path directory) {
        if (LOG.getHandlers().length != 0) {
            return;
        }
        try {
            Files.createDirectories(directory);
            String base = directory.toAbsolutePath().toString().replace("%", "%%");
            FileHandler file = new FileHandler(base + "/squares-%g.log", 1024 * 1024, 3, true);
            file.setFormatter(new Formatter() {
                @Override
                public String format(LogRecord record) {
                    return Instant.ofEpochMilli(record.getMillis()) + " "
                            + record.getMessage() + System.lineSeparator();
                }
            });
            LOG.addHandler(file);
            LOG.info("START version=" + BuildInfo.buildId());
        } catch (IOException | SecurityException unavailable) {
            // Diagnostics must not prevent offline play.
            System.err.println("Squares: diagnostic log unavailable.");
        }
    }

    static synchronized void close() {
        for (Handler handler : LOG.getHandlers()) {
            LOG.removeHandler(handler);
            handler.close();
        }
    }

    public static void failure(Event event) {
        LOG.warning(event.name());
    }

    public static void failure(Event event, AuthenticationException failure) {
        int status = failure.httpStatus();
        String kind;
        if (failure.sessionExpired() || status == 401 || status == 403) {
            kind = "AUTH";
        } else if (status > 0) {
            kind = "HTTP";
        } else if (failure.getCause() instanceof IOException) {
            kind = "IO";
        } else {
            kind = "CLIENT";
        }
        LOG.warning(event.name() + " kind=" + kind + (status > 0 ? " status=" + status : ""));
    }
}
