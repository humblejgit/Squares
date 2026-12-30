package cz.humblej.squares.server.leaderboard;

import java.util.List;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1")
public class LeaderboardController {
    private final LeaderboardService service;

    LeaderboardController(LeaderboardService service) {
        this.service = service;
    }

    private static final MediaType RANGES =
            MediaType.parseMediaType("application/vnd.squares.leaderboard-ranges+json");

    @GetMapping("/leaderboards/casual")
    public ResponseEntity<?> getCasualLeaderboard(
            @RequestParam(name = "limit", defaultValue = "50")
            @Min(1) @Max(100) int limit,
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestHeader HttpHeaders headers, HttpServletResponse response) {
        MediaType type = representation(headers, response);
        if (type == null) return ResponseEntity.status(406).build();
        return ResponseEntity.ok().contentType(type).body(service.getCasualPage(limit, cursor, type == RANGES));
    }

    @GetMapping("/me/leaderboards/casual")
    public ResponseEntity<?> getMyCasualLeaderboardEntry(
            @AuthenticationPrincipal Jwt jwt, @RequestHeader HttpHeaders headers, HttpServletResponse response) {
        MediaType type = representation(headers, response);
        if (type == null) return ResponseEntity.status(406).build();
        var entry = service.getMyCasualEntry(jwt, type == RANGES);
        if (entry.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(type).body(entry.get());
    }

    // Only an explicit vendor type opts in. A specific q=0 overrides a wildcard.
    private static MediaType representation(HttpHeaders headers, HttpServletResponse response) {
        response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT);
        List<MediaType> accept;
        try {
            accept = headers.getAccept();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (accept.isEmpty()) return MediaType.APPLICATION_JSON;
        double ranges = -1;
        double json = -1;
        int specificity = -1;
        for (MediaType candidate : accept) {
            if (candidate.equalsTypeAndSubtype(RANGES)) {
                ranges = Math.max(ranges, candidate.getQualityValue());
            } else if (candidate.includes(MediaType.APPLICATION_JSON)) {
                int level = candidate.isWildcardType() ? 0 : candidate.isWildcardSubtype() ? 1 : 2;
                if (level > specificity) json = -1;
                if (level >= specificity) {
                    specificity = level;
                    json = Math.max(json, candidate.getQualityValue());
                }
            }
        }
        if (ranges > 0 && (ranges > json || (ranges == json && specificity < 2))) return RANGES;
        return json > 0 ? MediaType.APPLICATION_JSON : null;
    }
}
