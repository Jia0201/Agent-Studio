package io.agentstudio.observability.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DynamicTableNameInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentstudio.observability.config.ObservabilityProperties;
import java.sql.Connection;
import java.util.function.Function;
import javax.sql.DataSource;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Configures HikariCP + MyBatis-Plus 3.5.12 + mybatis-spring (SpringManagedTransactionFactory
 * + SqlSessionTemplate) with dynamic 100-shard table routing and pagination.
 */
@Configuration
@EnableTransactionManagement
public class ObservabilityOrmConfig {
    @Bean(destroyMethod = "close")
    public DataSource dataSource(ObservabilityProperties properties) {
        ObservabilityProperties.Db db = properties.getDb();
        HikariConfig config = new HikariConfig();
        config.setPoolName("studio-observability-pool");
        config.setJdbcUrl(properties.getDbUrl());
        config.setUsername(properties.getDbUser());
        config.setPassword(properties.getDbPassword());
        config.setMaximumPoolSize(db.getPoolSize());
        config.setMinimumIdle(db.getMinIdle());
        config.setConnectionTimeout(db.getConnectionTimeoutMs());
        config.setValidationTimeout(db.getValidationTimeoutMs());
        config.setIdleTimeout(db.getIdleTimeoutMs());
        config.setMaxLifetime(db.getMaxLifetimeMs());
        config.setInitializationFailTimeout(db.getInitializationFailTimeoutMs());
        if (db.getLeakDetectionThresholdMs() > 0L) {
            config.setLeakDetectionThreshold(db.getLeakDetectionThresholdMs());
        }
        config.setAutoCommit(true);
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        config.addDataSourceProperty("useLocalSessionState", "true");
        config.addDataSourceProperty("elideSetAutoCommits", "true");
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        HikariDataSource ds = new HikariDataSource(config);
        try (Connection connection = ds.getConnection()) {
            ObservationSchema.verify(connection, properties);
            return ds;
        } catch (Exception error) {
            ds.close();
            throw new IllegalStateException("Observability MySQL schema verification failed");
        }
    }

    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    public SqlSessionFactory sqlSessionFactory(DataSource dataSource, ObservabilityProperties properties) {
        ObservabilityProperties.Db db = properties.getDb();
        MybatisConfiguration config = new MybatisConfiguration(
                new Environment("observability", new SpringManagedTransactionFactory(), dataSource));
        // Never emit SQL parameter values or telemetry payloads into logs.
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(db.getStatementTimeoutSeconds());

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        DynamicTableNameInnerInterceptor shardingInterceptor = new DynamicTableNameInnerInterceptor(
                (sql, tableName) -> DetailSharding.LOGICAL_DETAIL_TABLE.equals(tableName)
                        ? DetailSharding.currentShardTable()
                        : tableName);
        interceptor.addInnerInterceptor(shardingInterceptor);

        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(db.getMaxPageSize());
        interceptor.addInnerInterceptor(pagination);
        config.addInterceptor(interceptor);

        config.addMapper(ObsMappers.ObsTraceKeyMapper.class);
        config.addMapper(ObsMappers.ObsTraceMapper.class);
        config.addMapper(ObsMappers.ObsTraceToolMapper.class);
        config.addMapper(ObsMappers.ObsSpanStatMapper.class);
        config.addMapper(ObsMappers.ObsEvaluationMapper.class);
        config.addMapper(ObsMappers.ObsAnomalyMapper.class);
        config.addMapper(ObsMappers.ObsDetailMapper.class);
        config.addMapper(ObsMappers.ObsAlertRuleMapper.class);
        config.addMapper(ObsMappers.ObsAlertMapper.class);
        config.addMapper(ObsMappers.ObsAlertNotificationMapper.class);
        config.addMapper(ObsMappers.ObsAlertAuditMapper.class);

        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    @Bean
    public SqlSessionTemplate sqlSessionTemplate(SqlSessionFactory sqlSessionFactory) {
        return new SqlSessionTemplate(sqlSessionFactory);
    }

    @Bean
    public ObsOrm obsOrm(SqlSessionTemplate sqlSessionTemplate) {
        return new ObsOrm(sqlSessionTemplate);
    }

    public static final class ObsOrm {
        private final SqlSessionTemplate sessions;

        public ObsOrm(SqlSessionTemplate sessions) {
            this.sessions = sessions;
        }

        public <T> T withSession(Function<SqlSession, T> action) {
            return action.apply(sessions);
        }

        public void runSession(java.util.function.Consumer<SqlSession> action) {
            action.accept(sessions);
        }

        public boolean ready() {
            try {
                sessions.getMapper(ObsMappers.ObsTraceKeyMapper.class).ping();
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
