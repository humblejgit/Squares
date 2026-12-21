package cz.humblej.identity.server;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IdentityService {
    private final IdentityRepository repository;
    private final AccountProvisioningService accountProvisioning;
    private final Clock clock;

    IdentityService(
            IdentityRepository repository,
            AccountProvisioningService accountProvisioning,
            Clock clock) {
        this.repository = repository;
        this.accountProvisioning = accountProvisioning;
        this.clock = clock;
    }

    @Transactional
    public MeResponse getMe(Jwt jwt) {
        ResolvedIdentity identity = resolveIdentity(jwt);
        return new MeResponse(
                identity.accountStatus(),
                identity.playerId(),
                identity.accountCreatedAt());
    }

    @Transactional
    public ResolvedIdentity resolveIdentity(Jwt jwt) {
        // Provisioning commits independently. Only the outer transaction's locked
        // row authorizes this operation, including lazy player creation on reads.
        UUID accountId = accountProvisioning.resolveAccount(jwt).accountId();
        AccountRecord account = requireActive(repository.lockAccount(accountId).orElse(null));
        PlayerIdentityRecord player = repository.findPlayerIdentity(accountId)
                .orElseGet(() -> repository.insertPlayerIdentity(
                        UUID.randomUUID(), accountId, Instant.now(clock)));
        return new ResolvedIdentity(accountId, account.status(), player.playerId(), account.createdAt());
    }

    static AccountRecord requireActive(AccountRecord account) {
        if (account == null || !"ACTIVE".equals(account.status())) {
            throw AccountAccessException.forStatus(account == null ? null : account.status());
        }
        return account;
    }

    @Transactional
    public ResolvedIdentity resolveIdentityForUpdate(Jwt jwt) {
        return resolveIdentity(jwt);
    }

    @Transactional
    InstallationMutation putInstallation(
            Jwt jwt, UUID installationId, PutInstallationRequest request) {
        ResolvedIdentity identity = resolveIdentityForUpdate(jwt);
        InstallationRecord existing = repository
                .findInstallation(identity.accountId(), installationId)
                .orElse(null);
        Instant now = Instant.now(clock);
        InstallationRecord installation = existing == null
                ? repository.insertInstallation(identity.accountId(), installationId, request, now)
                : repository.updateInstallation(identity.accountId(), installationId, request, now);
        return new InstallationMutation(InstallationResponse.from(installation), existing == null);
    }
}
