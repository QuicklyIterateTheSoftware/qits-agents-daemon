package eu.wohlben.qits.agentsdaemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * Makes the session the kernel's first choice in a memory shortage, not the daemon (qits-3205).
 *
 * <p>Every process in the container starts at the container's {@code oom_score_adj} (800), the
 * daemon and the whole session tree alike, so an OOM kill could take the daemon, or docker-init,
 * and with it the container and every subagent. Right after each launch this sets the session's
 * own process to {@link #SCORE} 1000, then each process the session has already started, top-down.
 * A child forked after its parent was set inherits the score, so the walk leaves no gap, and
 * everything the session starts later inherits it too. The daemon keeps the container default, so
 * the kernel kills the biggest process of the session (a test run, or at worst {@code claude},
 * which the keeper resumes) and the container survives.
 *
 * <p>Raising a score needs no privilege. The session's pid comes from the pid file the harness
 * library writes as the session's first act ({@code /tmp/qits-cmd-<command id>.pid}; its shell then
 * execs the harness, so it is the session's own pid). Best effort: whatever fails is logged at WARN
 * and the launch stands.
 */
final class SessionOomScore {

  private static final Logger LOG = Logger.getLogger(SessionOomScore.class);

  /** The highest score: a process at 1000 is killed before any process below it. */
  static final int SCORE = 1000;

  /** How long the pid file may take to appear after the launch returned. */
  static final long PID_FILE_WAIT_MS = 5_000;

  private static final long POLL_MS = 50;

  /** Sleeps between pid file reads; a test's never sleeps. */
  interface Sleeper {
    void sleep(long ms) throws InterruptedException;
  }

  private final Path proc;
  private final Function<String, Path> pidFile;
  private final long waitMs;
  private final Sleeper sleeper;

  SessionOomScore(Path proc, Function<String, Path> pidFile, long waitMs, Sleeper sleeper) {
    this.proc = proc;
    this.pidFile = pidFile;
    this.waitMs = waitMs;
    this.sleeper = sleeper;
  }

  /** Over the real {@code /proc} and the harness library's pid files. */
  static SessionOomScore system() {
    return new SessionOomScore(
        Path.of("/proc"),
        id -> Path.of("/tmp/qits-cmd-" + id + ".pid"),
        PID_FILE_WAIT_MS,
        Thread::sleep);
  }

  /**
   * Sets command {@code commandId}'s session and every process it has started to {@link #SCORE}.
   * Answers how many processes were set: 0 when the session's own process could not be. Never
   * throws.
   */
  int raise(String commandId) {
    try {
      long pid = awaitPid(commandId);
      if (pid < 0) {
        LOG.warnf(
            "SessionOomScore: session %s left no pid in %s within %d ms; it keeps the container's"
                + " oom_score_adj",
            commandId,
            pidFile.apply(commandId),
            waitMs);
        return 0;
      }
      try {
        write(pid);
      } catch (IOException | RuntimeException e) {
        LOG.warnf(
            "SessionOomScore: could not set session %s (pid %d) to oom_score_adj %d: %s",
            commandId, pid, SCORE, e.toString());
        return 0;
      }
      int set = 1 + raiseDescendants(pid);
      LOG.infof(
          "SessionOomScore: session %s (pid %d) runs at oom_score_adj %d, with %d process(es) it had"
              + " started",
          commandId, pid, SCORE, set - 1);
      return set;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      LOG.warnf("SessionOomScore: interrupted before session %s was set", commandId);
      return 0;
    } catch (RuntimeException e) {
      LOG.warnf("SessionOomScore: could not set session %s: %s", commandId, e.toString());
      return 0;
    }
  }

  /** The pid in the session's pid file once it holds one, else -1 after {@link #waitMs}. */
  private long awaitPid(String commandId) throws InterruptedException {
    Path file = pidFile.apply(commandId);
    long waited = 0;
    while (true) {
      long pid = readPid(file);
      if (pid > 0) {
        return pid;
      }
      if (waited >= waitMs) {
        return -1;
      }
      sleeper.sleep(POLL_MS);
      waited += POLL_MS;
    }
  }

  private static long readPid(Path file) {
    try {
      String text = Files.readString(file, StandardCharsets.UTF_8).strip();
      return text.isEmpty() ? -1 : Long.parseLong(text);
    } catch (IOException | NumberFormatException e) {
      return -1;
    }
  }

  /**
   * Top-down from {@code root}: each process's children are read only after it was set, so one
   * forked meanwhile already inherited the score. A process that ended meanwhile is skipped.
   */
  private int raiseDescendants(long root) {
    int set = 0;
    Set<Long> seen = new HashSet<>();
    seen.add(root);
    Deque<Long> parents = new ArrayDeque<>(List.of(root));
    while (!parents.isEmpty()) {
      long parent = parents.poll();
      for (long child : children(parent)) {
        if (!seen.add(child)) {
          continue;
        }
        try {
          write(child);
          set++;
          parents.add(child);
        } catch (IOException | RuntimeException e) {
          LOG.debugf("SessionOomScore: pid %d not set (it ended?): %s", child, e.toString());
        }
      }
    }
    return set;
  }

  private void write(long pid) throws IOException {
    Files.writeString(
        proc.resolve(Long.toString(pid)).resolve("oom_score_adj"),
        Integer.toString(SCORE),
        StandardCharsets.US_ASCII);
  }

  /** Every process whose {@code /proc/<pid>/stat} names {@code parent} as its parent. */
  private List<Long> children(long parent) {
    List<Long> children = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc, "[0-9]*")) {
      for (Path entry : entries) {
        long ppid = parentOf(entry.resolve("stat"));
        if (ppid == parent) {
          try {
            children.add(Long.parseLong(entry.getFileName().toString()));
          } catch (NumberFormatException ignored) {
            // not a process directory
          }
        }
      }
    } catch (IOException e) {
      LOG.debugf("SessionOomScore: %s not listed: %s", proc, e.toString());
    }
    return children;
  }

  /**
   * The ppid field of a {@code stat} line, {@code pid (comm) state ppid ...}; -1 when unreadable.
   * The command name may hold spaces and parentheses, so the fields are read after its last ')'.
   */
  static long parentOf(Path stat) {
    try {
      String line = Files.readString(stat, StandardCharsets.UTF_8);
      int close = line.lastIndexOf(')');
      if (close < 0) {
        return -1;
      }
      String[] fields = line.substring(close + 1).strip().split("\\s+");
      return fields.length < 2 ? -1 : Long.parseLong(fields[1]);
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }
}
