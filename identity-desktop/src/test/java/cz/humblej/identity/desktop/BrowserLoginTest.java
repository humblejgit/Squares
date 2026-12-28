package cz.humblej.identity.desktop;

import com.sun.net.httpserver.HttpServer;
import cz.humblej.identity.client.*;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class BrowserLoginTest {
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final BlockingQueue<URI> opened = new LinkedBlockingQueue<>();
    private final AtomicInteger exchanges = new AtomicInteger();
    private final CountDownLatch exchange = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final BlockingQueue<ExecutorService> callbacks = new LinkedBlockingQueue<>();
    private HttpServer provider;
    private OidcConfiguration config;

    @Before public void start() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + provider.getAddress().getPort();
        config = new OidcConfiguration(URI.create(url), URI.create(url), "synthetic");
        provider.createContext("/", request -> {
            boolean token = request.getRequestURI().getPath().equals("/token");
            if (token) {
                exchanges.incrementAndGet();
                exchange.countDown();
                await(release);
            }
            String json = token ? "{\"access_token\":\"synthetic\",\"expires_in\":600}"
                    : "{\"issuer\":\"" + url + "\",\"authorization_endpoint\":\"" + url
                    + "/authorize\",\"token_endpoint\":\"" + url + "/token\"}";
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            request.sendResponseHeaders(200, body.length);
            request.getResponseBody().write(body);
            request.close();
        });
        provider.start();
    }

    @After public void stop() throws Exception {
        release.countDown();
        workers.shutdownNow();
        provider.stop(0);
        assertTrue(workers.awaitTermination(6, TimeUnit.SECONDS));
        for (ExecutorService executor : callbacks) {
            assertTrue(executor.isShutdown());
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private OidcClient client(long millis, Runnable handler, boolean fail) {
        return new OidcClient(config, Clock.systemUTC(), uri -> {
            opened.add(uri);
            if (fail) throw new AuthenticationException("Browser unavailable");
        }, millis, handler, callbacks::add);
    }

    private URI browser() throws Exception {
        URI uri = opened.poll(6, TimeUnit.SECONDS);
        assertNotNull(uri);
        assertEquals("S256", field(uri, "code_challenge_method"));
        assertFalse(field(uri, "nonce").isEmpty());
        return uri;
    }

    private String field(URI uri, String name) throws Exception {
        for (String part : uri.getRawQuery().split("&")) {
            if (part.startsWith(name + "=")) return URLDecoder.decode(part.substring(name.length() + 1), "UTF-8");
        }
        throw new AssertionError(name);
    }

    private void callback(URI uri, String result, boolean valid) throws Exception {
        URL route = new URL(field(uri, "redirect_uri") + "?state="
                + (valid ? field(uri, "state") : "foreign") + "&" + result);
        HttpURLConnection connection = (HttpURLConnection) route.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(4000);
        try {
            assertEquals(200, connection.getResponseCode());
        } finally {
            connection.disconnect();
        }
    }

    private void closed(URI uri) throws Exception {
        URI route = URI.create(field(uri, "redirect_uri"));
        assertEquals("127.0.0.1", route.getHost());
        // On Windows JDK 8, stop(0) closes the channel and wakes the selector but
        // does not join the dispatcher. A queued handshake must never serve HTTP.
        InetSocketAddress address = new InetSocketAddress(route.getHost(), route.getPort());
        try (Socket socket = new Socket()) {
            socket.connect(address, 4500);
            if (!System.getProperty("java.specification.version").equals("1.8")) {
                fail("Listener still active after dispatcher shutdown");
            }
            socket.setSoTimeout(2000);
            try {
                socket.getOutputStream().write(("GET /oauth/callback HTTP/1.0\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                assertEquals("Retired callback served a request", -1, socket.getInputStream().read());
            } catch (SocketException reset) {
                // A reset is also a closed connection.
            }
        } catch (ConnectException refused) {
            return;
        }
        try (Socket retry = new Socket()) {
            retry.connect(address, 4500);
            fail("Listener still active");
        } catch (ConnectException refused) {
            // Require explicit refusal, never a timeout.
        }
    }

    private AuthenticationException failure(Future<TokenSet> future) throws Exception {
        try {
            future.get(6, TimeUnit.SECONDS);
            throw new AssertionError();
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof AuthenticationException);
            return (AuthenticationException) e.getCause();
        }
    }

    @Test public void cancellationWinsOverRunningHandlerAndNextAttemptSucceeds() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        OidcClient first = client(15000, () -> {
            inside.countDown();
            try {
                resume.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                await(resume);
            }
        }, false);
        LoginAttempt old = new LoginAttempt();
        Future<TokenSet> initial = workers.submit(() -> first.login(old));
        URI uri = browser();
        callback(uri, "code=ignored", false);
        assertTrue(old.isWaiting());
        Future<?> handler = workers.submit(() -> {
            try {
                callback(uri, "code=late", true);
            } catch (IOException closed) {
                // Cancellation can close a response in progress.
            }
            return null;
        });
        await(inside);
        assertTrue(old.cancel());
        assertFalse(old.cancel());
        assertTrue(failure(initial) instanceof LoginAttempt.Cancelled);
        closed(uri);
        CountDownLatch ready = new CountDownLatch(1);
        LoginAttempt next = new LoginAttempt(ready::countDown, () -> {});
        Future<TokenSet> second = workers.submit(() -> client(15000, () -> {}, false).login(next));
        URI fresh = browser();
        await(ready);
        resume.countDown();
        handler.get(6, TimeUnit.SECONDS);
        assertTrue(callbacks.element().awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(0, exchanges.get());
        assertFalse(field(uri, "state").equals(field(fresh, "state")));
        assertTrue(next.isWaiting());
        release.countDown();
        callback(fresh, "code=accepted", true);
        assertNotNull(second.get(6, TimeUnit.SECONDS));
        assertEquals(1, exchanges.get());
        closed(fresh);
    }

    @Test public void acceptedBeforeCancelAndOnlyOneExchange() throws Exception {
        LoginAttempt attempt = new LoginAttempt();
        Future<TokenSet> result = workers.submit(() -> client(15000, () -> {}, false).login(attempt));
        URI uri = browser();
        callback(uri, "code=accepted", true);
        await(exchange);
        assertFalse(attempt.isWaiting());
        assertFalse(attempt.cancel());
        release.countDown();
        assertNotNull(result.get(5, TimeUnit.SECONDS));
        closed(uri);
        assertEquals(1, exchanges.get());
    }

    @Test public void repeatedCancellationReleasesListenerWithoutCallback() throws Exception {
        OidcClient client = client(15000, () -> {}, false);
        for (int round = 0; round < 4; round++) {
            CountDownLatch waiting = new CountDownLatch(1);
            LoginAttempt attempt = new LoginAttempt(waiting::countDown, () -> {});
            Future<TokenSet> result = workers.submit(() -> client.login(attempt));
            URI uri = browser();
            await(waiting);
            assertTrue(attempt.cancel());
            assertTrue(failure(result) instanceof LoginAttempt.Cancelled);
            closed(uri);
        }
        assertEquals(4, callbacks.size());
        assertEquals(0, exchanges.get());
    }

    @Test public void timeoutAndBrowserFailureAreNotCancellation() throws Exception {
        for (boolean broken : new boolean[]{true, false}) {
            LoginAttempt attempt = new LoginAttempt();
            Future<TokenSet> result = workers.submit(() -> client(100, () -> {}, broken).login(attempt));
            URI uri = browser();
            AuthenticationException failure = failure(result);
            assertFalse(failure instanceof LoginAttempt.Cancelled);
            assertFalse(attempt.cancel());
            closed(uri);
        }
        assertEquals(0, exchanges.get());
    }

    @Test public void providerErrorIsTerminal() throws Exception {
        LoginAttempt attempt = new LoginAttempt();
        Future<TokenSet> result = workers.submit(() -> client(15000, () -> {}, false).login(attempt));
        URI uri = browser();
        callback(uri, "error=access_denied", true);
        assertFalse(failure(result) instanceof LoginAttempt.Cancelled);
        assertFalse(attempt.cancel());
        assertEquals(0, exchanges.get());
        closed(uri);
    }

    @Test public void interruptionPreservedWithoutVoluntaryCancel() throws Exception {
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch waiting = new CountDownLatch(1);
        LoginAttempt attempt = new LoginAttempt(waiting::countDown, () -> {});
        Future<Boolean> result = workers.submit(() -> {
            worker.set(Thread.currentThread());
            try {
                client(15000, () -> {}, false).login(attempt);
                return false;
            } catch (AuthenticationException e) {
                return !(e instanceof LoginAttempt.Cancelled) && Thread.currentThread().isInterrupted();
            }
        });
        URI uri = browser();
        await(waiting);
        worker.get().interrupt();
        assertTrue(result.get(5, TimeUnit.SECONDS));
        assertFalse(attempt.cancel());
        closed(uri);
    }
}
