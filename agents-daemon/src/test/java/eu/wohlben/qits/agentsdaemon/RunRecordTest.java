package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The run record on the work volume: how the daemon's previous run ended (qits-3204). */
class RunRecordTest {

  final AtomicLong clock = new AtomicLong(Instant.parse("2026-12-05T05:16:00Z").toEpochMilli());

  RunRecord at(Path volume) {
    return new RunRecord(volume.resolve(AgentDaemon.RUN_RECORD), clock::get);
  }

  @Test
  void aFirstStartFindsNothing(@TempDir Path volume) {
    assertNull(at(volume).begin(6, "v1"));
    Map<String, String> written = at(volume).read();
    assertEquals("RUNNING", written.get("state"));
    assertEquals("6", written.get("pid"));
    assertEquals("2026-12-05T05:16:00Z", written.get("started"));
  }

  @Test
  void aRunThatDiedWithoutAnOrderlyStopIsFoundByTheNextStartWithItsLastHeartbeat(@TempDir Path volume) {
    RunRecord dying = at(volume);
    dying.begin(6, "v1");
    clock.addAndGet(60_000);
    dying.heartbeat();
    clock.addAndGet(5_000);
    // SIGKILLed here: no end().

    clock.addAndGet(30_000);
    RunRecord.Finding finding = at(volume).begin(6, "v1");

    assertNotNull(finding);
    assertEquals("2026-12-05T05:17:00Z", finding.lastSeen());
    assertTrue(finding.sentence().contains("pid 6, v1, started 2026-12-05T05:16:00Z"), finding.sentence());
    assertTrue(finding.sentence().contains("ended without an orderly stop"), finding.sentence());
    assertEquals(
        "the previous run ended without an orderly stop (SIGKILL or OOM kill; last heartbeat"
            + " 2026-12-05T05:17:00Z)",
        finding.detail());
    assertTrue(finding.detail().length() <= AgentKeeper.DETAIL_LIMIT);
    assertEquals("RUNNING", at(volume).read().get("state"), "the new run is recorded");
    assertEquals("2026-12-05T05:17:35Z", at(volume).read().get("started"));
  }

  @Test
  void aRunStoppedInOrderRecordsItsReasonAndTheNextStartFindsNothing(@TempDir Path volume) {
    RunRecord stopping = at(volume);
    stopping.begin(6, "v1");
    clock.addAndGet(1_000);
    stopping.end(AgentDaemon.STOP_REASON);

    Map<String, String> written = at(volume).read();
    assertEquals("STOPPED", written.get("state"));
    assertEquals(AgentDaemon.STOP_REASON, written.get("reason"));
    assertEquals("2026-12-05T05:16:01Z", written.get("stopped"));
    stopping.heartbeat();
    assertEquals("STOPPED", at(volume).read().get("state"), "no heartbeat after the stop");

    assertNull(at(volume).begin(7, "v1"));
  }

  @Test
  void aRecordNeverBegunIsNeverEnded(@TempDir Path volume) {
    at(volume).end("asked to stop");
    assertTrue(Files.notExists(volume.resolve(AgentDaemon.RUN_RECORD)));
  }

  @Test
  void anUnwritableVolumeNeverStopsTheDaemon(@TempDir Path volume) throws Exception {
    Files.writeString(volume.resolve(".qits-agents-daemon"), "a file where the directory goes");
    RunRecord record = at(volume);
    assertNull(record.begin(6, "v1"));
    record.heartbeat();
    record.end("asked to stop");
  }
}
