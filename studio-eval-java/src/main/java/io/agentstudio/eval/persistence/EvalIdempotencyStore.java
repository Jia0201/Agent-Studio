package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.entity.EvalIdempotencyEntity;
import io.agentstudio.eval.persistence.mapper.EvalIdempotencyMapper;
import io.agentstudio.eval.security.EvalAccessGuard;

import org.apache.ibatis.session.SqlSession;
import org.springframework.dao.DataAccessException;

import java.util.function.Function;

/** Scoped idempotency receipt lookup and transactional replay for studio-eval-java. */
final class EvalIdempotencyStore {
    private final EvalOrm orm;
    private final EvalValues values;

    EvalIdempotencyStore(EvalOrm orm, EvalValues values) {
        this.orm = orm;
        this.values = values;
    }

    /**
     * A conflicting writer can win after the initial lookup. Only consult the committed receipt in
     * a fresh transaction; never repeat the write.
     */
    ObjectNode execute(
            EvalScope scope,
            String scopeKey,
            String key,
            String digest,
            Function<SqlSession, ObjectNode> action) {
        try {
            return orm.inTransaction(
                    session -> {
                        ObjectNode result = lookup(session, scope, scopeKey, key, digest);
                        return result == null ? action.apply(session) : result;
                    });
        } catch (DataAccessException | EvalApiException failure) {
            if (key == null
                    || key.isBlank()
                    || (failure instanceof EvalApiException api && api.status() != 412)) {
                throw failure;
            }
            ObjectNode winner = orm.read(s -> lookup(s, scope, scopeKey, key, digest));
            if (winner == null) throw failure;
            return winner;
        }
    }

    ObjectNode lookup(
            SqlSession session,
            EvalScope scope,
            String scopeKey,
            String requestKey,
            String digest) {
        if (requestKey == null || requestKey.isBlank()) return null;
        EvalIdempotencyEntity existing =
                session.getMapper(EvalIdempotencyMapper.class)
                        .selectOne(
                                new LambdaQueryWrapper<EvalIdempotencyEntity>()
                                        .eq(EvalIdempotencyEntity::getTenantId, scope.tenantId())
                                        .eq(EvalIdempotencyEntity::getSpaceId, scope.spaceId())
                                        .eq(EvalIdempotencyEntity::getUserId, scope.userId())
                                        .eq(EvalIdempotencyEntity::getScopeKey, scopeKey)
                                        .eq(
                                                EvalIdempotencyEntity::getRequestKey,
                                                EvalAccessGuard.sha256Hex(requestKey.trim())));
        if (existing == null) return null;
        if (!digest.equals(existing.getRequestDigest())) {
            throw new EvalApiException(
                    409, "Idempotency-Key reused with different request payload");
        }
        return values.read(session, scope, existing.getResponseRootId());
    }

    void store(
            SqlSession session,
            EvalScope scope,
            String scopeKey,
            String requestKey,
            String digest,
            long responseRootId,
            long nowMs) {
        if (requestKey == null || requestKey.isBlank()) return;
        EvalIdempotencyEntity row = new EvalIdempotencyEntity();
        row.setId(EvalIds.next());
        row.setTenantId(scope.tenantId());
        row.setSpaceId(scope.spaceId());
        row.setUserId(scope.userId());
        row.setScopeKey(scopeKey);
        row.setRequestKey(EvalAccessGuard.sha256Hex(requestKey.trim()));
        row.setRequestDigest(digest);
        row.setResponseRootId(responseRootId);
        row.setCreatedAtMs(nowMs);
        session.getMapper(EvalIdempotencyMapper.class).insert(row);
    }
}
