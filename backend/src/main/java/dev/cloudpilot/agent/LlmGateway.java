package dev.cloudpilot.agent;

import jakarta.annotation.PreDestroy;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Component;

/**
 * Thin, defensive wrapper around Spring AI's ChatClient.
 *
 * <p>The local model is best-effort: every exception, timeout, bad JSON payload or tool-call overrun degrades to an
 * empty result and the caller uses the deterministic path. All calls run on virtual threads with a hard deadline.
 */
@Component
public class LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(LlmGateway.class);

    private final ChatClient chatClient;
    private final AgentProperties props;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public LlmGateway(ChatClient.Builder builder, AgentProperties props) {
        this.chatClient = builder.build();
        this.props = props;
    }

    public boolean enabled() {
        return props.llmEnabled();
    }

    public <T> Optional<T> structured(String system, String user, Class<T> type, Object tools,
                                      AtomicInteger toolCalls) {
        if (!props.llmEnabled()) {
            return Optional.empty();
        }
        for (int attempt = 0; attempt <= props.maxRetries(); attempt++) {
            toolCalls.set(0);
            ToolCallback[] callbacks = limited(tools, toolCalls);
            Future<T> future = executor.submit(() -> chatClient.prompt()
                    .system(system)
                    .user(user)
                    .toolCallbacks(callbacks)
                    .call()
                    .entity(type));
            try {
                return Optional.ofNullable(future.get(props.timeoutSeconds(), TimeUnit.SECONDS));
            } catch (TimeoutException e) {
                future.cancel(true);
                log.warn("Agent structured call timed out after {}s", props.timeoutSeconds());
                return Optional.empty();
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (ExecutionException e) {
                log.warn("Agent structured call failed (attempt {}): {}", attempt + 1, rootMessage(e));
            }
        }
        return Optional.empty();
    }

    public Optional<String> text(String system, String user, Object tools, AtomicInteger toolCalls) {
        if (!props.llmEnabled()) {
            return Optional.empty();
        }
        for (int attempt = 0; attempt <= props.maxRetries(); attempt++) {
            toolCalls.set(0);
            ToolCallback[] callbacks = limited(tools, toolCalls);
            Future<String> future = executor.submit(() -> chatClient.prompt()
                    .system(system)
                    .user(user)
                    .toolCallbacks(callbacks)
                    .call()
                    .content());
            try {
                String text = future.get(props.timeoutSeconds(), TimeUnit.SECONDS);
                if (text == null || text.isBlank()) {
                    return Optional.empty();
                }
                String cleaned = completeSentences(text.strip());
                if (looksLikeToolCall(cleaned)) {
                    log.warn("Agent chat returned a raw tool call instead of an answer; using the deterministic path");
                    return Optional.empty();
                }
                return Optional.of(cleaned);
            } catch (TimeoutException e) {
                future.cancel(true);
                log.warn("Agent chat timed out after {}s", props.timeoutSeconds());
                return Optional.empty();
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (ExecutionException e) {
                log.warn("Agent chat failed (attempt {}): {}", attempt + 1, rootMessage(e));
            }
        }
        return Optional.empty();
    }

    private ToolCallback[] limited(Object tools, AtomicInteger counter) {
        if (tools == null) {
            return new ToolCallback[0];
        }
        return Arrays.stream(ToolCallbacks.from(tools)).map(delegate -> new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return delegate.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return delegate.getToolMetadata();
            }

            @Override
            public String call(String toolInput) {
                return counted(delegate, toolInput, null, counter);
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return counted(delegate, toolInput, toolContext, counter);
            }
        }).toArray(ToolCallback[]::new);
    }

    private String counted(ToolCallback delegate, String input, ToolContext context, AtomicInteger counter) {
        int used = counter.incrementAndGet();
        if (used > props.maxToolCalls()) {
            throw new IllegalStateException("Tool call limit reached (" + props.maxToolCalls() + ")");
        }
        return context == null ? delegate.call(input) : delegate.call(input, context);
    }

    /** A small model sometimes renders the tool call as text; never show that to a user. */
    static boolean looksLikeToolCall(String text) {
        String t = text.strip();
        return t.startsWith("{") && t.length() < 400 && t.contains("\"name\"") && t.contains("\"parameters\"");
    }

    /** Avoid returning a mid-word answer when the model hits its token budget. */
    static String completeSentences(String text) {
        if (text.isEmpty() || text.matches("(?s).*[.!?]\\s*") || text.endsWith("```")) {
            return text;
        }
        int cut = Math.max(text.lastIndexOf('.'), Math.max(text.lastIndexOf('!'), text.lastIndexOf('?')));
        return cut >= 40 ? text.substring(0, cut + 1) : text;
    }

    private static String rootMessage(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null ? cursor.getClass().getSimpleName()
                : message.length() > 240 ? message.substring(0, 240) : message;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
