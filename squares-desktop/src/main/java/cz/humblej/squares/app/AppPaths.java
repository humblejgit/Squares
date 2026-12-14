package cz.humblej.squares.app;

import java.nio.file.Path;
import java.nio.file.Paths;

public final class AppPaths {
    private AppPaths() {
    }

    /** Keep the database, logs and OIDC session in the same deployment profile. */
    public static Path dataDirectory() {
        String override = System.getProperty("squares.dataDir");
        if (override != null && !override.trim().isEmpty()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        return localAppData == null || localAppData.trim().isEmpty()
                ? Paths.get(System.getProperty("user.home"), ".squares")
                : Paths.get(localAppData, "Squares");
    }
}
