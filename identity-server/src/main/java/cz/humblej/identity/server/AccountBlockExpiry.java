package cz.humblej.identity.server;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@EnableScheduling
public class AccountBlockExpiry {
    private static final Logger LOG = LoggerFactory.getLogger(AccountBlockExpiry.class);
    private static final String DELAY = "${humblej.identity.block-expiry-delay:PT1M}";
    private final JdbcTemplate jdbc;
    private final IdentityRepository repository;
    private final TransactionTemplate transaction;

    AccountBlockExpiry(JdbcTemplate jdbc, IdentityRepository repository, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.transaction = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString = DELAY, initialDelayString = DELAY)
    public void run() {
        try {
            expireBatch();
        } catch (RuntimeException failure) {
            LOG.error("Account block expiry batch failed. Will retry at the next interval.");
        }
    }

    public int expireBatch() {
        return transaction.execute(tx -> {
            // The cutoff selects candidates only. The function rechecks under the account lock.
            var accounts = jdbc.queryForList("""
                    SELECT a.account_id FROM account_blocks b JOIN accounts a USING (account_id)
                    WHERE a.status = 'BLOCKED' AND b.unblocked_at IS NULL
                      AND b.scheduled_end_at <= statement_timestamp()
                    ORDER BY b.scheduled_end_at, a.account_id
                    LIMIT 32 FOR UPDATE OF a SKIP LOCKED
                    """, UUID.class);
            int expired = 0;
            for (UUID id : accounts) {
                String decision = repository.expireAccount(id);
                if ("EXPIRED".equals(decision)) {
                    expired++;
                } else if ("INCONSISTENT".equals(decision)) {
                    LOG.warn("Account status and block history disagree. Expiry skipped.");
                }
            }
            return expired;
        });
    }
}
