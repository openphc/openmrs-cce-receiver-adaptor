package org.openphc.cce.receiver.service;

import org.openphc.cce.receiver.exception.OpenMrsUnavailableException;
import org.springframework.web.client.HttpClientErrorException;

import java.util.Set;

/**
 * Tells apart the two ways a call to OpenMRS can fail.
 *
 * <ul>
 *   <li><b>OpenMRS answered "no".</b> It sent a 4xx, for example 404 for a concept it does not
 *       have. Trying again gives the same answer.</li>
 *   <li><b>OpenMRS could not answer.</b> Everything else: it is down or cannot be reached, it
 *       timed out, it sent a 5xx or an answer we cannot read, or it sent 401 / 403 (our
 *       credentials or token failed), 408 or 429. A later try may work.</li>
 * </ul>
 */
final class OpenMrsFailures {

    /** 4xx answers that say nothing about the request itself, only about OpenMRS or our login. */
    private static final Set<Integer> TEMPORARY_CLIENT_ERRORS = Set.of(401, 403, 408, 429);

    private OpenMrsFailures() {
    }

    /** Whether a later try of the same call may work. */
    static boolean isTemporary(Exception failure) {
        if (failure instanceof HttpClientErrorException answer) {
            return TEMPORARY_CLIENT_ERRORS.contains(answer.getStatusCode().value());
        }
        return true;
    }

    /**
     * Throws {@link OpenMrsUnavailableException} when OpenMRS could not answer. Returns normally
     * when OpenMRS answered "no", so the caller can treat it as "not found".
     */
    static void throwIfTemporary(String call, Exception failure) {
        if (isTemporary(failure)) {
            throw new OpenMrsUnavailableException(
                    "OpenMRS could not answer the " + call + ": " + failure.getMessage(), failure);
        }
    }
}
