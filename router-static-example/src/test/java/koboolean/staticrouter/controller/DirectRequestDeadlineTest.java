package koboolean.staticrouter.controller;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link DirectRequestDeadline}: absent / expired / bounded, exactly one outcome, no interrupt left on the thread. */
class DirectRequestDeadlineTest {

    @Test
    void absent_runsAsBefore_withoutTimer() {
        assertThat(DirectRequestDeadline.run(null, () -> "ok")).isEqualTo("ok");
    }

    @Test
    void zeroOrNegative_isRefusedWithoutRunningTheCall() {
        AtomicInteger calls = new AtomicInteger();
        for (long expired : new long[]{0, -1, Long.MIN_VALUE}) {
            assertThatThrownBy(() -> DirectRequestDeadline.run(expired, calls::incrementAndGet))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(504));
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void callWithinBudget_returnsItsResult_andNoInterruptArrivesLater() throws Exception {
        assertThat(DirectRequestDeadline.run(200L, () -> "ok")).isEqualTo("ok");
        Thread.sleep(400);
        assertThat(Thread.interrupted()).as("timer was cancelled").isFalse();
        // A very large budget is just "no practical limit".
        assertThat(DirectRequestDeadline.run(Long.MAX_VALUE, () -> "ok")).isEqualTo("ok");
    }

    @Test
    void callFailingWithinBudget_keepsItsOwnError() {
        assertThatThrownBy(() -> DirectRequestDeadline.run(5_000L, () -> {
            throw new IllegalStateException("runtime down");
        })).isInstanceOf(IllegalStateException.class).hasMessage("runtime down");
    }

    @Test
    void budgetRunsOut_interruptsTheCall_answers504_andClearsTheInterrupt() {
        AtomicBoolean interrupted = new AtomicBoolean();
        long started = System.nanoTime();
        assertThatThrownBy(() -> DirectRequestDeadline.run(300L, () -> {
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw new IllegalStateException("aborted", e);
            }
            return "late";
        })).isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(504));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(interrupted).isTrue();
        assertThat(elapsedMillis).isBetween(250L, 3_000L);
        assertThat(Thread.currentThread().isInterrupted()).as("the server thread goes back clean").isFalse();
    }

    @Test
    void callIgnoringTheInterrupt_andReturningLate_isStill504_andTheFlagIsCleared() {
        assertThatThrownBy(() -> DirectRequestDeadline.run(100L, () -> {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            return "late";
        })).isInstanceOf(ResponseStatusException.class);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
