package cz.humblej.identity.server;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AccountAccessTest {
    @Test
    void onlyAnExpiredBlockedAccountCanResume() {
        AccountRecord blocked = new AccountRecord(UUID.randomUUID(), "BLOCKED", Instant.EPOCH);
        AccountRecord deleted = new AccountRecord(UUID.randomUUID(), "DELETED", Instant.EPOCH);
        AccountRecord active = new AccountRecord(UUID.randomUUID(), "ACTIVE", Instant.EPOCH);
        assertEquals(true, IdentityService.checkDecision(blocked, "EXPIRED"));
        assertEquals(false, IdentityService.checkDecision(active, "ACTIVE"));
        assertEquals("account-deleted", assertThrows(AccountAccessException.class,
                () -> IdentityService.checkDecision(deleted, "EXPIRED")).code());
        assertEquals("account-blocked", assertThrows(AccountAccessException.class,
                () -> IdentityService.checkDecision(blocked, "ACTIVE")).code());
        for (String invalid : new String[]{null, "INCONSISTENT", "UNKNOWN", "EXPIRED"}) {
            assertEquals("forbidden", assertThrows(AccountAccessException.class,
                    () -> IdentityService.checkDecision(active, invalid)).code());
        }
    }

    @Test
    void unknownStatusAndMissingRowCannotAuthorizeOrSignalDeletion() {
        AccountRecord unknown = new AccountRecord(UUID.randomUUID(), "UNKNOWN", Instant.EPOCH);
        assertEquals("forbidden", assertThrows(AccountAccessException.class,
                () -> IdentityService.requireActive(unknown)).code());
        assertEquals("forbidden", assertThrows(AccountAccessException.class,
                () -> IdentityService.requireActive(null)).code());
    }
}
