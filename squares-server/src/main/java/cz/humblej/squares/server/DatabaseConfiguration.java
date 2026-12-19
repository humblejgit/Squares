package cz.humblej.squares.server;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class DatabaseConfiguration {
    // Config data and test overrides are available before DataSource and Flyway are created.
    @Bean
    static BeanFactoryPostProcessor requireDatabasePassword(Environment environment) {
        return factory -> {
            String password = Binder.get(environment)
                    .bind("spring.datasource.password", String.class).orElse("");
            if (password.isBlank()) {
                throw new IllegalStateException("Missing or blank spring.datasource.password. "
                        + "Configure SQUARES_DATABASE_PASSWORD or a configtree secret.");
            }
        };
    }
}
