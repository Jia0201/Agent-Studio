package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;

import io.agentstudio.eval.persistence.mapper.EvalExperimentMapper;
import io.agentstudio.eval.persistence.mapper.EvalHumanReviewMapper;
import io.agentstudio.eval.persistence.mapper.EvalIdempotencyMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillRunMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteVersionMapper;
import io.agentstudio.eval.persistence.mapper.EvalValueMapper;

import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.util.Objects;
import java.util.function.Function;

import javax.sql.DataSource;

/**
 * MyBatis-Plus 3.5.12 ORM factory matching studio-platform-java conventions. Defensive rule:
 * disables SQL parameter logging via NoLoggingImpl so sensitive inputs or payloads can never leak
 * into application logs.
 */
public final class EvalOrm {
    private final SqlSessionFactory sqlSessionFactory;

    public EvalOrm(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        Environment env = new Environment("studio-eval", new JdbcTransactionFactory(), dataSource);
        MybatisConfiguration config = new MybatisConfiguration(env);
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(15);

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(500L);
        interceptor.addInnerInterceptor(pagination);
        config.addInterceptor(interceptor);

        config.addMapper(EvalSuiteMapper.class);
        config.addMapper(EvalSuiteVersionMapper.class);
        config.addMapper(EvalExperimentMapper.class);
        config.addMapper(EvalHumanReviewMapper.class);
        config.addMapper(EvalIdempotencyMapper.class);
        config.addMapper(EvalSkillSuiteMapper.class);
        config.addMapper(EvalSkillRunMapper.class);
        config.addMapper(EvalValueMapper.class);

        this.sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(config);
    }

    public <T> T read(Function<SqlSession, T> action) {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            return action.apply(session);
        }
    }

    public <T> T inTransaction(Function<SqlSession, T> action) {
        try (SqlSession session = sqlSessionFactory.openSession(false)) {
            try {
                T result = action.apply(session);
                session.commit(true);
                return result;
            } catch (RuntimeException | Error ex) {
                try {
                    session.rollback(true);
                } catch (Exception ignored) {
                    // Best-effort rollback
                }
                throw ex;
            }
        }
    }
}
