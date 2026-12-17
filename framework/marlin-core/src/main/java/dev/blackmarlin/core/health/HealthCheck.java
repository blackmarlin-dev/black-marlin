package dev.blackmarlin.core.health;

/**
 * Implement on a provider to report on something the app depends on, such as a database or a
 * message broker. Black Marlin finds every provider that implements it and runs them, in
 * parallel, for {@code /health} and {@code /health/ready}:
 *
 * <pre>{@code
 * @Injectable
 * public class BrokerHealth implements HealthCheck {
 *     public Health check() {
 *         return broker.ping() ? Health.up() : Health.down("broker unreachable");
 *     }
 * }
 * }</pre>
 *
 * <p>A check that throws is down; one that takes longer than {@code marlin.health.timeout}
 * (default 5 s) is down too. Keep checks cheap: load balancers call them every few seconds.
 * {@code /health/live} never runs checks, so a slow dependency can't get the process restarted.
 */
public interface HealthCheck {

    /**
     * The check's name in health responses. The default is the class name without a
     * {@code HealthCheck} or {@code Health} suffix, starting lower case: {@code BrokerHealth}
     * becomes {@code broker}.
     *
     * @return the name
     */
    default String name() {
        String simple = getClass().getSimpleName();
        for (String suffix : new String[] {"HealthCheck", "Health"}) {
            if (simple.endsWith(suffix) && simple.length() > suffix.length()) {
                simple = simple.substring(0, simple.length() - suffix.length());
                break;
            }
        }
        return simple.isEmpty() ? "check" : Character.toLowerCase(simple.charAt(0)) + simple.substring(1);
    }

    /**
     * Checks the dependency.
     *
     * @return up or down, with optional details
     * @throws Exception when the check fails; reported as down
     */
    Health check() throws Exception;
}
