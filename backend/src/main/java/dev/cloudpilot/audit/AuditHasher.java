package dev.cloudpilot.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

final class AuditHasher {

    private AuditHasher() {}

    /** Length-prefixed fields so that field boundaries are unambiguous. */
    static String hash(String prevHash, Instant ts, String actor, String action,
                       String entityType, String entityId, String canonicalDetails) {
        StringBuilder sb = new StringBuilder();
        for (String f : new String[] {prevHash, ts.toString(), actor, action, entityType, entityId, canonicalDetails}) {
            String v = f == null ? "" : f;
            sb.append(v.length()).append(':').append(v).append('|');
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
