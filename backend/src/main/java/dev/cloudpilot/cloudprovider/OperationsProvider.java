package dev.cloudpilot.cloudprovider;

/** The ONLY place that can change infrastructure. Reachable only from the recovery module. */
public interface OperationsProvider {

    /** Returns null when the action is allowed, otherwise the reason it is refused. */
    String validate(String actionType, String targetId);

    ExecutionResult execute(String actionType, String targetId);

    record ExecutionResult(boolean success, String detail) {}
}
