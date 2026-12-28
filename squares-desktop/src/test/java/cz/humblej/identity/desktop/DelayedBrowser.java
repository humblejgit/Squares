package cz.humblej.identity.desktop;

import com.sun.net.httpserver.HttpServer;
import cz.humblej.identity.client.OidcConfiguration;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class DelayedBrowser {
    public final CountDownLatch discovery = new CountDownLatch(1);
    public final CountDownLatch allowDiscovery = new CountDownLatch(1);
    public final Semaphore launch = new Semaphore(0);
    public final CountDownLatch returnFromLaunch = new CountDownLatch(1);
    public final AtomicInteger exchanges = new AtomicInteger();
    public final AtomicInteger launches = new AtomicInteger();
    public final OidcClient client;
    private volatile URI address;

    public DelayedBrowser(HttpServer server, OidcConfiguration config, Clock clock) {
        String issuer = config.issuer().toString();
        server.createContext("/issuer", e -> {
            boolean token = e.getRequestURI().getPath().endsWith("/token");
            if (token) {
                exchanges.incrementAndGet();
            } else {
                discovery.countDown();
                await(allowDiscovery);
            }
            String json = token ? "{\"access_token\":\"synthetic\",\"expires_in\":600}"
                    : "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer
                    + "/authorize\",\"token_endpoint\":\"" + issuer + "/token\"}";
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200, body.length);
            e.getResponseBody().write(body);
            e.close();
        });
        client = new OidcClient(config, clock, uri -> {
            address = uri;
            launches.incrementAndGet();
            launch.release();
            await(returnFromLaunch);
        }, 5000, () -> {}, executor -> {});
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(15, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    private String field(String key) throws Exception {
        for (String part : address.getRawQuery().split("&")) {
            if (part.startsWith(key + "=")) return URLDecoder.decode(part.substring(key.length()+1), "UTF-8");
        }
        throw new AssertionError(key);
    }

    public void respond() throws Exception {
        URL route = new URL(field("redirect_uri") + "?state=" + field("state") + "&code=synthetic");
        HttpURLConnection conn = (HttpURLConnection) route.openConnection(Proxy.NO_PROXY);
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            assertEquals(200, conn.getResponseCode());
        } finally {
            conn.disconnect();
        }
    }
}
