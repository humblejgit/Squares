package cz.humblej.identity.client;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class LoginAttemptTest {
    @Test public void timeoutWinsBeforeClick() throws Exception {
        LoginAttempt attempt = new LoginAttempt();
        attempt.browserOpened();
        assertTrue(attempt.timedOut(0));
        assertFalse(attempt.cancel());
        assertFalse(attempt.finish());
    }

    @Test public void cancelWinsBeforeTimeout() throws Exception {
        AtomicInteger notifications = new AtomicInteger();
        LoginAttempt attempt = new LoginAttempt(() -> {}, notifications::incrementAndGet);
        assertFalse(attempt.cancel());
        attempt.browserOpened();
        CountDownLatch barrier = new CountDownLatch(1);
        FutureTask<Boolean> timer = new FutureTask<>(() -> {
            barrier.await(3, TimeUnit.SECONDS);
            try {
                attempt.timedOut(0);
                return false;
            } catch (LoginAttempt.Cancelled expected) {
                return true;
            }
        });
        new Thread(timer).start();
        assertTrue(attempt.cancel());
        barrier.countDown();
        assertTrue(timer.get(4, TimeUnit.SECONDS));
        assertFalse(attempt.cancel());
        assertEquals(1, notifications.get());
    }

    @Test public void cancelledProviderCannotSaveEvenIfItReturnsTokens() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        TokenStore store = new TokenStore() {
            public TokenSet load() { return null; }
            public void save(TokenSet tokens) { writes.incrementAndGet(); }
            public void clear() { writes.incrementAndGet(); }
        };
        OidcTokenClient provider = new OidcTokenClient() {
            public TokenSet login() { throw new AssertionError(); }
            public TokenSet login(LoginAttempt attempt) {
                attempt.browserOpened();
                assertTrue(attempt.cancel());
                return new TokenSet("synthetic", null, null, java.time.Instant.now().plusSeconds(300));
            }
            public TokenSet refresh(TokenSet current) { throw new AssertionError(); }
            public void revoke(TokenSet tokens) { throw new AssertionError(); }
        };
        AuthenticatedSession session = new AuthenticatedSession(null, provider, store, null, null,
                java.time.Clock.systemUTC());
        try {
            session.login(new LoginAttempt());
            fail();
        } catch (LoginAttempt.Cancelled expected) {
            assertFalse(session.hasSession());
            assertEquals(0, writes.get());
        }
    }

    @Test public void earlyResponseNeverOffersCancellation() {
        LoginAttempt attempt = new LoginAttempt(() -> fail(), () -> {});
        assertTrue(attempt.finish());
        attempt.browserOpened();
        assertFalse(attempt.cancel());
    }
}
