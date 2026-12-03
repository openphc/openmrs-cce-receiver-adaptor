package org.openphc.cce.receiver.exception;

/**
 * The receiver could not get an OAuth2 token for OpenMRS.
 *
 * <p>Examples: the token server is down, it refused the client (for example 400
 * {@code invalid_client}), or its answer has no {@code access_token}.
 *
 * <p>This is never an answer from OpenMRS about the resource. So it must not look like one: a
 * 4xx from the token server is wrapped here, and the delivery is answered 503, not 422.
 * The message never holds a token.
 */
public class OAuth2TokenException extends RuntimeException {

    public OAuth2TokenException(String message) {
        super(message);
    }

    public OAuth2TokenException(String message, Throwable cause) {
        super(message, cause);
    }
}
