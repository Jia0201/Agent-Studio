package io.agentstudio.eval.bootstrap;

import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.engine.ExperimentEngine;
import io.agentstudio.eval.engine.GraderEngine;
import io.agentstudio.eval.engine.RunnerEngine;
import io.agentstudio.eval.engine.SkillEvalEngine;
import io.agentstudio.eval.engine.TelemetryEmitter;
import io.agentstudio.eval.engine.TemplateCatalog;
import io.agentstudio.eval.http.EvalHttpHandler;
import io.agentstudio.eval.http.EvalServer;
import io.agentstudio.eval.persistence.EvalIds;
import io.agentstudio.eval.persistence.EvalOrm;
import io.agentstudio.eval.persistence.EvalRepository;
import io.agentstudio.eval.persistence.EvalSchemaInitializer;
import io.agentstudio.eval.security.EvalAccessGuard;

import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.io.IOException;

/**
 * Self-contained Spring Boot module configuration for studio-eval-java.
 * The evaluation pool always uses its own connection settings, including when imported by a host.
 */
@Configuration(proxyBeanMethods = false)
public class EvalModuleConfiguration {

    @Bean
    public EvalProperties evalProperties(ConfigurableEnvironment environment) {
        EvalProperties props = new EvalProperties(environment);
        props.validateDeployment();
        EvalIds.configure(props.snowflakeNode());
        return props;
    }

    @Bean(destroyMethod = "close")
    public HikariDataSource evalDataSource(EvalProperties props) throws Exception {
        return EvalSchemaInitializer.openDatabase(props);
    }

    @Bean
    public SqlSessionFactory evalSqlSessionFactory(
            @Qualifier("evalDataSource") DataSource dataSource, EvalProperties props) throws Exception {
        EvalSchemaInitializer.verifyTables(dataSource);
        return EvalOrm.sessionFactory(dataSource, props.database());
    }

    @Bean
    public SqlSessionTemplate evalSqlSession(@Qualifier("evalSqlSessionFactory") SqlSessionFactory factory) {
        return new SqlSessionTemplate(factory);
    }

    @Bean
    public DataSourceTransactionManager evalTransactionManager(@Qualifier("evalDataSource") DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    public EvalOrm evalOrm(@Qualifier("evalSqlSession") SqlSessionTemplate sessions,
            @Qualifier("evalTransactionManager") DataSourceTransactionManager transactions, EvalProperties props) {
        return new EvalOrm(sessions, transactions, props.database());
    }

    @Bean
    public EvalRepository evalRepository(@Qualifier("evalDataSource") DataSource dataSource, EvalOrm orm) {
        return new EvalRepository(dataSource, orm);
    }

    @Bean
    public EvalAccessGuard evalAccessGuard(EvalProperties props) {
        return new EvalAccessGuard(props.authTokenSha256(), props.production(),
                props.trustedIngressAddresses());
    }

    @Bean
    public TelemetryEmitter evalTelemetryEmitter(EvalProperties props) {
        return new TelemetryEmitter(props);
    }

    @Bean
    public GraderEngine evalGraderEngine(EvalProperties props) {
        return new GraderEngine(props);
    }

    @Bean
    public RunnerEngine evalRunnerEngine(TelemetryEmitter telemetry, EvalProperties props) {
        return new RunnerEngine(telemetry, props.clients());
    }

    @Bean
    public ExperimentEngine evalExperimentEngine(
            EvalRepository repository,
            RunnerEngine runner,
            GraderEngine grader,
            TelemetryEmitter telemetry) {
        return new ExperimentEngine(repository, runner, grader, telemetry);
    }

    @Bean
    public SkillEvalEngine evalSkillEvalEngine(EvalRepository repository, TelemetryEmitter telemetry) {
        return new SkillEvalEngine(repository, telemetry);
    }

    @Bean
    public TemplateCatalog evalTemplateCatalog() {
        return new TemplateCatalog();
    }

    @Bean
    public EvalHttpHandler evalHttpHandler(
            EvalProperties props,
            EvalAccessGuard guard,
            EvalRepository repository,
            GraderEngine grader,
            ExperimentEngine experimentEngine,
            SkillEvalEngine skillEvalEngine,
            TemplateCatalog templateCatalog,
            TelemetryEmitter telemetry) {
        return new EvalHttpHandler(
                props,
                guard,
                repository,
                grader,
                experimentEngine,
                skillEvalEngine,
                templateCatalog,
                telemetry);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(EvalServer.class)
    public EvalServer evalServer(EvalProperties props, EvalHttpHandler handler) throws IOException {
        return new EvalServer(props, handler);
    }
}
