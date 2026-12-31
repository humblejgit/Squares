package cz.humblej.squares.server.identity;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import cz.humblej.identity.server.IdentityService;
import cz.humblej.identity.server.ResolvedIdentity;

@Service
class ProfileService {
    private final ProfileRepository repository;
    private final IdentityService identityService;
    private final Clock clock;
    private final HandleRegistry handles;

    ProfileService(ProfileRepository repository, IdentityService identityService, Clock clock, HandleRegistry handles) {
        this.repository = repository;
        this.identityService = identityService;
        this.clock = clock;
        this.handles = handles;
    }

    PublicPlayerResponse getProfile(Jwt jwt) {
        return identityService.withIdentity(jwt, identity -> repository.findPlayer(identity.playerId())
                .map(PublicPlayerResponse::from).orElse(null));
    }

    ProfileMutation putProfile(Jwt jwt, PutProfileRequest request) {
        return identityService.withIdentity(jwt, identity -> putProfile(identity, request));
    }

    private ProfileMutation putProfile(ResolvedIdentity identity, PutProfileRequest request) {
        PlayerRecord existing = repository.lockPlayer(identity.playerId()).orElse(null);
        String handle = handles.assign(request.handle(), existing == null ? null : existing.handle());

        if (existing != null
                && Objects.equals(existing.handle(), handle)
                && Objects.equals(existing.displayName(), request.displayName())) {
            return new ProfileMutation(PublicPlayerResponse.from(existing), false);
        }

        Instant now = Instant.now(clock);
        PlayerRecord saved = existing == null
                ? repository.insertPlayer(identity.playerId(), handle, handle, request.displayName(), now)
                : repository.updatePlayer(identity.playerId(), handle, handle, request.displayName(), now);
        return new ProfileMutation(PublicPlayerResponse.from(saved), existing == null);
    }
}
