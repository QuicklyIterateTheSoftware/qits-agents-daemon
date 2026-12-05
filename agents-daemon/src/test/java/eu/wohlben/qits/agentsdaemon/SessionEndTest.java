package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** What the keeper's log says a session's exit code means (qits-3204). */
class SessionEndTest {

  @Test
  void aCleanExitIsTheSessionEndingByItself() {
    assertEquals(
        "it ended by itself, cleanly (an /exit, or the harness restarting it)", SessionEnd.describe(0));
  }

  @Test
  void anErrorExitIsTheSessionEndingByItselfWithAnError() {
    assertEquals("it ended by itself with an error", SessionEnd.describe(1));
  }

  @Test
  void aSignalExitNamesTheSignal() {
    assertEquals("it was killed by SIGKILL: an OOM kill or a kill -9", SessionEnd.describe(137));
    assertEquals("it was killed by SIGTERM", SessionEnd.describe(143));
    assertEquals("it was killed by signal 33", SessionEnd.describe(161));
  }

  @Test
  void anUnreportedExitIsUnknown() {
    assertEquals("its exit code is unknown", SessionEnd.describe(-1));
  }
}
