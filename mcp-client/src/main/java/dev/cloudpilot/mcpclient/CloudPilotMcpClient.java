package dev.cloudpilot.mcpclient;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.GetPromptResult;
import io.modelcontextprotocol.spec.McpSchema.Prompt;
import io.modelcontextprotocol.spec.McpSchema.PromptMessage;
import io.modelcontextprotocol.spec.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.spec.McpSchema.Resource;
import io.modelcontextprotocol.spec.McpSchema.ResourceContents;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.TextResourceContents;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Real MCP client for CloudPilot.
 *
 * <p>It logs in through the REST API, opens a Streamable HTTP MCP connection with the resulting bearer token,
 * discovers tools/resources/prompts and can invoke them. All authorisation happens on the server: this client never
 * decides what a role may do.
 *
 * <p>Environment: {@code CLOUDPILOT_URL} (default http://localhost:8080), {@code CLOUDPILOT_TOKEN}, or
 * {@code CLOUDPILOT_EMAIL} + {@code CLOUDPILOT_PASSWORD}.
 *
 * <p>Commands: {@code demo} (default), {@code list}, {@code call <tool> [json]} ,
 * {@code resource <uri>}, {@code prompt <name> [json]}.
 */
@SpringBootApplication
public class CloudPilotMcpClient implements ApplicationRunner {

    private final ObjectMapper mapper = new ObjectMapper();

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(CloudPilotMcpClient.class);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.run(args);
    }

    @Override
    public void run(ApplicationArguments args) {
        int code = 0;
        try {
            execute(args);
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            code = 1;
        }
        System.exit(code);
    }

    private void execute(ApplicationArguments args) throws Exception {
        String baseUrl = env("CLOUDPILOT_URL", "http://localhost:8080");
        String token = env("CLOUDPILOT_TOKEN", "");
        if (token.isBlank()) {
            String email = env("CLOUDPILOT_EMAIL", "");
            String password = env("CLOUDPILOT_PASSWORD", "");
            if (email.isBlank() || password.isBlank()) {
                throw new IllegalStateException("Set CLOUDPILOT_TOKEN, or CLOUDPILOT_EMAIL and CLOUDPILOT_PASSWORD");
            }
            token = login(baseUrl, email, password);
        }

        final String bearer = token;
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(baseUrl)
                .endpoint("/mcp")
                .customizeRequest(builder -> builder.header("Authorization", "Bearer " + bearer))
                .build();

        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(180))
                .clientInfo(new McpSchema.Implementation("cloudpilot-mcp-client", "0.1.0"))
                .build();

        try {
            McpSchema.InitializeResult init = client.initialize();
            System.out.println("Connected to " + init.serverInfo().name() + " " + init.serverInfo().version()
                    + " (protocol " + init.protocolVersion() + ")");
            if (init.instructions() != null && !init.instructions().isBlank()) {
                System.out.println("Server instructions: " + init.instructions().replaceAll("\\s+", " ").trim());
            }
            System.out.println();

            List<String> command = args.getNonOptionArgs();
            String verb = command.isEmpty() ? "demo" : command.get(0);
            switch (verb) {
                case "list" -> discover(client);
                case "call" -> call(client, command);
                case "resource" -> readResource(client, command);
                case "prompt" -> getPrompt(client, command);
                case "demo" -> demo(client);
                default -> throw new IllegalArgumentException("Unknown command '" + verb
                        + "'. Use demo, list, call, resource or prompt.");
            }
        } finally {
            client.closeGracefully();
        }
    }

    private void demo(McpSyncClient client) {
        discover(client);
        section("get_platform_overview");
        invoke(client, "get_platform_overview", Map.of());
        section("list_incidents (limit=5)");
        JsonNode incidents = parse(toolText(invoke(client, "list_incidents", Map.of("limit", 5))));
        if (incidents.isArray() && !incidents.isEmpty()) {
            long incidentId = incidents.get(0).path("id").asLong();
            section("get_incident " + incidentId);
            invoke(client, "get_incident", Map.of("incidentId", incidentId));
            section("prompt triage_incident " + incidentId);
            printPrompt(client.getPrompt(new McpSchema.GetPromptRequest("triage_incident",
                    Map.of("incidentId", String.valueOf(incidentId)))));
        }

        section("resource cloudpilot://runbooks/incident-response");
        printResource(client.readResource(new McpSchema.ReadResourceRequest("cloudpilot://runbooks/incident-response")));
        section("verify_audit_chain (requires AUDITOR or ADMIN)");
        invoke(client, "verify_audit_chain", Map.of());
    }

    private void discover(McpSyncClient client) {
        List<Tool> tools = client.listTools().tools();
        System.out.println("Tools (" + tools.size() + "):");
        for (Tool tool : tools) {
            String hint = tool.annotations() == null ? ""
                    : Boolean.TRUE.equals(tool.annotations().readOnlyHint()) ? " [read-only]"
                    : Boolean.TRUE.equals(tool.annotations().destructiveHint()) ? " [destructive]" : " [write]";
            String schema = "";
            if (tool.inputSchema() != null && tool.inputSchema().properties() != null) {
                schema = " args=" + tool.inputSchema().properties().keySet()
                        + (tool.inputSchema().required() == null || tool.inputSchema().required().isEmpty()
                        ? "" : " required=" + tool.inputSchema().required());
            }
            System.out.println("  - " + tool.name() + hint + schema + ": " + oneLine(tool.description()));
        }
        System.out.println();

        List<Resource> resources = client.listResources().resources();
        System.out.println("Resources (" + resources.size() + "):");
        for (Resource resource : resources) {
            System.out.println("  - " + resource.uri() + ": " + oneLine(resource.description()));
        }
        System.out.println();

        List<Prompt> prompts = client.listPrompts().prompts();
        System.out.println("Prompts (" + prompts.size() + "):");
        for (Prompt prompt : prompts) {
            System.out.println("  - " + prompt.name() + ": " + oneLine(prompt.description()));
        }
        System.out.println();
    }

    private void call(McpSyncClient client, List<String> command) throws Exception {
        if (command.size() < 2) {
            throw new IllegalArgumentException("Usage: call <toolName> [jsonArguments]");
        }
        Map<String, Object> arguments = command.size() > 2
                ? mapper.readValue(command.get(2), new TypeReference<Map<String, Object>>() {})
                : Map.of();
        invoke(client, command.get(1), arguments);
    }

    private void readResource(McpSyncClient client, List<String> command) {
        if (command.size() < 2) {
            throw new IllegalArgumentException("Usage: resource <uri>");
        }
        printResource(client.readResource(new McpSchema.ReadResourceRequest(command.get(1))));
    }

    private void getPrompt(McpSyncClient client, List<String> command) throws Exception {
        if (command.size() < 2) {
            throw new IllegalArgumentException("Usage: prompt <name> [jsonArguments]");
        }
        Map<String, Object> arguments = command.size() > 2
                ? mapper.readValue(command.get(2), new TypeReference<Map<String, Object>>() {})
                : Map.of();
        printPrompt(client.getPrompt(new McpSchema.GetPromptRequest(command.get(1), arguments)));
    }

    private McpSchema.CallToolResult invoke(McpSyncClient client, String name, Map<String, Object> arguments) {
        McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(name, arguments));
        boolean error = Boolean.TRUE.equals(result.isError());
        System.out.println((error ? "  TOOL ERROR: " : "  ") + toolText(result));
        return result;
    }

    private String toolText(McpSchema.CallToolResult result) {
        StringBuilder out = new StringBuilder();
        for (Content content : result.content()) {
            if (content instanceof TextContent text) {
                out.append(text.text());
            }
        }
        return out.toString();
    }

    private void printResource(ReadResourceResult result) {
        for (ResourceContents content : result.contents()) {
            if (content instanceof TextResourceContents text) {
                System.out.println("  uri=" + text.uri() + " mime=" + text.mimeType());
                System.out.println(indent(text.text()));
            }
        }
    }

    private void printPrompt(GetPromptResult result) {
        System.out.println("  " + result.description());
        for (PromptMessage message : result.messages()) {
            if (message.content() instanceof TextContent text) {
                System.out.println(indent(text.text()));
            }
        }
    }

    private String login(String baseUrl, String email, String password) throws Exception {
        String body = mapper.writeValueAsString(Map.of("email", email, "password", password));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/login"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Login failed with HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode node = mapper.readTree(response.body());
        String accessToken = node.path("accessToken").asText();
        if (accessToken.isBlank()) {
            throw new IllegalStateException("Login response did not contain accessToken");
        }
        return accessToken;
    }

    private JsonNode parse(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            return mapper.createArrayNode();
        }
    }

    private static void section(String title) {
        System.out.println("--- " + title + " ---");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value.trim();
    }

    private static String oneLine(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replaceAll("\\s+", " ").trim();
        return flat.length() <= 160 ? flat : flat.substring(0, 157) + "...";
    }

    private static String indent(String value) {
        return value.lines().map(line -> "    " + line).reduce("", (a, b) -> a + b + "\n").stripTrailing();
    }
}
