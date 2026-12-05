package eu.wohlben.qits.agentsdaemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.jboss.logging.Logger;

/**
 * How the daemon's last run ended, kept on the work volume ({@code
 * /workspace/.qits-agents-daemon/run}) so that the next container can read it (qits-3204).
 *
 * <p>A run that is stopped in order — SIGTERM, SIGINT, SIGHUP, an exit — goes through {@link #end},
 * which writes {@code state=STOPPED} and the reason. A run that is SIGKILLed (an OOM kill, a {@code
 * kill -9}, a container killed from outside) never gets there: its record still says {@code
 * state=RUNNING}, with the last {@link #heartbeat} it wrote. {@link #begin} reads that, so the next
 * start can say in its log and its first report that the previous run died, and roughly when —
 * which a container log with no shutdown line cannot say.
 *
 * <p>Plain {@code key=value} lines. Written to a temp file and moved over the old one. A write that
 * fails is logged once per streak and never stops the daemon.
 */
final class RunRecord {

  private static final Logger LOG = Logger.getLogger(RunRecord.class);

  static final String RUNNING = "RUNNING";
  static final String STOPPED = "STOPPED";

  /**
   * What {@link #begin} found: the previous run ended without an orderly stop. {@code sentence} is
   * the log's, {@code detail} the short form a report carries.
   */
  record Finding(String sentence, String lastSeen) {

    String detail() {
      return "the previous run ended without an orderly stop (SIGKILL or OOM kill; last heartbeat "
          + lastSeen
          + ")";
    }
  }

  private final Path file;
  private final LongSupplier clock;
  private final Map<String, String> current = new LinkedHashMap<>();
  private boolean writeFailing;

  RunRecord(Path file, LongSupplier clock) {
    this.file = file;
    this.clock = clock;
  }

  /**
   * Records this run as started and answers what the previous record says about the run before
   * it: a finding when that run ended without an orderly stop, else null (no record, or a run
   * stopped in order, which is logged at INFO).
   */
  synchronized Finding begin(long pid, String version) {
    Map<String, String> previous = read();
    Finding finding = null;
    if (RUNNING.equals(previous.get("state"))) {
      String seen = previous.getOrDefault("seen", "?");
      String sentence =
          "the previous run (pid "
              + previous.getOrDefault("pid", "?")
              + ", "
              + previous.getOrDefault("version", "?")
              + ", started "
              + previous.getOrDefault("started", "?")
              + ") ended without an orderly stop; its last heartbeat was at "
              + seen
              + ": it was SIGKILLed (an OOM kill, most likely) or its container was killed";
      LOG.warnf("RunRecord: %s", sentence);
      finding = new Finding(sentence, seen);
    } else if (STOPPED.equals(previous.get("state"))) {
      LOG.infof(
          "RunRecord: the previous run (pid %s, started %s) stopped in order at %s: %s",
          previous.getOrDefault("pid", "?"),
          previous.getOrDefault("started", "?"),
          previous.getOrDefault("stopped", "?"),
          previous.getOrDefault("reason", "?"));
    }
    current.clear();
    current.put("state", RUNNING);
    current.put("pid", Long.toString(pid));
    current.put("version", version);
    current.put("started", now());
    current.put("seen", current.get("started"));
    write();
    return finding;
  }

  /** This run is still alive: the time it was last seen moves on. */
  synchronized void heartbeat() {
    if (!RUNNING.equals(current.get("state"))) {
      return;
    }
    current.put("seen", now());
    write();
  }

  /** This run stops in order, for {@code reason}. */
  synchronized void end(String reason) {
    if (current.isEmpty()) {
      return; // never begun: a container missing its environment keeps no record
    }
    current.put("state", STOPPED);
    current.put("stopped", now());
    current.put("reason", reason.replace('\n', ' '));
    write();
  }

  /** The record as it is on disk; empty when absent or unreadable. */
  Map<String, String> read() {
    Map<String, String> entries = new LinkedHashMap<>();
    if (!Files.isRegularFile(file)) {
      return entries;
    }
    try {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        int eq = line.indexOf('=');
        if (eq > 0) {
          entries.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
        }
      }
    } catch (IOException e) {
      LOG.warnf("RunRecord: %s not read: %s", file, e.getMessage());
    }
    return entries;
  }

  private String now() {
    return Instant.ofEpochMilli(clock.getAsLong()).truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private void write() {
    StringBuilder text = new StringBuilder();
    current.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
    try {
      Files.createDirectories(file.getParent());
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.writeString(tmp, text, StandardCharsets.UTF_8);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      if (writeFailing) {
        writeFailing = false;
        LOG.infof("RunRecord: %s is written again", file);
      }
    } catch (IOException | RuntimeException e) {
      if (!writeFailing) {
        writeFailing = true;
        LOG.warnf("RunRecord: %s not written: %s", file, e.getMessage());
      }
    }
  }
}
