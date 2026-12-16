package io.agentstudio.mcp.storage;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Atomic target import. The migration layer owns file formats and gateway validation. */
public final class LedgerImport {
    @FunctionalInterface public interface Reader { ObjectNode read() throws Exception; }
    @FunctionalInterface public interface Verification { void check() throws Exception; }
    public record Record(boolean receipt, String kind, String key, Reader reader) {}

    private final String digest;
    private final List<Record> records;
    private final Verification verifySource;

    public LedgerImport(String digest, List<Record> records, Verification verifySource) {
        if (!digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
        this.digest = digest;
        this.records = List.copyOf(records);
        this.verifySource = Objects.requireNonNull(verifySource);
    }

    public void apply(Map<String, String> env) {
        try (var store = JdbcLedger.connect(env)) {
            apply(store);
        }
    }

    public void apply(JdbcLedger store) {
        long receipts = records.stream().filter(Record::receipt).count();
        store.transaction(c -> {
            try (var claim = c.prepareStatement("INSERT INTO mcp_cutover "
                    + "(id,schema_version,source_sha256,binding_count,receipt_count) VALUES (?,1,?,?,?)")) {
                claim.setLong(1, store.nextId());
                claim.setString(2, digest);
                claim.setLong(3, records.size() - receipts);
                claim.setLong(4, receipts);
                claim.executeUpdate();
            }
            for (String table : List.of("mcp_binding", "mcp_receipt", "mcp_value")) {
                try (var stmt = c.createStatement(); var rows = stmt.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                    if (rows.next()) throw new IllegalArgumentException("Nonempty target");
                }
            }
            for (var record : records) {
                ObjectNode data = record.reader().read();
                if (!store.insert(c, record.receipt(), record.kind(), record.key(), data)
                        || !data.equals(store.read(c, record.receipt(), record.kind(), record.key())))
                    throw new IllegalArgumentException("Failed target verification");
            }
            verifySource.check();
            return null;
        });
        store.verify(digest);
    }
}
