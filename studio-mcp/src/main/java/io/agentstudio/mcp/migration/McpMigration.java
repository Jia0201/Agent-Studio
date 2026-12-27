package io.agentstudio.mcp.migration;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.mcp.config.McpSettings;
import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.gateway.ManagementBinding;
import io.agentstudio.mcp.identity.ResourceTestScope;
import io.agentstudio.mcp.storage.GatewayRateLimit;
import io.agentstudio.mcp.storage.JdbcLedger;
import io.agentstudio.mcp.storage.LedgerImport;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.modelcontextprotocol.spec.McpSchema;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** Offline, digest-gated migration. No listener, DDL, outbound call or file deletion. */
public final class McpMigration {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private record Source(boolean receipt, String kind, String key, Path path, String hash) {}
    private record Plan(List<Source> entries, String hash, long bindings, long receipts,
                        GatewayRateLimit.Policy rateLimit) {}

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public record Summary(String hash, long bindings, long receipts) {}

    public static Summary inspect(Path root) throws Exception {
        var plan = scan(root);
        return new Summary(plan.hash(), plan.bindings(), plan.receipts());
    }

    private static Plan scan(Path root) throws Exception {
        if (!Files.isDirectory(root) || Files.isSymbolicLink(root))
            throw new IllegalArgumentException("Invalid snapshot directory");
        var entries = new ArrayList<Source>();
        GatewayRateLimit.Policy rateLimit = null;
        var files = new HashSet<Path>();
        var manifest = new StringBuilder();
        try (var paths = Files.walk(root)) {
            for (var file : paths.sorted(Comparator.naturalOrder()).toList()) {
                String name = root.relativize(file).toString();
                if (name.isEmpty() || name.startsWith("tomcat/")) continue;
                if (Files.isSymbolicLink(file)) throw new IllegalArgumentException("Links not supported");
                if (Files.isDirectory(file)) continue;
                if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Unexpected source type");
                String hash = digest(Files.readAllBytes(file));
                manifest.append(name).append(' ').append(hash).append('\n');
                if (name.equals("operations/rate-limit.lock") && Files.size(file) == 0) continue;
                if (name.equals("operations/rate-limit.json")) {
                    rateLimit = GatewayRateLimit.readSnapshot(Files.readAllBytes(file));
                } else if (name.matches("binding-[a-f0-9]{64}[.]json")) {
                    entries.add(new Source(false, "runtime", name.substring(8,72), file, hash));
                } else if (name.matches("operations/[a-f0-9]{64}[.]json")) {
                    entries.add(new Source(true, "runtime", name.substring(11,75), file, hash));
                } else if (name.matches("management-tests/[a-f0-9]{64}/binding[.]json")) {
                    entries.add(new Source(false, "management", name.split("/")[1], file, hash));
                } else if (name.matches("management-tests/[a-f0-9]{64}/index")) {
                    if (Files.size(file) % 65 != 0) throw new IllegalArgumentException("Invalid index length");
                    for (String key : Files.readAllLines(file, StandardCharsets.US_ASCII)) {
                        if (!key.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid index key");
                        var op = file.getParent().resolve("operations").resolve(key + ".json");
                        if (Files.isSymbolicLink(op) || Files.isSymbolicLink(op.getParent()))
                            throw new IllegalArgumentException("Invalid index path");
                        entries.add(new Source(true, name.split("/")[1], key, op, digest(Files.readAllBytes(op))));
                    }
                } else if (name.matches("management-tests/[a-f0-9]{64}/operations/[a-f0-9]{64}[.]json")) {
                    files.add(file);
                } else throw new IllegalArgumentException("Unknown or unfinished record");
            }
        }
        long receipts = 0;
        for (var entry : entries) {
            if (entry.receipt()) receipts++;
            if (entry.receipt() && !entry.kind().equals("runtime") && !files.remove(entry.path()))
                throw new IllegalArgumentException("Duplicate or missing receipt");
            read(entry);
        }
        if (!files.isEmpty()) throw new IllegalArgumentException("Unindexed receipts");
        return new Plan(List.copyOf(entries), digest(manifest.toString().getBytes(StandardCharsets.UTF_8)),
                entries.size() - receipts, receipts, rateLimit);
    }

    private static ObjectNode read(Source source) throws Exception {
        byte[] bytes = Files.readAllBytes(source.path());
        if (!source.hash().equals(digest(bytes))) throw new IllegalArgumentException("Snapshot changed");
        ObjectNode data = JSON.readValue(bytes, ObjectNode.class);
        String key;
        if (source.receipt()) {
            // Keep fingerprints, ownership, status and the backup intact. Never copy unmasked credentials.
            for (String field : List.of("arguments", "result")) {
                if (data.has(field)) data.set(field, ToolPayloads.redact(data.get(field)));
            }
            if (!data.path("fingerprint").asText().matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid receipt fingerprint");
            switch (data.path("state").asText()) {
                case "completed" -> {
                    if (!data.hasNonNull("result")) throw new IllegalArgumentException("Missing result");
                    JSON.treeToValue(data.path("result"), McpSchema.CallToolResult.class);
                }
                case "unknown" -> {
                    if (data.has("result")) throw new IllegalArgumentException("Conflicting receipt");
                }
                default -> throw new IllegalArgumentException("Invalid receipt state");
            }
            if (source.kind().equals("runtime")) return data;
            if (!source.kind().equals(Gateway.hash(JSON.treeToValue(data.path("scope"), ResourceTestScope.class))))
                throw new IllegalArgumentException("Incorrect management scope");
            key = Gateway.hash(data.path("operationId").asText());
        } else if (source.kind().equals("runtime")) {
            var binding = JSON.treeToValue(data, Gateway.Binding.class);
            key = Gateway.hash(List.of(binding.scope(), binding.connectionId(), binding.revision()));
        } else key = Gateway.hash(JSON.treeToValue(data, ManagementBinding.class).scope());
        if (!source.key().equals(key)) throw new IllegalArgumentException("Record key mismatch");
        return data;
    }

    private static LedgerImport prepare(Path root, String digest, boolean empty) throws Exception {
        var plan = scan(root);
        if (!plan.hash().equals(digest) || plan.entries().isEmpty() != empty)
            throw new IllegalArgumentException("Approval and snapshot do not match");
        var records = plan.entries().stream()
                .map(source -> new LedgerImport.Record(source.receipt(), source.kind(), source.key(), () -> read(source)))
                .toList();
        return new LedgerImport(plan.hash(), records, plan.rateLimit(), () -> {
            if (!scan(root).equals(plan)) throw new IllegalArgumentException("Snapshot changed");
        });
    }

    public static void apply(JdbcLedger store, Path root, String digest, boolean empty) throws Exception {
        prepare(root, digest, empty).apply(store);
    }

    public static void main(String[] args) {
        try {
            if (args.length == 2 && "inspect".equals(args[0])) {
                var plan = inspect(Path.of(args[1]));
                System.out.printf("bindings=%d receipts=%d sha256=%s%n", plan.bindings(), plan.receipts(), plan.hash());
            } else if (args.length == 3 && List.of("apply", "apply-empty").contains(args[0])) {
                var env = System.getenv();
                var db = McpSettings.fromOverrides(env).db();
                var options = new JdbcLedger.PoolOptions(
                        db.poolSize(), db.minIdle(), db.connectionTimeoutMs(),
                        db.validationTimeoutMs(), db.idleTimeoutMs(), db.maxLifetimeMs(),
                        db.initializationFailTimeoutMs(), db.socketTimeoutMs(),
                        db.statementTimeoutSeconds(), db.maxPageSize(), db.insertBatch());
                prepare(Path.of(args[1]), args[2], args[0].equals("apply-empty")).apply(env, options);
                System.out.println("MCP migration verified");
            } else throw new IllegalArgumentException();
        } catch (Exception failed) {
            System.err.println("MCP migration not confirmed. Check snapshot and target before retrying.");
            System.exit(1);
        }
    }
}
