package koboolean.staticrouter.controller;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Request deadline for a DIRECT routing request (infra-node 0.1.15 {@code RoutingRequest.timeoutMillis}). Over OUTBOUND the SDK
 * enforces it; it does not own this DIRECT endpoint, so the controller applies it here - and only here, so an OUTBOUND request is
 * never bounded twice. Worker candidates, capabilities and the data routing policy are untouched: an expired request returns no
 * Worker at all, there is no retry and no fallback.
 * <ul>
 *   <li>absent ({@code null}): runs exactly as before;</li>
 *   <li>zero or negative: already expired - refused with {@code 504} before the runtime is called;</li>
 *   <li>positive: the call runs on the request thread, which is interrupted when the budget, measured from here, runs out - the same
 *   way an OUTBOUND CANCEL or DIRECT_ROUTE_CANCEL stops it (an HTTP call is aborted if its client honours interrupts). The answer is then
 *   {@code 504}, even if the call still returned or failed afterwards. The Router's own timeouts stay: the shorter one wins.</li>
 * </ul>
 * The budget is taken once, when the request arrives here; nothing resets it. Stopping work behind an aborted call (a model, an external
 * API) is up to that service.
 */
final class DirectRequestDeadline {

    // One daemon timer for every request; a cancelled timer is removed at once instead of waiting for its delay.
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "direct-request-deadline");
        thread.setDaemon(true);
        return thread;
    });

    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private DirectRequestDeadline() {
    }

    static <T> T run(Long timeoutMillis, Supplier<T> call) {
        if (timeoutMillis == null) {
            return call.get();
        }
        if (timeoutMillis <= 0) {
            throw exceeded();
        }
        Interrupter interrupter = new Interrupter(Thread.currentThread());
        ScheduledFuture<?> timer = TIMER.schedule(interrupter::fire, timeoutMillis, TimeUnit.MILLISECONDS);
        T result = null;
        RuntimeException failure = null;
        boolean expired;
        try {
            result = call.get();
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            timer.cancel(false);
            expired = interrupter.finish();
        }
        if (expired) {
            throw exceeded();
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    private static ResponseStatusException exceeded() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Request deadline (timeoutMillis) exceeded");
    }

    // The timer and the request thread decide under one lock, so the interrupt either happens before the call is finished (and is
    // then cleared - the thread goes back to the server pool) or never happens.
    private static final class Interrupter {

        private final Thread thread;
        private boolean finished;
        private boolean fired;

        Interrupter(Thread thread) {
            this.thread = thread;
        }

        synchronized void fire() {
            if (!finished) {
                fired = true;
                thread.interrupt();
            }
        }

        synchronized boolean finish() {
            finished = true;
            if (fired) {
                Thread.interrupted();
            }
            return fired;
        }
    }
}
