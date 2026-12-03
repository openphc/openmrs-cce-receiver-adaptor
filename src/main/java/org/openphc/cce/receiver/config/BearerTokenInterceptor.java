package org.openphc.cce.receiver.config;

import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.net.HttpRetryException;

/**
 * Adds the OAuth2 token to every call to OpenMRS.
 *
 * <p>When OpenMRS answers 401, the token is dropped from the cache. The call itself still fails
 * (and the delivery is answered 503), but the next try fetches a new token. Without this, a token
 * OpenMRS no longer accepts would be sent again until it expires by the clock.
 */
class BearerTokenInterceptor implements ClientHttpRequestInterceptor {

    private final OAuth2TokenProvider tokenProvider;

    BearerTokenInterceptor(OAuth2TokenProvider tokenProvider) {
        this.tokenProvider = tokenProvider;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        String token = tokenProvider.getAccessToken();
        request.getHeaders().setBearerAuth(token);
        try {
            ClientHttpResponse response = execution.execute(request, body);
            if (response.getStatusCode().value() == 401) {
                tokenProvider.invalidate(token);
            }
            return response;
        } catch (HttpRetryException e) {
            // The JDK client reports a 401 with WWW-Authenticate on a request with a body this way.
            if (e.responseCode() == 401) {
                tokenProvider.invalidate(token);
            }
            throw e;
        }
    }
}
