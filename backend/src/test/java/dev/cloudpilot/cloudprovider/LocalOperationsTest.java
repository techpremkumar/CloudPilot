package dev.cloudpilot.cloudprovider;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LocalOperationsTest {

    private final LocalOperations ops = new LocalOperations();

    @Test
    void refusesUnknownActions() {
        assertThat(ops.validate("DELETE_EVERYTHING", "1")).contains("Unsupported");
    }

    @Test
    void refusesInvalidPid() {
        assertThat(ops.validate("STOP_PROCESS", "abc")).isNotNull();
    }

    @Test
    void refusesToStopItself() {
        assertThat(ops.validate("STOP_PROCESS", String.valueOf(ProcessHandle.current().pid()))).contains("itself");
    }

    @Test
    void refusesProcessesNotOnAllowList() throws Exception {
        // The parent of the test JVM (maven/IDE) is alive and definitely not on the allow-list.
        var parent = ProcessHandle.current().parent();
        if (parent.isPresent()) {
            assertThat(ops.validate("STOP_PROCESS", String.valueOf(parent.get().pid()))).isNotNull();
        }
    }
}
