package cz.humblej.squares.app;

import cz.humblej.squares.ui.Messages;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.net.URISyntaxException;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;

public final class BuildInfo {
    private static final String BUILD_ID = readVersion();
    private static final String BUILD_TIME = resolveBuildTime();

    private BuildInfo() {
    }

    public static String displayText() {
        return Messages.BUILD_INFO_PREFIX + BUILD_ID + " (" + Messages.BUILD_FILE_TIME_PREFIX + BUILD_TIME + ")";
    }

    public static String buildId() {
        return BUILD_ID;
    }

    private static String readVersion() {
        InputStream resource = BuildInfo.class.getResourceAsStream("/squares-version.txt");
        if (resource == null) {
            throw new IllegalStateException("Missing squares-version.txt. Run Maven process-resources.");
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource, StandardCharsets.UTF_8))) {
            String version = reader.readLine();
            if (version == null || !version.matches("[0-9]+[.][0-9]+[.][0-9]+(?:[-+][0-9A-Za-z.-]+)?")) {
                throw new IllegalStateException("Invalid Squares version. Rebuild with Maven.");
            }
            return version;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read Squares version", failure);
        }
    }

    private static String resolveBuildTime() {
        try {
            URL location = SquaresApp.class.getProtectionDomain().getCodeSource().getLocation();
            File file = new File(location.toURI());
            long lastModified = file.lastModified();

            if (lastModified > 0L) {
                return new SimpleDateFormat("dd.MM.yyyy HH:mm").format(new Date(lastModified));
            }
        } catch (SecurityException | URISyntaxException exception) {
            // Build time is informational only.
        }

        return Messages.BUILD_INFO_UNKNOWN;
    }
}
