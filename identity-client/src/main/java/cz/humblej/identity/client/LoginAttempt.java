package cz.humblej.identity.client;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Single-use arbitration for a browser login. Notifications must not block. */
public final class LoginAttempt {
    private enum Phase { PREPARING, WAITING, FINISHED, CANCELLED }

    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PREPARING);
    private final CountDownLatch ended = new CountDownLatch(1);
    private final Runnable waiting;
    private final Runnable finished;

    public LoginAttempt() {
        this(() -> {}, () -> {});
    }

    public LoginAttempt(Runnable waiting, Runnable finished) {
        this.waiting = waiting;
        this.finished = finished;
    }

    public boolean isWaiting() {
        return phase.get() == Phase.WAITING;
    }

    public void browserOpened() {
        if (phase.compareAndSet(Phase.PREPARING, Phase.WAITING)) {
            waiting.run();
        }
    }

    public boolean cancel() {
        return end(Phase.WAITING, Phase.CANCELLED);
    }

    /** Window disposal can precede both discovery and the return from browser launch. */
    public boolean closeWindow() {
        return end(Phase.PREPARING, Phase.CANCELLED) || cancel();
    }

    public boolean isCancelled() {
        return phase.get() == Phase.CANCELLED;
    }

    /** A fast redirect can arrive before the browser launcher returns. */
    public boolean finish() {
        return end(Phase.PREPARING, Phase.FINISHED) || end(Phase.WAITING, Phase.FINISHED);
    }

    private boolean end(Phase from, Phase to) {
        if (!phase.compareAndSet(from, to)) {
            return false;
        }
        ended.countDown();
        finished.run();
        return true;
    }

    public void checkCancelled() throws Cancelled {
        if (isCancelled()) {
            throw new Cancelled();
        }
    }

    /** True only when the caller won the timeout race. */
    public boolean timedOut(long millis) throws InterruptedException, Cancelled {
        boolean timeout = !ended.await(millis, TimeUnit.MILLISECONDS) && finish();
        checkCancelled();
        return timeout;
    }

    public static final class Cancelled extends AuthenticationException {
        private Cancelled() {
            super("Login cancelled locally");
        }
    }
}
