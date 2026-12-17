package be.panako.strategy.panako;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The streaming lookup's mode over a {@code HitBuffer} must agree with the list-based one. */
class StreamingTimeDeltaTest {
  private static int mode(int... deltas) {
    PanakoStrategy.HitBuffer hits = new PanakoStrategy.HitBuffer();
    for (int delta : deltas) {
      hits.add(100, 100 + delta, 0, 0);
    }
    return PanakoStrategy.mostCommonDeltaT(hits, 0, hits.size);
  }

  @Test
  void tiesPreferNearestOffsetRegardlessOfOrder() {
    assertEquals(1, mode(17, 1, 1, 17));
    assertEquals(1, mode(1, 17, 17, 1));
    assertEquals(2, mode(16, 2, 2, 16));
    assertEquals(1, mode(1, -3));
    assertEquals(-3, mode(3, -3));
    assertEquals(0, mode(-20, 0, 30));
  }

  @Test
  void moreFrequentDeltaWinsAndEmptyRangeReturnsZero() {
    assertEquals(17, mode(17, 1, 17));
    assertEquals(0, mode());
  }
}
