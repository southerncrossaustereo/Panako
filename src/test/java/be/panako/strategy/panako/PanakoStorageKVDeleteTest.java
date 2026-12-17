package be.panako.strategy.panako;

import static org.junit.jupiter.api.Assertions.assertEquals;

import be.panako.strategy.panako.storage.PanakoHit;
import be.panako.strategy.panako.storage.PanakoStorageKV;
import be.panako.util.Config;
import be.panako.util.FileUtils;
import be.panako.util.Key;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Panako 2.1's processDeleteQueue drained the store queue instead of the delete queue, so a
 * delete left every fingerprint in LMDB. Only the deleted resource's entry may disappear.
 */
class PanakoStorageKVDeleteTest {
  // Values no audio fixture produces, so the shared test index cannot collide with them.
  private static final long HASH = 0x5CA5CA5CA5CAL;
  private static final int KEPT = 2_000_000_001;
  private static final int DELETED = 2_000_000_002;

  @Test
  void deleteRemovesOnlyTheQueuedEntry() {
    Config.set(Key.AVAILABLE_PROCESSORS, "64");
    Config.set(Key.PANAKO_LMDB_FOLDER, FileUtils.combine(FileUtils.temporaryDirectory(), "panako_test_data"));
    PanakoStorageKV db = PanakoStorageKV.getInstance();

    db.addToStoreQueue(HASH, KEPT, 100, 30);
    db.addToStoreQueue(HASH, DELETED, 200, 40);
    db.processStoreQueue();
    assertEquals(2, hitsFor(db).size());

    db.addToDeleteQueue(HASH, DELETED, 200, 40);
    db.processDeleteQueue();

    List<PanakoHit> remaining = hitsFor(db);
    assertEquals(1, remaining.size());
    assertEquals(KEPT, remaining.get(0).resourceID);

    // Leave the shared index as we found it.
    db.addToDeleteQueue(HASH, KEPT, 100, 30);
    db.processDeleteQueue();
    assertEquals(0, hitsFor(db).size());
  }

  private static List<PanakoHit> hitsFor(PanakoStorageKV db) {
    db.addToQueryQueue(HASH);
    Map<Long, List<PanakoHit>> hits = new HashMap<>();
    db.processQueryQueue(hits, 0, new HashSet<>());
    return hits.getOrDefault(HASH, List.of());
  }
}
