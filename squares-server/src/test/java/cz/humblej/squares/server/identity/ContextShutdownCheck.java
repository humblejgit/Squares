package cz.humblej.squares.server.identity;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Register before SpringExtension so our afterAll runs after Spring's cleanup,
 * while JUnit still owns the class-scoped PostgreSQL container.
 */
final class ContextShutdownCheck implements BeforeEachCallback, AfterAllCallback {
    private ConfigurableApplicationContext context;
    private HikariDataSource pool;
    private ScheduledThreadPoolExecutor scheduler;

    @Override
    public void beforeEach(ExtensionContext test) {
        if (context == null) {
            context = (ConfigurableApplicationContext) SpringExtension.getApplicationContext(test);
            pool = context.getBean(HikariDataSource.class);
            scheduler = context.getBean(ThreadPoolTaskScheduler.class).getScheduledThreadPoolExecutor();
        }
    }

    @Override
    public void afterAll(ExtensionContext test) throws InterruptedException {
        if (context != null) {
            assertFalse(context.isActive(), "Spring context outlived its test class");
            assertTrue(pool.isClosed(), "Connection pool still open before PostgreSQL shutdown");
            assertTrue(scheduler.isShutdown() && scheduler.awaitTermination(5, TimeUnit.SECONDS),
                    "Scheduled work still active before PostgreSQL shutdown");
        }
    }
}
