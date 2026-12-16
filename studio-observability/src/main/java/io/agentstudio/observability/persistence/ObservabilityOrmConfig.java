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
import java.sql.Statement;
import java.util.Properties;
import java.util.function.Function;
import javax.sql.DataSource;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.managed.ManagedTransactionFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Configures HikariCP + MyBatis-Plus 3.5.12 ORM with dynamic 100-shard table routing
 * and aligns directly with the backend's observation SQL tables (core.sql, alerts.sql, detail.sql).
 */
@Configuration
@EnableTransactionManagement
public class ObservabilityOrmConfig {
    @Bean(destroyMethod = "close")
    public DataSource dataSource(ObservabilityProperties properties) {
        properties.afterPropertiesSet();
        HikariConfig config = new HikariConfig();
        config.setPoolName("studio-observability-pool");
        config.setJdbcUrl(properties.getDbUrl());
        config.setUsername(properties.getDbUser());
        config.setPassword(properties.getDbPassword());
        config.setMaximumPoolSize(16);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000L);
        config.setValidationTimeout(5_000L);
        config.setAutoCommit(true);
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
    public SqlSessionFactory sqlSessionFactory() {
        ManagedTransactionFactory txFactory = new ManagedTransactionFactory();
        Properties txProps = new Properties();
        txProps.setProperty("closeConnection", "false");
        txFactory.setProperties(txProps);

        MybatisConfiguration config = new MybatisConfiguration(
                new Environment("observability", txFactory, new UnpooledDataSource()));
        // Never emit SQL parameter values or telemetry payloads into logs.
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(15);

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        DynamicTableNameInnerInterceptor shardingInterceptor = new DynamicTableNameInnerInterceptor(
                (sql, tableName) -> DetailSharding.LOGICAL_DETAIL_TABLE.equals(tableName)
                        ? DetailSharding.currentShardTable()
                        : tableName);
        interceptor.addInnerInterceptor(shardingInterceptor);

        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(500L);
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
    public ObsOrm obsOrm(DataSource dataSource, SqlSessionFactory sqlSessionFactory) {
        return new ObsOrm(dataSource, sqlSessionFactory);
    }

    public static final class ObsOrm {
        private final DataSource dataSource;
        private final SqlSessionFactory sqlSessionFactory;

        public ObsOrm(DataSource dataSource, SqlSessionFactory sqlSessionFactory) {
            this.dataSource = dataSource;
            this.sqlSessionFactory = sqlSessionFactory;
        }

        public <T> T withSession(Function<SqlSession, T> action) {
            Connection conn = DataSourceUtils.getConnection(dataSource);
            try (SqlSession session = sqlSessionFactory.openSession(conn)) {
                return action.apply(session);
            } finally {
                DataSourceUtils.releaseConnection(conn, dataSource);
            }
        }

        public void runSession(java.util.function.Consumer<SqlSession> action) {
            withSession(session -> {
                action.accept(session);
                return null;
            });
        }

        public boolean ready() {
            return withSession(session -> {
                try (Statement stmt = session.getConnection().createStatement()) {
                    stmt.executeQuery("SELECT 1 FROM obs_trace_key WHERE 1 = 0").close();
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
        }
    }
}
