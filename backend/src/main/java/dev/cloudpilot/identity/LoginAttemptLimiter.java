package dev.cloudpilot.identity;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * In-memory failed-login limiter (single instance only; move to Redis when scaling out).
 * Trade-off: keyed by email, so an attacker can temporarily lock a real user out.
 */
@Component
public class LoginAttemptLimiter {

    private record State(int failures, Instant windowStart) {}

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final int max;
    private final Duration window;

    LoginAttemptLimiter(SecurityProperties props) {
        this.max = props.maxFailedLogins();
        this.window = props.lockoutWindow();
    }

    public boolean isLocked(String key) {
        State s = states.get(key);
        if (s == null) {
            return false;
        }
        if (expired(s, Instant.now())) {
            states.remove(key, s);
            return false;
        }
        return s.failures() >= max;
    }

    public void recordFailure(String key) {
        Instant now = Instant.now();
        if (states.size() > 10_000) {
            states.entrySet().removeIf(e -> expired(e.getValue(), now)); // bound memory
        }
        states.compute(key, (k, s) -> (s == null || expired(s, now))
                ? new State(1, now)
                : new State(s.failures() + 1, s.windowStart()));
    }

    public void reset(String key) {
        states.remove(key);
    }

    private boolean expired(State s, Instant now) {
        return s.windowStart().plus(window).isBefore(now);
    }
}
