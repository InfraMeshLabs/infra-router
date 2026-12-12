package koboolean.layarouter.laya;

import com.convaiinnovations.laya.Answer;
import com.convaiinnovations.laya.Prediction;
import com.convaiinnovations.laya.Predictor;
import com.convaiinnovations.laya.Question;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Laya itself is always replaced by a fake engine: what the model judges for a given prompt is
 * not deterministic and is deliberately not asserted here (see LayaModelIntegrationTest).
 */
class LayaTierClassifierTest {

    private static final String SYSTEM_PROMPT = "Which worker class is most appropriate for this request?";

    private static final Map<String, Double> PROBABILITIES = Map.of("small", 0.1, "medium", 0.6, "powerful", 0.3);

    static class FakeEngine implements Predictor {

        final List<String> prompts = new ArrayList<>();
        Map<String, Question> questions;
        Answer answer;
        RuntimeException error;

        FakeEngine(String choice) {
            this.answer = new Answer.Choice(choice, PROBABILITIES, 0.5, 0.6, 1.0);
        }

        @Override
        public Prediction predict(Object state, Map<String, Question> questions) {
            this.questions = questions;
            prompts.add((String) state);
            if (error != null && !LayaTierClassifier.WARM_UP_PROMPT.equals(state)) {
                throw error;
            }
            return new Prediction(Prediction.MODEL, answer == null ? Map.of() : Map.of("worker", answer), null);
        }
    }

    private static LayaTierClassifier warmedUp(FakeEngine engine) {
        LayaTierClassifier classifier = new LayaTierClassifier(() -> engine, SYSTEM_PROMPT);
        classifier.warmUp();
        return classifier;
    }

    @Test
    void createsTheEngineOnceAndBecomesReadyOnlyAfterWarmUp() {
        AtomicInteger created = new AtomicInteger();
        FakeEngine engine = new FakeEngine("medium");
        LayaTierClassifier classifier = new LayaTierClassifier(() -> {
            created.incrementAndGet();
            return engine;
        }, SYSTEM_PROMPT);

        assertThat(classifier.isReady()).isFalse();

        classifier.warmUp();
        classifier.classify("first");
        classifier.classify("second");

        assertThat(classifier.isReady()).isTrue();
        assertThat(created).hasValue(1);
        assertThat(engine.prompts).containsExactly(LayaTierClassifier.WARM_UP_PROMPT, "first", "second");
    }

    @Test
    void isNotReadyWhenWarmUpFails() {
        LayaTierClassifier classifier = new LayaTierClassifier(() -> (state, questions) -> {
            throw new IllegalStateException("graph not found");
        }, SYSTEM_PROMPT);

        assertThatThrownBy(classifier::warmUp).isInstanceOf(IllegalStateException.class);
        assertThat(classifier.isReady()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"small,SMALL", "medium,MEDIUM", "POWERFUL,POWERFUL"})
    void convertsTheLayaChoiceToAWorkerTier(String choice, WorkerTier tier) {
        TierDecision decision = warmedUp(new FakeEngine(choice)).classify("anything");

        assertThat(decision.tier()).isEqualTo(tier);
        assertThat(decision.probabilities()).isEqualTo(PROBABILITIES);
    }

    @Test
    void offersTheThreeTiersInCapabilityOrder() {
        FakeEngine engine = new FakeEngine("small");
        warmedUp(engine);
        Question question = engine.questions.get(LayaTierClassifier.QUESTION_KEY);

        assertThat(question.labels()).containsExactly("small", "medium", "powerful");
    }

    @Test
    void reportsAChoiceThatWasNotOfferedAsBadGateway() {
        assertBadGateway(warmedUp(new FakeEngine("gigantic")));
    }

    @Test
    void reportsAMissingAnswerAsBadGateway() {
        FakeEngine engine = new FakeEngine("small");
        LayaTierClassifier classifier = warmedUp(engine);
        engine.answer = null;

        assertBadGateway(classifier);
    }

    @Test
    void reportsAnAnswerOfTheWrongTypeAsBadGateway() {
        FakeEngine engine = new FakeEngine("small");
        LayaTierClassifier classifier = warmedUp(engine);
        engine.answer = new Answer.Noul(0.9, 0.9, 0.9, 1.0);

        assertBadGateway(classifier);
    }

    @Test
    void reportsAPredictFailureAsBadGateway() {
        FakeEngine engine = new FakeEngine("small");
        engine.error = new IllegalStateException("boom");

        assertBadGateway(warmedUp(engine));
    }

    @Test
    void refusesToClassifyBeforeWarmUp() {
        assertBadGateway(new LayaTierClassifier(() -> new FakeEngine("small"), SYSTEM_PROMPT));
    }

    @Test
    void closesAnAutoCloseableEngine() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        class CloseableEngine extends FakeEngine implements AutoCloseable {
            CloseableEngine() {
                super("small");
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        }
        LayaTierClassifier classifier = warmedUp(new CloseableEngine());

        classifier.close();

        assertThat(closed).hasValue(1);
        assertThat(classifier.isReady()).isFalse();
    }

    // DIRECT_ROUTE_CANCEL interrupts the route call's thread: a call waiting for (or not yet holding) the engine lock gives up
    // without running predict, and the interrupt stays set for the caller.
    @Test
    void cancelledCallDoesNotRunPredict() {
        FakeEngine engine = new FakeEngine("medium");
        LayaTierClassifier classifier = warmedUp(engine);

        Thread.currentThread().interrupt();
        try {
            assertBadGateway(classifier);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }

        assertThat(engine.prompts).containsExactly(LayaTierClassifier.WARM_UP_PROMPT);
    }

    private static void assertBadGateway(LayaTierClassifier classifier) {
        assertThatThrownBy(() -> classifier.classify("anything"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(502));
    }
}
