package org.openphc.cce.receiver.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.resilience.annotation.EnableResilientMethods;

/**
 * Turns on Spring Framework's {@code @Retryable}.
 *
 * <p>The OpenMRS write calls ({@code OpenMrsRestClient} and {@code OpenMrsFhirClient},
 * create and update) use it:
 * <ul>
 *   <li>A 5xx answer is retried. There are at most 3 calls in total.</li>
 *   <li>The waits between calls are 1 s, then 2 s.</li>
 *   <li>When every call fails, the caller gets the last 5xx error.</li>
 * </ul>
 *
 * <p>Retry works through a Spring proxy. A call from inside the same class is not retried.
 */
@Configuration
@EnableResilientMethods
public class RetryConfig {
}
