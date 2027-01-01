package cz.humblej.squares.server.submission;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import static cz.humblej.squares.server.submission.HistoryComparison.Path.*;
import static cz.humblej.squares.server.submission.VersionedHistory.Decision.*;

/** Synthetic pre-acceptance references. Never derives a manifest from the database. */
public final class LockedComparison {
    private final jakarta.validation.Validator validator;
    private final ObjectMapper mapper;
    private final VersionedHistory codec;
    private final LockedGameHistory reader;
    private final JdbcTemplate db;
    private final Map<UUID, List<Proof>> ordinaryScope = new HashMap<>();

    public void expectOrdinary(Proof entry) {
        ordinaryScope.computeIfAbsent(entry.game(), ignored -> new ArrayList<>()).add(entry);
    }

    public LockedComparison(ApplicationContext context, ObjectMapper mapper, JdbcTemplate db) {
        this.validator = context.getBean(jakarta.validation.Validator.class);
        this.mapper = mapper;
        this.codec = new VersionedHistory(mapper, Map.of(1, "synthetic-3j-only"));
        this.reader = context.getBean(LockedGameHistory.class);
        this.db = db;
    }

    public record Proof(UUID game, UUID account, UUID player, UUID device, String raw, String semantic,
                        String seat, boolean network, Instant finish, int version) {
        public Proof fault(String field) {
            return new Proof(field.equals("GAME") ? UUID.randomUUID() : game,
                    field.equals("ACCOUNT") ? UUID.randomUUID() : account,
                    field.equals("PLAYER") ? UUID.randomUUID() : player,
                    field.equals("DEVICE") ? UUID.randomUUID() : device,
                    field.equals("RAW") ? "wrong" : raw, field.equals("SEMANTIC") ? "wrong" : semantic,
                    seat, network, finish, field.equals("VERSION") ? 2 : version);
        }
    }

    private static String hex(byte[] value) { return HexFormat.of().formatHex(value); }

    public Proof before(UUID id, UUID account, UUID player, UUID device, PutGameSubmissionRequest request) {
        return new Proof(id, account, player, device, hex(SubmissionFingerprint.hash(mapper.writeValueAsString(request))),
                hex(SubmissionFingerprint.semantic(request)), request.submittedBySeat().name(),
                request.mode().name().equals("NETWORK"), request.finishedAt().truncatedTo(ChronoUnit.MICROS), 1);
    }

    private record Slot(VersionedHistory.Binding binding, String packet, String seat) {}

    // No context, JDBC, DTO, source JSON or snapshot in this static reader.
    public static final class Replacement {
        private final VersionedHistory codec;
        private final Map<UUID, Slot> owners;
        private final Slot peer;
        private final int ordinary;

        private Replacement(VersionedHistory codec, Map<UUID, Slot> owners, Slot peer, int ordinary) {
            this.codec = codec;
            this.owners = Map.copyOf(owners);
            this.peer = peer;
            this.ordinary = ordinary;
        }

        public String decide(UUID owner, PutGameSubmissionRequest candidate) {
            Slot own = owners.get(owner);
            if (own == null && ordinary == 0) return "FIRST";
            if (own == null && (ordinary > 1 || peer.seat.equals(candidate.submittedBySeat().name()))) return "422";
            Slot slot = own == null ? peer : own;
            var decision = codec.compare(slot.binding, slot.packet, candidate).decision();
            if (decision == UNAVAILABLE) return "STOP";
            if (own != null) return decision == SAME ? "200" : "409";
            return decision == SAME && candidate.mode().name().equals("NETWORK") ? "MATCHED" : "CONFLICTED";
        }

        public Replacement withoutPacket(UUID player) {
            var broken = new HashMap<>(owners);
            Slot slot = owners.get(player);
            broken.put(player, new Slot(slot.binding, null, slot.seat));
            return new Replacement(codec, broken, peer, ordinary);
        }
    }

    public record Result(String reason, Replacement comparison) {}

    private Slot slot(UUID game, UUID owner, HistoryComparison.Path kind, byte[] hash, String json, String seat) {
        var binding = new VersionedHistory.Binding(game, owner, kind);
        var wire = codec.prepare(binding, 1, hash, json);
        if (wire == null) throw new IllegalStateException();
        return new Slot(binding, wire, seat);
    }

    private Result assess(LockedGameHistory.Source source, List<Proof> expected, List<Proof> supplied) {
        var owners = new HashMap<UUID, Slot>();
        Slot peer = null;
        var ordinary = source.submissions();
        var planned = ordinaryScope.getOrDefault(source.gameId(), List.of());
        if (ordinary.size() != planned.size() || ordinary.stream().anyMatch(row -> planned.stream().noneMatch(p ->
                p.player.equals(row.submittedByPlayerId()) && p.account.equals(row.submittedByAccountId())
                && p.device.equals(row.installationId()) && p.raw.equals(hex(row.payloadHash())))))
            return new Result("ORDINARY", null);
        var decoded = new HashMap<UUID, PutGameSubmissionRequest>();
        if (!ordinary.isEmpty()) {
            if (source.games().size() != 1) return new Result("MISSING_GAME", null);
            var game = source.games().getFirst();
            var first = ordinary.stream().filter(s -> s.receivedAt().equals(game.createdAt())).toList();
            if (first.size() != 1 || !planned.getFirst().player.equals(first.getFirst().submittedByPlayerId())) return new Result("FIRST", null);
            for (var row : ordinary) {
                PutGameSubmissionRequest dto;
                try {
                    dto = mapper.readValue(row.payload(), PutGameSubmissionRequest.class);
                } catch (tools.jackson.databind.exc.MismatchedInputException invalidBody) {
                    return new Result("BODY", null);
                }
                if (dto == null || !validator.validate(dto).isEmpty()
                        || dto.players().stream().anyMatch(java.util.Objects::isNull)
                        || dto.players().getFirst().seat() == dto.players().getLast().seat())
                    return new Result("BODY", null);
                decoded.put(row.submittedByPlayerId(), dto);
                if (!Arrays.equals(row.payloadHash(), SubmissionFingerprint.hash(mapper.writeValueAsString(dto))))
                    return new Result("BODY", null);
                if (!mapper.readTree(row.payload()).equals(mapper.readTree(mapper.writeValueAsString(dto))))
                    return new Result("BODY", null);
            }
            for (var row : ordinary) {
                var dto = decoded.get(row.submittedByPlayerId());
                String color = dto.submittedBySeat().name();
                owners.put(row.submittedByPlayerId(), slot(source.gameId(), row.submittedByPlayerId(), OWN,
                        row.payloadHash(), row.payload(), color));
                if (row != first.getFirst()) continue;
                String projection = HistoricalFormats.canonical(mapper, dto);
                if (!Arrays.equals(game.canonicalPayloadHash(), SubmissionFingerprint.hash(projection))
                        || !mapper.readTree(projection).equals(mapper.readTree(game.canonicalPayload())))
                    return new Result("CANONICAL", null);
                if (!dto.startedAt().truncatedTo(ChronoUnit.MICROS).equals(game.startedAt())
                        || !dto.finishedAt().truncatedTo(ChronoUnit.MICROS).equals(game.finishedAt())
                        || source.seats().size() != 2) return new Result("GAME", null);
                for (var p : dto.players()) {
                    // Mirror the conditional game_players upsert. Receipts never participate.
                    UUID expectedId = p.playerId() == null && p.playerType().name().equals("PROFILE")
                            ? ordinary.stream().filter(other -> other != row)
                                .flatMap(other -> decoded.get(other.submittedByPlayerId()).players().stream())
                                .filter(candidate -> candidate.seat() == p.seat() && candidate.playerId() != null)
                                .map(SubmittedPlayerRequest::playerId).findFirst().orElse(null)
                            : p.playerId();
                    if (source.seats().stream().noneMatch(s -> s.seat().equals(p.seat().name())
                            && s.playerType().equals(p.playerType().name())
                            && s.displayNameSnapshot().equals(p.displayNameSnapshot().trim())
                            && s.thinkingSeconds() == p.thinkingSeconds() && s.score() == p.score()
                            && s.outcome().equals(p.outcome().name())
                            && java.util.Objects.equals(expectedId, s.playerId())))
                        return new Result("SEAT", null);
                }
                peer = slot(source.gameId(), row.submittedByPlayerId(), PEER, game.canonicalPayloadHash(),
                        game.canonicalPayload(), color);
            }
        }
        if (ordinary.isEmpty() && (!source.games().isEmpty() || !source.seats().isEmpty()))
            return new Result("ORPHAN", null);
        if (!ordinary.isEmpty()) {
            var game = source.games().getFirst();
            String state = planned.getFirst().network ? "PENDING_PEER" : "ACCEPTED";
            String verification = "UNVERIFIED";
            if (ordinary.size() == 2) {
                var second = ordinary.stream().filter(r -> !r.submittedByPlayerId().equals(planned.getFirst().player))
                        .findFirst().orElseThrow();
                var input = decoded.get(second.submittedByPlayerId());
                var outcome = new Replacement(codec, Map.of(), peer, 1).decide(second.submittedByPlayerId(), input);
                if (!outcome.equals("MATCHED") && !outcome.equals("CONFLICTED")) return new Result("PAIR", null);
                state = outcome;
                verification = state.equals("MATCHED") ? "PEER_CONFIRMED" : "CONFLICTED";
            }
            if (game.ranked() || !game.verificationStatus().equals(verification)) return new Result("STATE", null);
            for (var row : ordinary) if (!row.status().equals(state)) return new Result("STATE", null);
        }
        var actual = new ArrayList<Proof>();
        for (var r : source.receipts()) {
            actual.add(new Proof(r.gameId(), r.submittedByAccountId(), r.submittedByPlayerId(), r.installationId(),
                    hex(r.payloadHash()), hex(r.semanticPayloadHash()), r.submittedBySeat(), r.network(), r.finishedAt(), 1));
            if (owners.containsKey(r.submittedByPlayerId())) return new Result("OVERLAP", null);
            owners.put(r.submittedByPlayerId(), slot(source.gameId(), r.submittedByPlayerId(), RECEIPT,
                    r.semanticPayloadHash(), null, r.submittedBySeat()));
        }
        var prepared = new Replacement(codec, owners, peer, ordinary.size());
        for (var proof : supplied) {
            if (proof.version != 1) return new Result("VERSION", prepared);
            if (!expected.contains(proof)) return new Result("BINDING", prepared);
            // Object identity models custody of the original external witness, not a wire format.
            if (expected.stream().noneMatch(p -> p == proof)) return new Result("COPY", prepared);
        }
        if (expected.size() != actual.size() || !actual.containsAll(expected) || !expected.containsAll(actual))
            return new Result("SCOPE", prepared);
        if (supplied.size() != expected.size() || !supplied.containsAll(expected))
            return new Result("PROOF", prepared);
        return new Result("READY", prepared);
    }

    public Result inspect(UUID game, long revision, List<Proof> expected, List<Proof> supplied, boolean rollback) {
        var result = new AtomicReference<Result>();
        var inserted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            reader.process(game, revision, source -> {
                Result checked = assess(source, expected, supplied);
                result.set(checked);
                if (!checked.reason.equals("READY")) return;
                int changed = db.update("""
                        INSERT INTO lab.used SELECT ?,?,pg_backend_pid(),txid_current()
                        WHERE NOT EXISTS (SELECT FROM lab.used WHERE game=? AND generation=?)
                        """, game, revision, game, revision);
                if (rollback) {
                    if (changed != 1) throw new AssertionError("Expected new marker");
                    inserted.set(true);
                    throw new IllegalStateException();
                }
            });
            return result.get();
        } catch (LockedGameHistory.Rejected rejected) {
            if (rollback && inserted.get() && rejected.reason == LockedGameHistory.Failure.PROCESSING)
                return new Result("ROLLBACK", null);
            if (rejected.reason == LockedGameHistory.Failure.STALE) return new Result("STALE", null);
            throw rejected;
        }
    }
}
