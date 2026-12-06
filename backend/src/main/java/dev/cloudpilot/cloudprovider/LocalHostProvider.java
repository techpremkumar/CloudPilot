package dev.cloudpilot.cloudprovider;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Free provider: monitors the machine CloudPilot runs on, using real OS counters. */
@Component
@ConditionalOnProperty(name = "cloudpilot.provider", havingValue = "local", matchIfMissing = true)
public class LocalHostProvider implements CloudProvider {

    public static final String HOST_ID = "local-host";

    private record Proc(String name, Duration cpu) {}

    private final com.sun.management.OperatingSystemMXBean os =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    @Override
    public String name() {
        return "local";
    }

    @Override
    public List<ResourceInfo> listResources() {
        return List.of(new ResourceInfo(HOST_ID, System.getProperty("os.name") + " host", "HOST", "running"));
    }

    @Override
    public List<MetricPoint> metrics(String externalId, String metric, Instant from, Instant to) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        switch (metric) {
            case "CPU_UTILIZATION": {
                double load = os.getCpuLoad(); // 0..1, negative when not yet available
                return load < 0 ? List.of() : List.of(new MetricPoint(now, load * 100.0));
            }
            case "MEMORY_USED_PERCENT": {
                double total = os.getTotalMemorySize();
                return total <= 0 ? List.of()
                        : List.of(new MetricPoint(now, 100.0 * (total - os.getFreeMemorySize()) / total));
            }
            default:
                return List.of();
        }
    }

    @Override
    public List<EvidenceItem> diagnostics(String externalId) {
        Map<Long, Proc> before = snapshot();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        Map<Long, Proc> after = snapshot();

        Map<Long, Double> coresByRoot = new HashMap<>();
        Map<Long, String> nameByRoot = new HashMap<>();
        after.forEach((pid, p) -> {
            Proc b = before.get(pid);
            if (b == null) {
                return;
            }
            double cores = (p.cpu().toMillis() - b.cpu().toMillis()) / 1000.0;
            if (cores <= 0) {
                return;
            }
            long root = rootOf(pid, p.name(), after);
            coresByRoot.merge(root, cores, Double::sum);
            nameByRoot.putIfAbsent(root, p.name());
        });

        String payload = coresByRoot.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(5)
                .map(e -> String.format(Locale.ROOT, "pid=%d name=%s cpu_cores=%.2f",
                        e.getKey(), nameByRoot.get(e.getKey()), e.getValue()))
                .collect(Collectors.joining("\n"));
        if (payload.isEmpty()) {
            return List.of();
        }
        return List.of(new EvidenceItem("process-sample",
                "Top CPU consumers over a 1 second sample (same-named child processes grouped under their root)",
                payload));
    }

    private Map<Long, Proc> snapshot() {
        Map<Long, Proc> map = new HashMap<>();
        ProcessHandle.allProcesses().forEach(ph -> ph.info().totalCpuDuration()
                .ifPresent(d -> map.put(ph.pid(), new Proc(nameOf(ph.info().command()), d))));
        return map;
    }

    /** Topmost ancestor that has the same process name, so worker processes group under their parent. */
    private long rootOf(long pid, String name, Map<Long, Proc> all) {
        long root = pid;
        while (true) {
            Optional<Long> parent = ProcessHandle.of(root).flatMap(ProcessHandle::parent).map(ProcessHandle::pid);
            if (parent.isEmpty()) {
                break;
            }
            Proc pp = all.get(parent.get());
            if (pp == null || !pp.name().equals(name)) {
                break;
            }
            root = parent.get();
        }
        return root;
    }

    static String nameOf(Optional<String> command) {
        String c = command.orElse("?");
        int i = Math.max(c.lastIndexOf('/'), c.lastIndexOf('\\'));
        String n = i >= 0 ? c.substring(i + 1) : c;
        if (n.toLowerCase(Locale.ROOT).endsWith(".exe")) {
            n = n.substring(0, n.length() - 4);
        }
        return n.replaceAll("\\s", "_");
    }
}
