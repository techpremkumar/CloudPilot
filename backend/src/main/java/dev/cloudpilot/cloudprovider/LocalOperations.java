package dev.cloudpilot.cloudprovider;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** The only local action: stop an allow-listed load-generator process (and its children). */
@Component
@ConditionalOnProperty(name = "cloudpilot.provider", havingValue = "local", matchIfMissing = true)
public class LocalOperations implements OperationsProvider {

    static final Set<String> ALLOWED = Set.of("stress-ng", "stress", "yes");

    @Override
    public String validate(String actionType, String targetId) {
        if (!"STOP_PROCESS".equals(actionType)) {
            return "Unsupported action: " + actionType;
        }
        long pid;
        try {
            pid = Long.parseLong(targetId);
        } catch (NumberFormatException e) {
            return "Invalid process id";
        }
        if (pid == ProcessHandle.current().pid()) {
            return "Refusing to stop CloudPilot itself";
        }
        Optional<ProcessHandle> ph = ProcessHandle.of(pid);
        if (ph.isEmpty() || !ph.get().isAlive()) {
            return "Process is not running";
        }
        String name = LocalHostProvider.nameOf(ph.get().info().command());
        if (!ALLOWED.contains(name)) {
            return "Process '" + name + "' is not on the allow-list " + ALLOWED;
        }
        return null;
    }

    @Override
    public ExecutionResult execute(String actionType, String targetId) {
        String problem = validate(actionType, targetId); // re-check at execution time
        if (problem != null) {
            return new ExecutionResult(false, problem);
        }
        ProcessHandle ph = ProcessHandle.of(Long.parseLong(targetId)).orElseThrow();
        ph.descendants().forEach(ProcessHandle::destroy);
        ph.destroy();
        try {
            ph.onExit().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            ph.destroyForcibly();
        }
        return new ExecutionResult(!ph.isAlive(), ph.isAlive() ? "Process still running" : "Process stopped");
    }
}
