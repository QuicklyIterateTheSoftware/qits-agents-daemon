package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The session, not the daemon, is what a memory shortage kills (qits-3205). Over a fake /proc. */
class SessionOomScoreTest {

  static final String COMMAND = "01a2465a-3cc1-72ea-98a9-7cbba18f369c";

  /** A process directory with its stat line and the container's score. */
  static void process(Path proc, long pid, String comm, long ppid) throws IOException {
    Path dir = Files.createDirectories(proc.resolve(Long.toString(pid)));
    Files.writeString(dir.resolve("stat"), pid + " (" + comm + ") S " + ppid + " 7 7 0 -1 4194560\n");
    Files.writeString(dir.resolve("oom_score_adj"), "800\n");
  }

  static String score(Path proc, long pid) throws IOException {
    return Files.readString(proc.resolve(Long.toString(pid)).resolve("oom_score_adj")).strip();
  }

  SessionOomScore over(Path proc, Path tmp, List<Long> sleeps) {
    return new SessionOomScore(proc, id -> tmp.resolve("qits-cmd-" + id + ".pid"), 200, sleeps::add);
  }

  @Test
  void theSessionAndEveryProcessItStartedGo1000AndTheDaemonKeepsItsScore(@TempDir Path root)
      throws IOException {
    Path proc = Files.createDirectories(root.resolve("proc"));
    Path tmp = Files.createDirectories(root.resolve("tmp"));
    process(proc, 1, "docker-init", 0);
    process(proc, 7, "qits-agents-dae", 1);
    process(proc, 238, "claude", 7);
    process(proc, 507, "MainThread", 238);
    process(proc, 213777, "bash", 238);
    process(proc, 213839, "ng test (qits-landing-app)", 213777);
    process(proc, 900, "git", 7);
    Files.writeString(tmp.resolve("qits-cmd-" + COMMAND + ".pid"), "238\n");

    int set = over(proc, tmp, new ArrayList<>()).raise(COMMAND);

    assertEquals(4, set);
    assertEquals("1000", score(proc, 238));
    assertEquals("1000", score(proc, 507));
    assertEquals("1000", score(proc, 213777));
    assertEquals("1000", score(proc, 213839), "a grandchild whose name holds spaces and parentheses");
    assertEquals("800", score(proc, 7), "the daemon keeps the container default");
    assertEquals("800", score(proc, 1));
    assertEquals("800", score(proc, 900), "the daemon's own children are not the session's");
  }

  @Test
  void thePidFileIsAwaitedUntilTheSessionWroteIt(@TempDir Path root) throws IOException {
    Path proc = Files.createDirectories(root.resolve("proc"));
    Path tmp = Files.createDirectories(root.resolve("tmp"));
    process(proc, 238, "claude", 7);
    Path pidFile = tmp.resolve("qits-cmd-" + COMMAND + ".pid");
    Files.writeString(pidFile, "");
    List<Long> sleeps = new ArrayList<>();
    SessionOomScore score =
        new SessionOomScore(
            proc,
            id -> pidFile,
            5_000,
            ms -> {
              sleeps.add(ms);
              if (sleeps.size() == 3) {
                try {
                  Files.writeString(pidFile, "238\n");
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              }
            });

    assertEquals(1, score.raise(COMMAND));
    assertEquals(3, sleeps.size(), "an empty file is not a pid yet");
    assertEquals("1000", score(proc, 238));
  }

  @Test
  void noPidFileWithinTheWaitSetsNothingAndDoesNotThrow(@TempDir Path root) throws IOException {
    Path proc = Files.createDirectories(root.resolve("proc"));
    Path tmp = Files.createDirectories(root.resolve("tmp"));
    process(proc, 238, "claude", 7);
    List<Long> sleeps = new ArrayList<>();

    assertEquals(0, over(proc, tmp, sleeps).raise(COMMAND));
    assertEquals(4, sleeps.size(), "200 ms in 50 ms polls");
    assertEquals("800", score(proc, 238));
  }

  @Test
  void aSessionWhoseScoreCannotBeWrittenSetsNothingAndDoesNotThrow(@TempDir Path root)
      throws IOException {
    Path proc = Files.createDirectories(root.resolve("proc"));
    Path tmp = Files.createDirectories(root.resolve("tmp"));
    // pid 238 ended before it could be set: no /proc/238 at all.
    Files.writeString(tmp.resolve("qits-cmd-" + COMMAND + ".pid"), "238\n");

    assertEquals(0, over(proc, tmp, new ArrayList<>()).raise(COMMAND));
    assertFalse(Files.exists(proc.resolve("238")));
  }

  @Test
  void aChildThatEndedDuringTheWalkIsSkippedAndTheRestAreSet(@TempDir Path root) throws IOException {
    Path proc = Files.createDirectories(root.resolve("proc"));
    Path tmp = Files.createDirectories(root.resolve("tmp"));
    process(proc, 238, "claude", 7);
    process(proc, 507, "node", 238);
    // 600 is listed with a stat but its oom_score_adj is a directory: the write fails, like a
    // process that ended between the listing and the write.
    Path gone = Files.createDirectories(proc.resolve("600"));
    Files.writeString(gone.resolve("stat"), "600 (sh) Z 238 7 7 0 -1 0\n");
    Files.createDirectories(gone.resolve("oom_score_adj"));
    Files.writeString(tmp.resolve("qits-cmd-" + COMMAND + ".pid"), "238\n");

    assertEquals(2, over(proc, tmp, new ArrayList<>()).raise(COMMAND));
    assertEquals("1000", score(proc, 238));
    assertEquals("1000", score(proc, 507));
  }

  @Test
  void theParentIsReadAfterTheCommandNamesLastParenthesis(@TempDir Path root) throws IOException {
    Path stat = root.resolve("stat");
    Files.writeString(stat, "42 (a) b (c)) R 17 42 42 0 -1\n");
    assertEquals(17, SessionOomScore.parentOf(stat));
    Files.writeString(stat, "garbage");
    assertEquals(-1, SessionOomScore.parentOf(stat));
    assertEquals(-1, SessionOomScore.parentOf(root.resolve("missing")));
  }
}
