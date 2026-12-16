package io.agentstudio.mcp.protocol;

/** Error codes shared by request validation, the gateway and the operation journal. */
public final class McpFailure extends RuntimeException {
    public final String code;

    public McpFailure(String code) {
        super(code);
        this.code = code;
    }
}
