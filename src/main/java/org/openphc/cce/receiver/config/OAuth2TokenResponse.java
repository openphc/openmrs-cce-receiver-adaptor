package org.openphc.cce.receiver.config;

import org.openphc.cce.receiver.exception.OAuth2TokenException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the receiver needs from an OAuth2 token response: the token and how long it lives.
 *
 * <p>Example: {@code {"access_token":"abc","expires_in":300,"token_type":"Bearer"}}.
 *
 * @param accessToken     the token to send to OpenMRS
 * @param lifetimeSeconds how long the token lives, as the token server said
 */
record OAuth2TokenResponse(String accessToken, long lifetimeSeconds) {

    /** Used when {@code expires_in} is missing, not a number, or not above zero. */
    static final long DEFAULT_LIFETIME_SECONDS = 300;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * Reads a token response.
     *
     * <ul>
     *   <li>{@code access_token} is required.</li>
     *   <li>{@code expires_in} may be a number ({@code 300}) or a numeric string ({@code "300"}).
     *       Anything else gives {@link #DEFAULT_LIFETIME_SECONDS}.</li>
     * </ul>
     *
     * @throws OAuth2TokenException when the body is not JSON or has no {@code access_token}. The
     *         message never holds the body, because it may hold a token.
     */
    static OAuth2TokenResponse read(String body) {
        JsonNode root = parse(body);
        String accessToken = root.path("access_token").asString("");
        if (accessToken.isBlank()) {
            throw new OAuth2TokenException("OAuth2 token response has no access_token");
        }
        return new OAuth2TokenResponse(accessToken, lifetimeSeconds(root.path("expires_in")));
    }

    private static JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            throw new OAuth2TokenException("OAuth2 token response is empty");
        }
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            // Not the exception itself as the cause: its message can quote part of the body.
            throw new OAuth2TokenException("OAuth2 token response is not JSON");
        }
    }

    private static long lifetimeSeconds(JsonNode expiresIn) {
        long seconds = DEFAULT_LIFETIME_SECONDS;
        if (expiresIn.isNumber()) {
            seconds = expiresIn.asLong();
        } else if (expiresIn.isString()) {
            try {
                seconds = Long.parseLong(expiresIn.asString().trim());
            } catch (NumberFormatException e) {
                return DEFAULT_LIFETIME_SECONDS;
            }
        }
        return seconds > 0 ? seconds : DEFAULT_LIFETIME_SECONDS;
    }
}
