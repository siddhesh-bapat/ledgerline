package dev.ledgerline.payments.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.payments.domain.Posting.Entry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PostingTest {
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();

    @Test
    void transferDebitsOneAccountAndCreditsTheOther() {
        assertThat(Posting.transfer(a, b, 250, "USD").entries())
                .containsExactly(new Entry(a, -250), new Entry(b, 250));
    }

    @Test
    void rejectsEntriesThatDoNotSumToZero() {
        assertThatThrownBy(() -> new Posting("USD", List.of(new Entry(a, -250), new Entry(b, 249))))
                .hasMessageContaining("sum to zero");
    }

    @Test
    void rejectsSumsThatOnlyReachZeroByOverflowing() {
        // Long.MIN_VALUE + Long.MIN_VALUE wraps around to exactly zero.
        assertThatThrownBy(() -> new Posting("USD", List.of(new Entry(a, Long.MIN_VALUE), new Entry(b, Long.MIN_VALUE))))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void rejectsSingleZeroAndSelfPostings() {
        assertThatThrownBy(() -> new Posting("USD", List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Entry(a, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Posting.transfer(a, a, 5, "USD")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Posting.transfer(a, b, -5, "USD")).isInstanceOf(IllegalArgumentException.class);
    }
}
