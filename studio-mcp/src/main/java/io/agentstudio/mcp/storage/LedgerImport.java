package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.mcp.storage.McpEntities.McpBindingRow;
import io.agentstudio.mcp.storage.McpEntities.McpCutoverRow;
import io.agentstudio.mcp.storage.McpEntities.McpReceiptRow;
import io.agentstudio.mcp.storage.McpEntities.McpValueRow;
import io.agentstudio.mcp.storage.McpMappers.McpBindingMapper;
import io.agentstudio.mcp.storage.McpMappers.McpCutoverMapper;
import io.agentstudio.mcp.storage.McpMappers.McpReceiptMapper;
import io.agentstudio.mcp.storage.McpMappers.McpValueMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Atomic target import via MyBatis-Plus. The migration layer owns file formats and gateway validation. */
public final class LedgerImport {
    @FunctionalInterface public interface Reader { ObjectNode read() throws Exception; }
    @FunctionalInterface public interface Verification { void check() throws Exception; }
    public record Record(boolean receipt, String kind, String key, Reader reader) {}

    private final String digest;
    private final List<Record> records;
    private final Verification verifySource;
    private final GatewayRateLimit.Policy policy;

    public LedgerImport(String digest, List<Record> records, GatewayRateLimit.Policy policy, Verification verifySource) {
        if (!digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
        this.digest = digest;
        this.policy = policy;
        this.records = List.copyOf(records);
        this.verifySource = Objects.requireNonNull(verifySource);
    }

    public void apply(Map<String, String> env) {
        apply(env, JdbcLedger.PoolOptions.defaults());
    }

    public void apply(Map<String, String> env, JdbcLedger.PoolOptions options) {
        try (var store = JdbcLedger.connect(env, options)) {
            apply(store);
        }
    }

    public void apply(JdbcLedger store) {
        long receipts = records.stream().filter(Record::receipt).count();
        store.transaction(session -> {
            McpCutoverRow cutover = new McpCutoverRow();
            cutover.setId(store.nextId());
            cutover.setSchemaVersion(1);
            cutover.setSourceSha256(digest);
            cutover.setBindingCount(records.size() - receipts);
            cutover.setReceiptCount(receipts);
            session.getMapper(McpCutoverMapper.class).insert(cutover);

            if (!session.getMapper(McpBindingMapper.class)
                    .selectPage(new Page<>(1, 1, false),
                            new LambdaQueryWrapper<McpBindingRow>().select(McpBindingRow::getId))
                    .getRecords().isEmpty()
                    || !session.getMapper(McpReceiptMapper.class)
                            .selectPage(new Page<>(1, 1, false),
                                    new LambdaQueryWrapper<McpReceiptRow>().select(McpReceiptRow::getId))
                            .getRecords().isEmpty()
                    || !session.getMapper(McpValueMapper.class)
                            .selectPage(new Page<>(1, 1, false),
                                    new LambdaQueryWrapper<McpValueRow>().select(McpValueRow::getId))
                            .getRecords().isEmpty()) {
                throw new IllegalArgumentException("Nonempty target");
            }
            if (policy != null && session.getMapper(McpMappers.RateLimitMapper.class)
                    .configure(0, policy.revision(), policy.requestsPerSecond()) != 1) {
                throw new IllegalArgumentException("Nonempty rate limit policy");
            }
            for (var record : records) {
                ObjectNode data = record.reader().read();
                if (!store.insert(session, record.receipt(), record.kind(), record.key(), data)
                        || !data.equals(store.read(session, record.receipt(), record.kind(), record.key())))
                    throw new IllegalArgumentException("Failed target verification");
            }
            verifySource.check();
            return null;
        });
        store.verify(digest);
    }
}
