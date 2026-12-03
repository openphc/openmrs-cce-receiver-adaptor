package org.openphc.cce.receiver.exception;

/**
 * OpenMRS could not answer a lookup the receiver needs before it can save a resource.
 *
 * <p>Examples: OpenMRS is down or cannot be reached, it timed out, it answered 5xx, it is too
 * busy (429), or it refused the receiver's credentials (401 / 403). A later try may work, so
 * the delivery is answered 503 and the caller retries it.
 *
 * <p>Compare {@link ResourceTransformException}: there OpenMRS did answer, and the answer was
 * "no such concept". That can never succeed, so it is answered 422.
 */
public class OpenMrsUnavailableException extends RuntimeException {

    public OpenMrsUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
