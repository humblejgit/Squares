package cz.humblej.identity.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.Collections;
import java.util.Map;

/**
 * Reusable authenticated HTTP session with persisted OIDC tokens, refresh and one retry after 401.
 */
public final class AuthenticatedSession {
    private static final long REFRESH_SKEW_SECONDS = 60;

    private final OidcConfiguration configuration;
    private final OidcTokenClient tokenClient;
    private final TokenStore tokenStore;
    private final HttpTransport transport;
    private final ObjectMapper mapper;
    private final Clock clock;

    private volatile TokenSet tokens;
    private String restorationWarning;

    public AuthenticatedSession(
            OidcConfiguration configuration,
            OidcTokenClient tokenClient,
            TokenStore tokenStore,
            HttpTransport transport,
            ObjectMapper mapper,
            Clock clock) {
        this.configuration = configuration;
        this.tokenClient = tokenClient;
        this.tokenStore = tokenStore;
        this.transport = transport;
        this.mapper = mapper;
        this.clock = clock;
        try {
            this.tokens = tokenStore.load();
        } catch (IOException exception) {
            this.restorationWarning = exception.getMessage();
        }
    }

    public boolean hasSession() {
        return tokens != null;
    }

    public synchronized String consumeRestorationWarning() {
        String warning = restorationWarning;
        restorationWarning = null;
        return warning;
    }

    public void login() throws AuthenticationException {
        login(new LoginAttempt());
    }

    public void login(LoginAttempt attempt) throws AuthenticationException {
        TokenSet newTokens = tokenClient.login(attempt);
        attempt.finish();
        attempt.checkCancelled();
        synchronized (this) {
            saveTokens(newTokens);
        }
    }

    public HttpTransport.Response get(String path) throws AuthenticationException {
        return request("GET", path, null, false, false);
    }

    public HttpTransport.Response get(String path, boolean allowNotFound)
            throws AuthenticationException {
        return request("GET", path, null, false, allowNotFound);
    }

    public HttpTransport.Response getPublic(String path) throws AuthenticationException {
        return getPublic(path, false);
    }

    public HttpTransport.Response getPublic(String path, boolean allowNotFound)
            throws AuthenticationException {
        HttpTransport.Response response;
        try {
            if (!OidcConfiguration.isSecureOrLoopback(configuration.apiBaseUri())) {
                throw new AuthenticationException(
                        IdentityClientMessages.get(IdentityClientMessages.HTTPS_REQUIRED));
            }
            URI uri = URI.create(configuration.apiBaseUri().toString() + path);
            response = transport.get(uri, null);
        } catch (IOException exception) {
            throw new AuthenticationException(
                    IdentityClientMessages.get(IdentityClientMessages.SERVER_UNAVAILABLE),
                    exception);
        }
        if (allowNotFound && response.status() == 404) {
            return response;
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw apiError(response);
        }
        return response;
    }

    public HttpTransport.Response putJson(String path, String json)
            throws AuthenticationException {
        return putJson(path, json, Collections.<String, String>emptyMap());
    }

    public HttpTransport.Response putJson(String path, String json, Map<String, String> headers)
            throws AuthenticationException {
        return request("PUT", path, json, headers, false, false);
    }

    public void logout() {
        TokenSet current;
        synchronized (this) {
            current = tokens;
            tokens = null;
        }
        tokenClient.revoke(current);
        try {
            tokenStore.clear();
        } catch (IOException ignored) {
            // The in-memory session is already gone and the refresh token was revoked.
        }
    }

    private HttpTransport.Response request(
            String method, String path, String json,
            boolean alreadyRetried, boolean allowNotFound)
            throws AuthenticationException {
        return request(method, path, json, Collections.<String, String>emptyMap(),
                alreadyRetried, allowNotFound);
    }

    private HttpTransport.Response request(
            String method, String path, String json, Map<String, String> headers,
            boolean alreadyRetried, boolean allowNotFound)
            throws AuthenticationException {
        TokenSet usable = usableTokens(false);
        HttpTransport.Response response;
        try {
            if (!OidcConfiguration.isSecureOrLoopback(configuration.apiBaseUri())) {
                throw new AuthenticationException(
                        IdentityClientMessages.get(IdentityClientMessages.HTTPS_REQUIRED));
            }
            URI uri = URI.create(configuration.apiBaseUri().toString() + path);
            response = "PUT".equals(method)
                    ? transport.putJson(uri, json, usable.getAccessToken(), headers)
                    : transport.get(uri, usable.getAccessToken());
        } catch (IOException exception) {
            throw new AuthenticationException(
                    IdentityClientMessages.get(IdentityClientMessages.SERVER_UNAVAILABLE),
                    exception);
        }

        if (response.status() == 401 && !alreadyRetried) {
            usableTokens(true);
            return request(method, path, json, headers, true, allowNotFound);
        }
        if (allowNotFound && response.status() == 404) {
            return response;
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw apiError(response);
        }
        return response;
    }

    private synchronized TokenSet usableTokens(boolean forceRefresh)
            throws AuthenticationException {
        if (tokens == null) {
            throw new AuthenticationException(
                    IdentityClientMessages.get(IdentityClientMessages.SESSION_MISSING),
                    null, true);
        }
        if (!forceRefresh && !tokens.expiresWithin(clock, REFRESH_SKEW_SECONDS)) {
            return tokens;
        }
        try {
            TokenSet refreshed = tokenClient.refresh(tokens);
            saveTokens(refreshed);
            return refreshed;
        } catch (AuthenticationException exception) {
            if (exception.sessionExpired()) {
                discard();
            }
            throw exception;
        }
    }

    private void saveTokens(TokenSet newTokens) throws AuthenticationException {
        try {
            tokenStore.save(newTokens);
            tokens = newTokens;
        } catch (IOException exception) {
            tokens = null;
            tokenClient.revoke(newTokens);
            throw new AuthenticationException(
                    IdentityClientMessages.get(IdentityClientMessages.SESSION_STORE_FAILED),
                    exception);
        }
    }

    /** Forget the local session without another remote request. Returns false if clearing storage failed. */
    public synchronized boolean discard() {
        tokens = null;
        try {
            tokenStore.clear();
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    private AuthenticationException apiError(HttpTransport.Response response) {
        String code = null;
        try {
            JsonNode problem = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(response.body());
            if (problem != null && problem.path("code").isTextual()) {
                code = problem.get("code").textValue();
            }
        } catch (IOException ignored) {
            // HTTP status alone is sufficient to stop a forbidden batch.
        }
        String message = IdentityClientMessages.get(
                IdentityClientMessages.HTTP_ERROR, Integer.valueOf(response.status()), "", "");
        return new AuthenticationException(message, null, false, response.status(), code,
                response.singleHeader("Retry-After"));
    }
}
