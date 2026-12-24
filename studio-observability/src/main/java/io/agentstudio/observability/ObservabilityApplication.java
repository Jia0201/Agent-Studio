package io.agentstudio.observability;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.persistence.ObservationSchema;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;

@SpringBootApplication
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ObservabilityApplication {
    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--init-schema")) {
            if (args.length != 1) throw new IllegalArgumentException("Use --init-schema alone");
            try {
                StandardEnvironment env = new StandardEnvironment();
                ConfigDataEnvironmentPostProcessor.applyTo(env);
                ObservabilityProperties props = Binder.get(env)
                        .bind("studio.obs", ObservabilityProperties.class)
                        .orElseGet(ObservabilityProperties::new);
                ObservationSchema.initializeEmptyTestDatabase(props);
                System.out.println("Observability MySQL schema created and verified (110 tables)");
            } catch (Exception error) {
                // Driver errors can contain addresses and account information.
                throw new IllegalStateException("Observability schema initialization failed. "
                        + "Check the test configuration and empty database before retrying.");
            }
            return;
        }
        SpringApplication.run(ObservabilityApplication.class, args);
    }
}
