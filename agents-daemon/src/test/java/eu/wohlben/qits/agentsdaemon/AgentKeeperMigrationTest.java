package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.agentsdaemon.AgentKeeperTest.FakeDoors;
import eu.wohlben.qits.agentsdaemon.AgentKeeperTest.FakeHarness;
import eu.wohlben.qits.agentsdaemon.AgentKeeperTest.ManualScheduler;
import eu.wohlben.qits.agentsdaemon.AgentsDoors.MigrationOrder;
import eu.wohlben.qits.agentsdaemon.AgentsDoors.MigrationReport;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The keeper through an agent's move to another execution target (qits-3212), on fakes. */
class AgentKeeperMigrationTest {

  static final UUID MOVE = UUID.fromString("00000000-0000-4000-8000-000000000001");

  final FakeDoors doors = new FakeDoors();
  final FakeHarness harness = new FakeHarness();
  final ManualScheduler scheduler = new ManualScheduler();
  final SessionLedger ledger = SessionLedger.inMemory();
  final FakeMigrator migrator = new FakeMigrator();
  final AgentKeeper keeper =
      new AgentKeeper(
          doors,
          harness,
          scheduler,
          scheduler::now,
          AgentKeeper.Timing.DEFAULT,
          "qits",
          "developer",
          "qits-qits",
          () -> null,
          ledger,
          migrator);

  static AgentsDoors.Launch launch(int generation, String sessionId, String moveState, boolean force) {
    AgentsDoors.Launch plain = AgentKeeperTest.launch(generation, sessionId);
    return moveState == null ? plain : plain.withMigration(new MigrationOrder(MOVE, moveState, force));
  }

  /** A session running at generation 3 as session-3, its transcript on the volume. */
  void running() {
    doors.launch = launch(3, null, null, false);
    keeper.refresh();
    harness.sessions.put("cmd-1", "session-3");
    harness.transcripts.add("session-3");
    keeper.watch();
    assertEquals(3, ledger.generationOf("session-3").getAsInt());
  }

  // --- REQUESTED -------------------------------------------------------------------------------

  @Test
  void aCleanRequestedMoveEndsTheSessionUploadsTheBundleAndIsReadyWithTheSessionAndNothingRelaunches() {
    running();

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();

    assertEquals(List.of("cmd-1"), harness.terminated, "ended the way a stop ends it");
    assertEquals(List.of("session-3"), migrator.packed);
    assertEquals(1, doors.uploads.size());
    assertArrayEquals(FakeMigrator.WITH_SESSION, doors.uploads.getFirst());
    assertEquals(
        List.of(new MigrationReport(MOVE, MigrationReport.READY, List.of(), "session-3")),
        doors.migrationReports);

    // Held: neither the ladder, nor the next reads, nor a ProjectAgentChanged launches anything.
    scheduler.advance(AgentKeeper.Timing.DEFAULT.maxBackoffMs());
    keeper.refresh();
    doors.launch = launch(3, "session-3", MigrationOrder.PACKED, false);
    keeper.refresh();
    doors.launch = launch(3, "session-3", MigrationOrder.MOVING, false);
    keeper.refresh();
    assertEquals(1, harness.plans.size(), "no relaunch: the container is removed next");
    assertEquals(1, migrator.checks, "checked once per move");
    assertEquals(1, doors.migrationReports.size(), "reported once");
  }

  @Test
  void findingsOfAnUnforcedMoveAreRefusedAndTheSessionResumes() {
    running();
    migrator.findings = List.of("components/c/alpha: 1 uncommitted paths");

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();

    assertEquals(List.of("cmd-1"), harness.terminated);
    assertEquals(
        List.of(
            new MigrationReport(
                MOVE, MigrationReport.REFUSED, List.of("components/c/alpha: 1 uncommitted paths"), null)),
        doors.migrationReports);
    assertTrue(doors.uploads.isEmpty(), "nothing packed");
    assertEquals(2, harness.plans.size(), "launched again");
    assertEquals("session-3", harness.plans.get(1).request().resumeSessionId(), "as a restart would: resumed");

    // The same move read again (the service's answer may lag) is not acted on twice.
    keeper.refresh();
    assertEquals(1, migrator.checks);
    assertEquals(1, doors.migrationReports.size());
    assertEquals(List.of("cmd-1"), harness.terminated);
  }

  @Test
  void aRefusalWhoseReportFailedIsReportedOnTheNextReadWithoutEndingTheSessionAgain() {
    running();
    migrator.findings = List.of("qits-qits: branch main holds 1 commits no remote ref has");
    doors.failMigrationReports = 1;

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();
    assertTrue(doors.migrationReports.isEmpty());
    assertEquals(2, harness.plans.size(), "relaunched regardless");

    keeper.refresh();

    assertEquals(MigrationReport.REFUSED, doors.migrationReports.getFirst().state());
    assertEquals(List.of("cmd-1"), harness.terminated, "the relaunched session keeps running");
  }

  @Test
  void findingsOfAForcedMoveAreCarriedOnAReadyReport() {
    running();
    migrator.findings = List.of("qits-qits: 2 uncommitted paths");

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, true);
    keeper.refresh();

    assertEquals(
        List.of(new MigrationReport(MOVE, MigrationReport.READY, List.of("qits-qits: 2 uncommitted paths"), "session-3")),
        doors.migrationReports);
    assertEquals(1, doors.uploads.size());
    assertEquals(1, harness.plans.size(), "no relaunch");
  }

  @Test
  void aBundleTheServiceRefusesAsTooLargeGoesAgainWithTheMemoryAlone() {
    running();
    doors.bundleCap = FakeMigrator.WITH_SESSION.length - 1;

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();

    assertEquals(java.util.Arrays.asList("session-3", null), migrator.packed);
    assertArrayEquals(FakeMigrator.MEMORY_ONLY, doors.uploads.getFirst());
    assertEquals(
        List.of(new MigrationReport(MOVE, MigrationReport.READY, List.of(), null)),
        doors.migrationReports,
        "no session id: its transcript is not in the bundle");
  }

  @Test
  void aFailedUploadIsNeverReportedReadyAndIsTriedAgainOnTheNextRead() {
    running();
    doors.failUploads = 1;

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();
    assertTrue(doors.migrationReports.isEmpty(), "never READY without the upload");
    assertEquals(1, harness.plans.size(), "held");

    keeper.refresh();

    assertEquals(1, doors.uploads.size());
    assertEquals(MigrationReport.READY, doors.migrationReports.getFirst().state());
    assertEquals(1, harness.plans.size());
  }

  @Test
  void nothingToPackIsReadyWithoutAnUpload() {
    running();
    migrator.nothing = true;

    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();

    assertTrue(doors.uploads.isEmpty());
    assertEquals(
        List.of(new MigrationReport(MOVE, MigrationReport.READY, List.of(), null)), doors.migrationReports);
  }

  @Test
  void aRelaunchOnTheLadderWaitsWhileAMoveIsRequested() {
    running();
    harness.exit("cmd-1", 1);
    keeper.watch(); // a crash: relaunch in 5 s
    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    doors.failMigrationReports = 1; // so the move stays unreported, and held

    scheduler.advance(5_000);

    assertEquals(1, harness.plans.size(), "the ladder's relaunch launched nothing");
  }

  // --- PACKED, MOVING --------------------------------------------------------------------------

  @Test
  void aPackedOrMovingMoveLaunchesNothing() {
    doors.launch = launch(3, "session-3", MigrationOrder.PACKED, false);
    keeper.refresh();
    doors.launch = launch(3, "session-3", MigrationOrder.MOVING, false);
    keeper.refresh();
    scheduler.advance(AgentKeeper.Timing.DEFAULT.launchPollMs() * 3);

    assertTrue(harness.plans.isEmpty());
    assertEquals(0, migrator.checks);
    assertTrue(doors.migrationReports.isEmpty());
  }

  @Test
  void aMoveFailedByTheServiceReleasesTheHold() {
    running();
    doors.launch = launch(3, "session-3", MigrationOrder.REQUESTED, false);
    keeper.refresh();
    assertEquals(1, harness.plans.size());

    doors.launch = launch(3, "session-3", null, false); // FAILED: launch names no move any more
    keeper.refresh();

    assertEquals(2, harness.plans.size());
    assertEquals("session-3", harness.plans.get(1).request().resumeSessionId());
  }

  // --- RESTORING -------------------------------------------------------------------------------

  @Test
  void aRestoringMoveIsRestoredReportedAndTheCarriedSessionResumed() {
    // A new container on the new target: an empty work volume, so an empty ledger.
    doors.launch = launch(3, "session-3", MigrationOrder.RESTORING, false);
    doors.bundle = Optional.of(FakeMigrator.WITH_SESSION);
    migrator.carried = Optional.of("session-3");
    harness.transcripts.add("session-3"); // written by the restore

    keeper.refresh();

    assertEquals(1, migrator.restored.size());
    assertEquals(3, ledger.generationOf("session-3").getAsInt(), "placed at the launch's generation");
    assertEquals(
        List.of(new MigrationReport(MOVE, MigrationReport.RESTORED, List.of(), null)), doors.migrationReports);
    assertEquals(1, harness.plans.size());
    assertEquals("session-3", harness.plans.getFirst().request().resumeSessionId());

    // RESTORING read again (DONE not yet visible): neither fetched, restored nor reported twice.
    keeper.refresh();
    assertEquals(1, doors.bundleReads);
    assertEquals(1, migrator.restored.size());
    assertEquals(1, doors.migrationReports.size());
  }

  @Test
  void aRestoringMoveWithNoBundleIsRestoredAndLaunchedFresh() {
    doors.launch = launch(3, "session-3", MigrationOrder.RESTORING, false);
    harness.transcripts.add("session-3"); // even so: the ledger here does not place it

    keeper.refresh();

    assertTrue(migrator.restored.isEmpty());
    assertEquals(MigrationReport.RESTORED, doors.migrationReports.getFirst().state());
    assertNull(harness.plans.getFirst().request().resumeSessionId(), "fresh");
  }

  @Test
  void aBundleThatCannotBeReadHoldsTheLaunchUntilItCan() {
    doors.launch = launch(3, "session-3", MigrationOrder.RESTORING, false);
    doors.failBundleReads = 1;

    keeper.refresh();
    assertTrue(harness.plans.isEmpty(), "not launched before the bundle is read");
    assertTrue(doors.migrationReports.isEmpty());

    keeper.refresh();
    assertEquals(1, harness.plans.size());
    assertEquals(MigrationReport.RESTORED, doors.migrationReports.getFirst().state());
  }

  @Test
  void aRestoredReportThatFailedStillLaunchesAndIsReportedOnTheNextRead() {
    doors.launch = launch(3, "session-3", MigrationOrder.RESTORING, false);
    doors.bundle = Optional.of(FakeMigrator.MEMORY_ONLY);
    doors.failMigrationReports = 1;

    keeper.refresh();
    assertEquals(1, harness.plans.size(), "launched although the report did not land");
    assertTrue(doors.migrationReports.isEmpty());

    keeper.refresh();
    assertEquals(MigrationReport.RESTORED, doors.migrationReports.getFirst().state());
    assertEquals(1, migrator.restored.size(), "restored once");
    assertEquals(1, harness.plans.size());
  }

  @Test
  void aLaunchWithoutAMoveDoesExactlyWhatItDidBefore() {
    doors.launch = AgentKeeperTest.launch(1, null);
    keeper.refresh();

    assertEquals(1, harness.plans.size());
    assertEquals(0, migrator.checks);
    assertEquals(0, doors.bundleReads);
    assertTrue(doors.migrationReports.isEmpty());
  }

  /** Packs a fixed 100-byte bundle with the session, a 10-byte one without. */
  static final class FakeMigrator implements AgentKeeper.Migrator {
    static final byte[] WITH_SESSION = new byte[100];
    static final byte[] MEMORY_ONLY = new byte[10];

    List<String> findings = List.of();
    int checks;
    boolean nothing;
    final List<String> packed = new ArrayList<>();
    Optional<String> carried = Optional.empty();
    final List<byte[]> restored = new ArrayList<>();

    static {
      WITH_SESSION[0] = 1;
      MEMORY_ONLY[0] = 2;
    }

    @Override
    public List<String> leftovers() {
      checks++;
      return findings;
    }

    @Override
    public MigrationBundle.Packed pack(String sessionId, int generation) {
      packed.add(sessionId);
      if (nothing) {
        return new MigrationBundle.Packed(null, null);
      }
      return sessionId == null
          ? new MigrationBundle.Packed(MEMORY_ONLY, null)
          : new MigrationBundle.Packed(WITH_SESSION, sessionId);
    }

    @Override
    public Optional<String> restore(byte[] bundle) {
      restored.add(bundle);
      return carried;
    }
  }
}
