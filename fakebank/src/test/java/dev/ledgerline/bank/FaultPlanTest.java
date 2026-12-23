package dev.ledgerline.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class FaultPlanTest {
    private final FaultPlan plan = new FaultPlan();

    private static FaultPlan.Settings settings(long seed) {
        return new FaultPlan.Settings(seed, 0, 50, 100, 0,
                Map.of(Fault.DECLINE, 0.2, Fault.ERROR_BEFORE_APPLY, 0.1, Fault.TIMEOUT_AFTER_APPLY, 0.1));
    }

    private List<FaultPlan.Decision> run(long seed) {
        plan.reset(settings(seed));
        return IntStream.range(0, 2000).mapToObj(i -> plan.nextTransfer()).toList();
    }

    @Test
    void sameSeedGivesTheSameFaults() {
        var first = run(42);
        assertThat(run(42)).isEqualTo(first);
        assertThat(run(43)).isNotEqualTo(first);
    }

    @Test
    void ratesAreRoughlyHonoured() {
        var decisions = run(7);
        assertThat(decisions.stream().filter(d -> d.fault() == Fault.DECLINE).count()).isBetween(330L, 470L);
        assertThat(decisions.stream().filter(d -> d.fault() == null).count()).isBetween(1100L, 1300L);
    }

    /** Short runs matter most: a demo or test rarely sends more than a few hundred requests. */
    @Test
    void ratesHoldForShortRunsOfAnySeed() {
        for (long seed : new long[] {0, 1, 2, 3, 42, 20261223, -5, Long.MAX_VALUE}) {
            long declines = run(seed).subList(0, 500).stream().filter(d -> d.fault() == Fault.DECLINE).count();
            assertThat(declines).as("declines out of 500 for seed %d, expecting about 100", seed).isBetween(65L, 135L);
        }
    }

    @Test
    void forcedFaultsComeFirstAndThenRunOut() {
        plan.force(Fault.ERROR_AFTER_APPLY, 2);
        assertThat(plan.nextTransfer().fault()).isEqualTo(Fault.ERROR_AFTER_APPLY);
        assertThat(plan.nextTransfer().fault()).isEqualTo(Fault.ERROR_AFTER_APPLY);
        assertThat(plan.nextTransfer().fault()).isNull();
    }

    @Test
    void rejectsImpossibleRates() {
        assertThatThrownBy(() -> new FaultPlan.Settings(1, 0, 0, 0, 0, Map.of(Fault.DECLINE, 0.6, Fault.ERROR_BEFORE_APPLY, 0.6)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
