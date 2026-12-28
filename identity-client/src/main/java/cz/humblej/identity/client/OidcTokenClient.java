package cz.humblej.identity.client;

/** Platform adapter for an OIDC authorization flow and token endpoint. */
public interface OidcTokenClient {
    TokenSet login() throws AuthenticationException;

    default TokenSet login(LoginAttempt attempt) throws AuthenticationException {
        // Legacy providers have no browser waiting phase.
        try {
            return login();
        } finally {
            attempt.finish();
        }
    }

    TokenSet refresh(TokenSet current) throws AuthenticationException;

    void revoke(TokenSet tokens);
}
