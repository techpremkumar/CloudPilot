package dev.cloudpilot.mcp;

/** A safe, caller-facing MCP tool failure. The message is returned to the client as tool output. */
class McpToolException extends RuntimeException {

    McpToolException(String message) {
        super(message);
    }
}
