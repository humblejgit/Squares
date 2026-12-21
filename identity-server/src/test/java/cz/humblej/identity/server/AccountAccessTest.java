package cz.humblej.identity.server;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AccountAccessTest {
    @Test
    void unknownStatusAndMissingRowCannotAuthorizeOrSignalDeletion() {
        AccountRecord unknown = new AccountRecord(UUID.randomUUID(), "UNKNOWN", Instant.EPOCH);
        assertEquals("forbidden", assertThrows(AccountAccessException.class,
                () -> IdentityService.requireActive(unknown)).code());
        assertEquals("forbidden", assertThrows(AccountAccessException.class,
                () -> IdentityService.requireActive(null)).code());
    }
}
