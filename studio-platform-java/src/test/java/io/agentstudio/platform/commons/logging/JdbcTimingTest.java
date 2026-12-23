package io.agentstudio.platform.commons.logging;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformOrm;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.List;
import java.util.UUID;

class JdbcTimingTest {
    @Test
    void replyCountsBelongOnlyToTheCurrentRequest() {
        try (var surrounding = JdbcTiming.begin()) {
            try (var request = JdbcTiming.begin()) {
                assertFalse(request.fields().contains("replyPreviewChars"));
                JdbcTiming.recordReplyCounts(3, 0);
                assertTrue(request.fields().endsWith(" replyPreviewChars=3 deltaCount=0"));
            }
            assertFalse(surrounding.fields().contains("replyPreviewChars"));
            assertFalse(surrounding.fields().contains("deltaCount"));
        }
    }

    private static JdbcDataSource source() {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:private-db-" + UUID.randomUUID() + ";MODE=MySQL");
        return source;
    }

    @Test
    void debugCheckpointsReportOnlyLocalCountsAndTimes() throws Exception {
        try (var timing = JdbcTiming.begin()) {
            JdbcTiming.mark(JdbcTiming.TurnPhase.CLAIM);
            assertFalse(timing.fields().contains("turnPhases"));
            JdbcTiming.mark(JdbcTiming.TurnPhase.AUTH);
            try (var connection = JdbcTiming.borrow(source()); var statement = connection.createStatement()) {
                statement.execute("SELECT 'sensitive'");
                statement.execute("SELECT 2");
                JdbcTiming.mark(JdbcTiming.TurnPhase.VALIDATE);
                statement.execute("SELECT 3");
                JdbcTiming.mark(JdbcTiming.TurnPhase.RESUME);
            }
            assertTrue(timing.fields().matches(".*turnPhasesMsSql=AUTH:[0-9]+/0,VALIDATE:[0-9]+/2,RESUME:[0-9]+/1"));
            assertFalse(timing.fields().contains("sensitive"));
        }
    }

    @Test
    void savePhasesSeparateDriverMethodsFromTransactionsAndNeverCollectParameters() throws Exception {
        try (var timing = JdbcTiming.begin();
                var connection = JdbcTiming.borrow(source());
                var statement = connection.createStatement()) {
            JdbcTiming.savePhase(JdbcTiming.SavePhase.WRITE);
            assertFalse(timing.fields().contains("agentSave"));
            statement.executeQuery("SELECT 'private'").close();
            JdbcTiming.beginAgentSave();
            statement.execute("CREATE TABLE fixture (n INT)");
            JdbcTiming.savePhase(JdbcTiming.SavePhase.WRITE);
            connection.setAutoCommit(false);
            statement.executeUpdate("INSERT INTO fixture VALUES (1)");
            statement.executeLargeUpdate("INSERT INTO fixture VALUES (2)");
            statement.addBatch("INSERT INTO fixture VALUES (3)");
            statement.addBatch("INSERT INTO fixture VALUES (4)");
            statement.executeBatch();
            statement.addBatch("INSERT INTO fixture VALUES (5)");
            statement.executeLargeBatch();
            JdbcTiming.savePhase(JdbcTiming.SavePhase.COMMIT);
            connection.commit();
            JdbcTiming.finishAgentSave();
            var fields = timing.fields();
            assertTrue(fields.matches(".*agentSavePhasesUsQWBO=AUTH:[0-9]+/1/0/0/0,REQUEST:[0-9]+/0/0/0/1,"
                    + "WRITE:[0-9]+/0/2/2/0,COMMIT:[0-9]+/0/0/0/0"));
            assertTrue(fields.contains("dbCommitAttempts=1 dbRollbackAttempts=0 "));
            assertEquals(6, timing.statements());
            assertFalse(fields.contains("private"));
            assertFalse(fields.contains("fixture"));
        }
    }

    @Test
    void returnsTheSamePhysicalConnectionToThePoolAfterAnAbortedTransaction() throws Exception {
        var source = source();
        var config = new HikariConfig();
        config.setDataSource(source);
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        try (var keep = source.getConnection();
                var pool = new HikariDataSource(config);
                var timing = JdbcTiming.begin()) {
            var db = new Jdbc(pool);
            Jdbc.Work<Long> session =
                    c -> Jdbc.number(Jdbc.one(c, "SELECT SESSION_ID() AS n"), "n");
            long first = db.read(session);
            for (int i = 0; i < 12; i++) assertEquals(first, db.read(session));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            db.tx(
                                    c -> {
                                        session.run(c);
                                        throw new IllegalStateException("controlled");
                                    }));
            assertEquals(first, db.tx(session));
            assertEquals(15, timing.borrows());
            assertEquals(15, timing.statements());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(1, pool.getHikariPoolMXBean().getIdleConnections());
            assertEquals(0, pool.getHikariPoolMXBean().getThreadsAwaitingConnection());
        }
    }

    @Test
    void reportsPoolTimeoutSeparatelyFromExecutionFailure() throws Exception {
        var config = new HikariConfig();
        config.setDataSource(source());
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(250);
        try (var pool = new HikariDataSource(config);
                var held = pool.getConnection();
                var timing = JdbcTiming.begin()) {
            var db = new Jdbc(pool);
            assertThrows(SQLTransientConnectionException.class, db::connection);
            var fields = timing.fields();
            assertTrue(fields.contains("dbBorrows=0 dbBorrowFailures=1 "));
            assertTrue(fields.contains("dbStatements=0 dbStatementFailures=0 "));
            assertTrue(fields.contains("dbPoolActive=1 "));
            assertTrue(fields.contains("dbPoolMax=1"));
            long wait = Long.parseLong(fields.split("dbAcquireMs=")[1].split(" ")[0]);
            assertTrue(wait >= 200);
            assertFalse(fields.contains("private"));
        }
    }

    @Test
    void failurePreservesExceptionAndRecordsRollbackWithoutSqlOrBindings() throws Exception {
        var db = new Jdbc(source());
        try (var timing = JdbcTiming.begin()) {
            db.tx(c -> Jdbc.one(c, "SELECT ? AS private_column", "private-value"));
            var failure =
                    assertThrows(
                            SQLException.class, () -> db.tx(c -> Jdbc.one(c, "SELECT 1 / ?", 0)));
            assertEquals("22012", failure.getSQLState());
            String fields = timing.fields();
            assertTrue(fields.contains("dbBorrows=2 dbBorrowFailures=0 "));
            assertTrue(fields.contains("dbStatements=2 dbStatementFailures=1 "));
            assertTrue(fields.contains("dbCommitAttempts=1 dbRollbackAttempts=1 "));
            assertTrue(fields.contains("dbHeldMs="));
            assertTrue(fields.contains("dbSqlMs="));
            assertTrue(fields.contains("dbTransactionMs="));
            assertFalse(fields.contains("private"));
            assertFalse(fields.contains("SELECT"));
            assertFalse(fields.contains("22012"));
        }
        try (var connection = db.connection()) {
            assertFalse(Proxy.isProxyClass(connection.getClass()));
        }
    }

    @Test
    void countsMybatisAndBatchExecutionsExactlyOnceAndRestoresOuterScope() throws Exception {
        var db = new Jdbc(source());
        try (var timing = JdbcTiming.begin();
                var connection = db.connection()) {
            try (var statement = connection.createStatement()) {
                assertSame(connection, statement.getConnection());
                assertSame(connection, connection.unwrap(Connection.class));
                statement.execute("CREATE TABLE fixture (n INT)");
            }
            try (var batch = connection.prepareStatement("INSERT INTO fixture VALUES (?)")) {
                for (int n = 1; n <= 2; n++) {
                    batch.setInt(1, n);
                    batch.addBatch();
                }
                assertEquals(2, batch.executeBatch().length);
                assertFalse(batch.toString().contains("INSERT"));
            }
            try (var inner = JdbcTiming.begin()) {
                assertTrue(inner.fields().contains("dbBorrows=0 "));
            }
            assertEquals(
                    1, db.read(c -> PlatformOrm.page(c, "SELECT 1 AS n", List.of(), 0, 1)).size());
            assertTrue(timing.fields().contains("dbBorrows=2 "));
            assertTrue(timing.fields().contains("dbStatements=3 "));
        }
    }
}
