package cz.humblej.identity.server;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdentityService {
    private static final Logger LOG = LoggerFactory.getLogger(IdentityService.class);
    private final TransactionTemplate operations;
    private final IdentityRepository repository;
    private final AccountProvisioningService accountProvisioning;
    private final Clock clock;

    IdentityService(
            IdentityRepository repository,
            AccountProvisioningService accountProvisioning,
            Clock clock, PlatformTransactionManager transactions) {
        this.operations = new TransactionTemplate(transactions);
        this.repository = repository;
        this.accountProvisioning = accountProvisioning;
        this.clock = clock;
    }

    public MeResponse getMe(Jwt jwt) {
        ResolvedIdentity identity = resolveIdentity(jwt);
        return new MeResponse(identity.accountStatus(), identity.playerId(), identity.accountCreatedAt());
    }

    public ResolvedIdentity resolveIdentity(Jwt jwt) {
        return withIdentity(jwt, Function.identity());
    }

    public ResolvedIdentity resolveIdentityForUpdate(Jwt jwt) {
        return resolveIdentity(jwt);
    }

    // Provision first, without suspending a transaction that already holds a pool slot.
    // The following transaction owns the account lock through the entire personal operation.
    public <T> T withIdentity(Jwt jwt, Function<ResolvedIdentity, T> operation) {
        UUID id = accountProvisioning.resolveAccount(jwt).accountId();
        Supplier<T> outcome = operations.execute(tx -> {
            AccountRecord account = repository.lockAccount(id)
                    .orElseThrow(() -> AccountAccessException.forStatus(null));
            String decision = repository.expireAccount(id);
            boolean expired = checkDecision(account, decision);

            // Only expiration survives a failed operation. Roll back lazy player
            // creation and business writes, then propagate the original error after commit.
            Object savepoint = expired ? tx.createSavepoint() : null;
            try {
                PlayerIdentityRecord player = repository.findPlayerIdentity(id)
                        .orElseGet(() -> repository.insertPlayerIdentity(
                                UUID.randomUUID(), id, Instant.now(clock)));
                T result = operation.apply(new ResolvedIdentity(id, "ACTIVE", player.playerId(), account.createdAt()));
                return () -> result;
            } catch (RuntimeException failure) {
                if (!expired) {
                    throw failure;
                }
                tx.rollbackToSavepoint(savepoint);
                return () -> { throw failure; };
            }
        });
        return outcome.get();
    }

    static boolean checkDecision(AccountRecord account, String decision) {
        if ("EXPIRED".equals(decision) && "BLOCKED".equals(account.status())) {
            return true;
        }
        if ("INCONSISTENT".equals(decision)) {
            LOG.warn("Account status and block history disagree. Personal access denied.");
        }
        requireActive(account);
        if (!"ACTIVE".equals(decision)) {
            throw AccountAccessException.forStatus(null);
        }
        return false;
    }

    static AccountRecord requireActive(AccountRecord account) {
        if (account == null || !"ACTIVE".equals(account.status())) {
            throw AccountAccessException.forStatus(account == null ? null : account.status());
        }
        return account;
    }

    /**
     * Called inside withIdentity, after locking the account and before locking a game.
     * Only a missing registration returns false. A revoked pair always denies the PUT.
     */
    public boolean lockActiveInstallation(ResolvedIdentity identity, UUID installationId) {
        var revoked = repository.lockInstallationRevocation(identity.accountId(), installationId);
        if (revoked.orElse(false)) {
            throw AccountAccessException.installationRevoked();
        }
        return revoked.isPresent();
    }

    InstallationMutation putInstallation(
            Jwt jwt, UUID installationId, PutInstallationRequest request) {
        return withIdentity(jwt, identity -> putInstallation(identity, installationId, request));
    }

    private InstallationMutation putInstallation(
            ResolvedIdentity identity, UUID installationId, PutInstallationRequest request) {
        boolean registered = lockActiveInstallation(identity, installationId);
        Instant now = Instant.now(clock);
        InstallationRecord installation = registered
                ? repository.updateInstallation(identity.accountId(), installationId, request, now)
                : repository.insertInstallation(identity.accountId(), installationId, request, now);
        return new InstallationMutation(InstallationResponse.from(installation), !registered);
    }
}
