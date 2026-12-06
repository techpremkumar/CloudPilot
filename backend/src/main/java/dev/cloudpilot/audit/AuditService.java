package dev.cloudpilot.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only, hash-chained audit log. Details are restricted to String values so the
 * canonical JSON survives the jsonb round trip exactly.
 */
@Service
public class AuditService {

    public record AuditRecord(long id, Instant occurredAt, String actor, String action,
                              String entityType, String entityId, String details, String hash) {}

    public record VerificationResult(boolean valid, long rowsChecked, Long brokenAtId) {}

    private static final long CHAIN_LOCK_KEY = 727001L;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    AuditService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional
    public void record(String actor, String action, String entityType, String entityId, Map<String, String> details) {
        // Serialize chain writes: the lock is held until the surrounding transaction ends.
        jdbc.execute("SELECT pg_advisory_xact_lock(" + CHAIN_LOCK_KEY + ")");
        String prev = jdbc.query(
                "SELECT hash FROM audit_events ORDER BY id DESC LIMIT 1",
                (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : null);

        String safeActor = truncate(actor, 255);
        Instant ts = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String json = canonical(details);
        String hash = AuditHasher.hash(prev, ts, safeActor, action, entityType, entityId, json);

        jdbc.update(
                "INSERT INTO audit_events (occurred_at, actor, action, entity_type, entity_id, details, prev_hash, hash)"
                        + " VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?)",
                OffsetDateTime.ofInstant(ts, ZoneOffset.UTC), safeActor, action, entityType, entityId, json, prev, hash);
    }

    public List<AuditRecord> recent(int limit) {
        int n = Math.max(1, Math.min(limit, 200));
        return jdbc.query(
                "SELECT id, occurred_at, actor, action, entity_type, entity_id, details::text AS d, hash"
                        + " FROM audit_events ORDER BY id DESC LIMIT ?",
                (rs, i) -> new AuditRecord(rs.getLong("id"),
                        rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                        rs.getString("actor"), rs.getString("action"), rs.getString("entity_type"),
                        rs.getString("entity_id"), rs.getString("d"), rs.getString("hash")),
                n);
    }

    /** Recomputes every hash and checks the chain links. Full scan: fine for MVP volumes. */
    public VerificationResult verify() {
        return jdbc.query(
                "SELECT id, occurred_at, actor, action, entity_type, entity_id, details::text AS d, prev_hash, hash"
                        + " FROM audit_events ORDER BY id",
                (ResultSetExtractor<VerificationResult>) rs -> {
                    String expectedPrev = null;
                    long checked = 0;
                    while (rs.next()) {
                        long id = rs.getLong("id");
                        String prev = rs.getString("prev_hash");
                        if (!Objects.equals(prev, expectedPrev)) {
                            return new VerificationResult(false, checked, id);
                        }
                        Instant ts = rs.getObject("occurred_at", OffsetDateTime.class).toInstant();
                        String json = canonicalFromJson(rs.getString("d"));
                        String recomputed = AuditHasher.hash(prev, ts, rs.getString("actor"), rs.getString("action"),
                                rs.getString("entity_type"), rs.getString("entity_id"), json);
                        if (!recomputed.equals(rs.getString("hash"))) {
                            return new VerificationResult(false, checked, id);
                        }
                        expectedPrev = rs.getString("hash");
                        checked++;
                    }
                    return new VerificationResult(true, checked, null);
                });
    }

    private String canonical(Map<String, String> details) {
        TreeMap<String, String> sorted = new TreeMap<>();
        details.forEach((k, v) -> sorted.put(k, v == null ? "" : v));
        try {
            return mapper.writeValueAsString(sorted);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String canonicalFromJson(String json) {
        try {
            Map<String, String> m = mapper.readValue(json, new TypeReference<TreeMap<String, String>>() {});
            return canonical(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
