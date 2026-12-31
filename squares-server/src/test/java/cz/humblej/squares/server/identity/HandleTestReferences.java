package cz.humblej.squares.server.identity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

// Independent Python hmac.digest vectors for synthetic bytes 0..31 and 32..63.
final class HandleTestReferences {
    static final String ONE = "1:zBPldkTSRolm2ZOuFvmAXXg14Dma7+EfAN344Dz/mFI=";
    static final String TWO = "2:1eSrD/AFscW+Yubdxjr37+uyVQrLAyX5n2yvm+jdzkk=";
    static final String BOTH = ONE + "," + TWO;

    static String file(Path directory, String text) throws IOException {
        return Files.writeString(Files.createTempFile(directory, "checks-", ".txt"), text).toString();
    }
}
