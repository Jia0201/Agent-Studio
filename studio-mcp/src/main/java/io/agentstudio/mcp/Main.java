package io.agentstudio.mcp;

import io.agentstudio.mcp.config.McpConfiguration;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        var config = McpConfiguration.load(System.getenv());
        var server = config.createService();
        Runtime.getRuntime()
                .addShutdownHook(
                        new Thread(
                                () -> {
                                    try {
                                        server.close();
                                    } catch (Exception e) {
                                        System.err.println("MCP shutdown failed");
                                    }
                                }));
        server.start();
        System.out.println("studio-mcp listening on " + config.address() + ":" + server.port());
    }
}
