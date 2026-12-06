package dev.cloudpilot.agent;

import dev.cloudpilot.agent.AgentDtos.KnowledgeSnippet;
import dev.cloudpilot.web.Hashing;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Retrieval over the operational runbooks. Documents are chunked, embedded with the local embedding model and
 * stored in pgvector. If Ollama is unavailable, search transparently falls back to a deterministic keyword index so
 * the agent and the UI keep working.
 */
@Service
public class KnowledgeBase {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBase.class);
    private static final int CHUNK_CHARS = 900;
    private static final long RETRY_AFTER_MS = 60_000;
    private static final Set<String> STOPWORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "you", "your", "not",
            "but", "into", "when", "what", "how", "why", "can", "should", "must", "may", "will", "have", "has");

    record Doc(String uri, String title, String text) {}

    record Chunk(String uri, String title, String text, String id) {}

    private final AgentProperties props;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<VectorStore> vectorStore;
    private final List<Doc> docs;
    private final List<Chunk> keywordChunks;

    private volatile boolean indexed;
    private volatile long lastAttemptMs;

    public KnowledgeBase(AgentProperties props, JdbcTemplate jdbc, ObjectProvider<VectorStore> vectorStore) {
        this.props = props;
        this.jdbc = jdbc;
        this.vectorStore = vectorStore;
        this.docs = loadDocs();
        this.keywordChunks = docs.stream().flatMap(d -> chunk(d).stream()).toList();
    }

    public List<KnowledgeSnippet> search(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int k = Math.max(1, Math.min(topK, 20));
        if (props.ragEnabled() && ensureIndexed()) {
            try {
                List<Document> hits = vectorStore.getObject().similaritySearch(
                        SearchRequest.builder().query(query).topK(k).build());
                if (!hits.isEmpty()) {
                    return hits.stream().map(d -> new KnowledgeSnippet(
                            String.valueOf(d.getMetadata().getOrDefault("uri", "cloudpilot://knowledge/unknown")),
                            String.valueOf(d.getMetadata().getOrDefault("title", "Knowledge")),
                            d.getText(),
                            d.getScore() == null ? 0.0 : d.getScore(),
                            true)).toList();
                }
            } catch (Exception e) {
                log.warn("Vector search failed, using keyword fallback: {}", e.getMessage());
            }
        }
        return keywordSearch(query, k);
    }

    /** Re-indexes on demand. Returns true when the vector index is usable. */
    public synchronized boolean refresh() {
        indexed = false;
        lastAttemptMs = 0;
        return ensureIndexed();
    }

    public boolean vectorReady() {
        return indexed;
    }

    private synchronized boolean ensureIndexed() {
        if (!props.ragEnabled()) {
            return false;
        }
        if (indexed) {
            return true;
        }
        long now = Instant.now().toEpochMilli();
        if (now - lastAttemptMs < RETRY_AFTER_MS) {
            return false;
        }
        lastAttemptMs = now;
        try {
            VectorStore store = vectorStore.getIfAvailable();
            if (store == null) {
                log.warn("No VectorStore bean; knowledge search will use the keyword fallback");
                return false;
            }
            for (Doc doc : docs) {
                indexDoc(store, doc);
            }
            indexed = true;
            log.info("Indexed {} knowledge documents ({} chunks) into pgvector", docs.size(), keywordChunks.size());
            return true;
        } catch (Exception e) {
            log.warn("Knowledge indexing unavailable, using keyword fallback: {}", e.getMessage());
            return false;
        }
    }

    private void indexDoc(VectorStore store, Doc doc) {
        String sha = Hashing.sha256(doc.text());
        List<Chunk> chunks = chunk(doc);
        List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sha256, embedded FROM knowledge_documents WHERE uri = ?", doc.uri());
        if (!rows.isEmpty() && sha.equals(rows.get(0).get("sha256")) && Boolean.TRUE.equals(rows.get(0).get("embedded"))) {
            return;
        }

        // Replace the document's vectors so a changed runbook never leaves stale chunks behind.
        try {
            store.delete(new FilterExpressionBuilder().eq("uri", doc.uri()).build());
        } catch (Exception e) {
            log.debug("No previous vectors for {}: {}", doc.uri(), e.getMessage());
        }
        List<Document> documents = chunks.stream()
                .map(c -> new Document(c.id(), c.text(),
                        java.util.Map.of("uri", c.uri(), "title", c.title())))
                .toList();
        store.add(documents);
        jdbc.update("INSERT INTO knowledge_documents (uri, title, sha256, chunks, embedded, updated_at)"
                        + " VALUES (?, ?, ?, ?, true, now())"
                        + " ON CONFLICT (uri) DO UPDATE SET title = excluded.title, sha256 = excluded.sha256,"
                        + " chunks = excluded.chunks, embedded = true, updated_at = now()",
                doc.uri(), doc.title(), sha, chunks.size());
    }

    private List<KnowledgeSnippet> keywordSearch(String query, int k) {
        Set<String> terms = terms(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        record Scored(Chunk chunk, double score) {}
        List<Scored> scored = new ArrayList<>();
        for (Chunk chunk : keywordChunks) {
            Set<String> haystack = terms(chunk.title() + " " + chunk.text());
            long matches = terms.stream().filter(haystack::contains).count();
            if (matches > 0) {
                scored.add(new Scored(chunk, (double) matches / terms.size()));
            }
        }
        return scored.stream()
                .sorted(Comparator.comparingDouble(Scored::score).reversed())
                .limit(k)
                .map(s -> new KnowledgeSnippet(s.chunk().uri(), s.chunk().title(), s.chunk().text(),
                        Math.round(s.score() * 1000) / 1000.0, false))
                .toList();
    }

    private static Set<String> terms(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.length() > 2 && !STOPWORDS.contains(token)) {
                out.add(token);
            }
        }
        return out;
    }

    private static List<Chunk> chunk(Doc doc) {
        String[] paragraphs = doc.text().split("\\n\\s*\\n");
        List<Chunk> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int index = 0;
        for (String paragraph : paragraphs) {
            String p = paragraph.strip();
            if (p.isEmpty()) {
                continue;
            }
            if (current.length() > 0 && current.length() + p.length() > CHUNK_CHARS) {
                out.add(new Chunk(doc.uri(), doc.title(), current.toString().strip(),
                        chunkId(doc.uri(), index++)));
                current.setLength(0);
            }
            if (current.length() > 0) {
                current.append("\n\n");
            }
            current.append(p);
        }
        if (current.length() > 0) {
            out.add(new Chunk(doc.uri(), doc.title(), current.toString().strip(), chunkId(doc.uri(), index)));
        }
        return out;
    }

    private static String chunkId(String uri, int index) {
        return UUID.nameUUIDFromBytes((uri + "#" + index).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static List<Doc> loadDocs() {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        List<Doc> out = new ArrayList<>();
        try {
            Resource[] resources = resolver.getResources("classpath*:agent/knowledge/*.md");
            for (Resource resource : resources) {
                String filename = resource.getFilename() == null ? "knowledge.md" : resource.getFilename();
                String text = resource.getContentAsString(StandardCharsets.UTF_8).strip();
                if (text.isEmpty()) {
                    continue;
                }
                String title = text.lines().findFirst().orElse(filename)
                        .replaceFirst("^#+\\s*", "").strip();
                String stem = filename.replaceFirst("\\.[^.]+$", "");
                out.add(new Doc("cloudpilot://knowledge/" + stem, title, text));
            }
            out.sort(Comparator.comparing(Doc::uri));
        } catch (IOException e) {
            throw new IllegalStateException("Could not load knowledge documents", e);
        }
        return List.copyOf(out);
    }
}
