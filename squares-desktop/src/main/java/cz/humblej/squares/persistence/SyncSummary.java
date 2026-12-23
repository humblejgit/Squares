package cz.humblej.squares.persistence;

import java.time.Instant;

public final class SyncSummary {
    private final long ineligible;
    private final long deferred;
    private final long clockSkew;
    private final long manualPeer;
    private final Instant nextPeer;
    private final boolean needsReview;
    private final Instant nextRetry;
    private final long pending;
    private final long sending;
    private final long sent;
    private final long failed;
    private final long pendingPeer;
    private final long matched;
    private final long conflicted;

    public SyncSummary(long pending, long sending, long sent, long failed) {
        this(pending, sending, sent, failed, 0, 0, 0, null);
    }

    public SyncSummary(long pending, long sending, long sent, long failed,
                       long pendingPeer, long matched, long conflicted) {
        this(pending, sending, sent, failed, pendingPeer, matched, conflicted, null);
    }

    public SyncSummary(long pending, long sending, long sent, long failed,
                       long pendingPeer, long matched, long conflicted, Instant nextRetry) {
        this(pending, sending, sent, failed, pendingPeer, matched, conflicted, nextRetry, false, 0, 0, 0, 0, null);
    }

    public SyncSummary(long pending, long sending, long sent, long failed,
                long pendingPeer, long matched, long conflicted, Instant nextRetry, boolean needsReview,
                long ineligible, long deferred, long clockSkew, long manualPeer, Instant nextPeer) {
        this.ineligible = ineligible;
        this.deferred = deferred;
        this.clockSkew = clockSkew;
        this.manualPeer = manualPeer;
        this.nextPeer = nextPeer;
        this.needsReview = needsReview;
        this.nextRetry = nextRetry;
        this.pending = pending;
        this.sending = sending;
        this.sent = sent;
        this.failed = failed;
        this.pendingPeer = pendingPeer;
        this.matched = matched;
        this.conflicted = conflicted;
    }

    /** Subsets of sent and pending respectively, never extra queue entries. */
    public long ineligible() { return ineligible; }
    public long timeIssues() { return deferred + clockSkew; }
    public long deferred() { return deferred; }
    public long clockSkew() { return clockSkew; }
    public long manualPeer() { return manualPeer; }
    public Instant nextPeer() { return nextPeer; }
    public boolean needsReview() { return needsReview; }
    public Instant nextRetry() { return nextRetry; }
    public long pending() { return pending; }
    public long sending() { return sending; }
    public long sent() { return sent; }
    public long failed() { return failed; }
    public long pendingPeer() { return pendingPeer; }
    public long matched() { return matched; }
    public long conflicted() { return conflicted; }
}
