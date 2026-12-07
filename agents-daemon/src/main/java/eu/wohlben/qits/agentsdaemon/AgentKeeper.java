package eu.wohlben.qits.agentsdaemon;

import eu.wohlben.qits.agents.AgentLaunchMode;
import eu.wohlben.qits.agents.AgentLaunchRequest;
import eu.wohlben.qits.agents.AgentMcpScope;
import eu.wohlben.qits.agents.AgentSurface;
import eu.wohlben.qits.agents.AgentSurfaceConfiguration;
import eu.wohlben.qits.agents.AgentSurfaceConfigurations;
import eu.wohlben.qits.agents.AgentType;
import eu.wohlben.qits.commands.GuardedInput;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * The agent's one kept session: launched, relaunched, replaced on a new generation, fed its turns,
 * and reported — all against qits-agents-service's doors.
 *
 * <ul>
 *   <li><b>Launch.</b> {@code launch} is read at start, every 30 s, and on every {@code
 *       ProjectAgentChanged} for this agent. The session is an interactive, {@code
 *       REPOSITORY}-scoped launch of surface {@code project.agent} in {@code /workspace/<wrapper>},
 *       with the launch's model and effort, and an appended system prompt of {@link OverseerBrief}
 *       then the launch's {@code brief}.
 *   <li><b>Crash.</b> The session exits while the generation is unchanged: relaunched on {@code
 *       SessionLadder}'s ladder — 5 s doubling to 5 min, reset after 10 min up, never giving up —
 *       resuming {@code launch.sessionId} (else the last session seen) when the {@link
 *       SessionLedger} places it at the launch's generation and its transcript is on the credential
 *       volume. A session the ledger does not place there is never resumed: a new container at a
 *       new generation would otherwise resume the previous generation's session, which {@code
 *       launch.sessionId} still names. A resumed session — after a crash, an OOM kill, or a new
 *       container at the same generation (a spec roll) — runs in a new harness process, so the
 *       subagents of the old one are gone: it begins with the {@link ResumeNotice}, typed once,
 *       before any turn, and taken as a turn is (its UserPromptSubmit), at most {@value
 *       #TAKE_TRIES} times.
 *   <li><b>New generation.</b> {@code launch.generation} exceeds the running one: the session is
 *       ended and a <em>fresh</em> one launched (no resume); the pending turns follow it, RECOVERY
 *       first.
 *   <li><b>Recovery.</b> Every fresh session at a generation past the first — and never a resumed
 *       one, which gets the resume notice instead — begins with that
 *       generation's recovery prompt: the pending RECOVERY turn of the generation when there is
 *       one, else the row's {@code recoveryPrompt} — the RECOVERY turn may already have been
 *       acknowledged by a container that died before its session took it. Typed once per session;
 *       a pending RECOVERY turn of the generation is acknowledged, not retyped, once the session
 *       took the prompt.
 *   <li><b>Turns</b> are read every 10 s and right after a launch, queued (FIFO of 16, RECOVERY
 *       first, then by {@code createdAt}) and typed one at a time at the session's next idle, as
 *       {@code FrontDeskInbox} does. A typed turn is acknowledged with {@code delivered} only once
 *       the session took it — its {@code UserPromptSubmit} hook (BUSY) for that command — while
 *       the session is still the running generation's and the daemon is not stopping. Until then
 *       nothing else is typed; a session that ends first leaves the turn pending, for the next one.
 *       Not taken within {@code takeTimeoutMs} (120 s) while the session idles: typed again, at most
 *       {@value #TAKE_TRIES} times in all; then left pending, named in the next report's detail, and
 *       the session goes on with the turns after it.
 *   <li><b>Failed turns.</b> A turn an API error ended (the StopFailure hook, {@code FAILED_TURN})
 *       leaves the session idle, but what it took — a turn, the recovery prompt or the resume
 *       notice — is lost to it. The keeper keeps its own copy of what the session last took and
 *       puts it back, before anything else, to be typed again once a backoff ran out: {@code
 *       failedTurnBackoffMs} (1 min) doubling to {@code maxFailedTurnBackoffMs} (30 min), never
 *       giving up while the generation stands. Nothing is typed during the backoff. The copy is
 *       not a turn of the inbox again: it was acknowledged when first taken and is never
 *       acknowledged twice, and the turns poll skips it as it skips every acknowledged turn. Only a
 *       Stop (IDLE — the turn ended well) ends the streak; the idle-prompt Notification (IDLE_PROMPT)
 *       follows a failed turn as well and ends nothing. A launch, a stop or a retirement forgets
 *       the streak.
 *   <li><b>Report</b>: STARTING at launch, IDLE/BUSY from the harness hooks, EXITED or FAILED on
 *       exit, always with the running generation and a session id the ledger does not place at
 *       another generation. A failed turn is IDLE with detail {@code turn failed (<n> in a row):
 *       <error>}, carried by every report until a turn ends well.
 *   <li><b>Stopping</b> (the container stops): {@link #stop} before the sessions are terminated;
 *       from then on nothing is typed, acknowledged, reported or launched.
 *   <li><b>Retired</b> ({@code launch} answers 409): the session is stopped and the keeper idles,
 *       still reading {@code launch} in case the agent is declared again.
 *   <li><b>Migration</b> (qits-3212, {@code launch.migration}): REQUESTED ends the session as a stop
 *       does and holds every launch; the {@link Migrator}'s leftover check runs once per move. Its
 *       findings, unforced, are reported REFUSED and the session is launched again, resuming as a
 *       restart would; otherwise the state is packed, uploaded and reported READY, and the session
 *       stays ended (the container is removed next). An upload or report that fails is tried again
 *       on the next {@code launch} read. PACKED and MOVING hold. RESTORING, before the first launch
 *       of the move: the bundle is fetched and restored, a carried session placed in the ledger at
 *       the launch's generation (so the launch resumes it), RESTORED reported (again on the next
 *       read if it failed), and the launch goes on.
 * </ul>
 *
 * <p><b>Threading.</b> Every step runs on the one {@link Scheduler} thread; hook activity arrives on
 * the webhook's thread and is handed over.
 */
final class AgentKeeper {

  private static final Logger LOG = Logger.getLogger(AgentKeeper.class);

  /** The inbox bound, as FrontDeskInbox's. */
  static final int CAPACITY = 16;

  /** The longest detail a report carries. */
  static final int DETAIL_LIMIT = 200;

  /**
   * Cadences and the ladders, in milliseconds: the relaunch ladder ({@code initialBackoffMs} doubling
   * to {@code maxBackoffMs}) and the failed-turn ladder ({@code failedTurnBackoffMs} doubling to
   * {@code maxFailedTurnBackoffMs}).
   */
  record Timing(
      long initialBackoffMs,
      long maxBackoffMs,
      long resetAfterMs,
      long launchPollMs,
      long turnsPollMs,
      long watchMs,
      long startGraceMs,
      long takeTimeoutMs,
      long failedTurnBackoffMs,
      long maxFailedTurnBackoffMs) {

    static final Timing DEFAULT =
        new Timing(5_000, 300_000, 600_000, 30_000, 10_000, 2_000, 30_000, 120_000, 60_000, 1_800_000);
  }

  /** How often one thing is typed into one session before it is left pending. */
  static final int TAKE_TRIES = 3;

  /** What one launch asks the harness library for. */
  record Plan(AgentLaunchRequest request, AgentSurfaceConfiguration configuration, int generation) {}

  /** What the keeper needs of the harness library, behind one seam a test can fake. */
  interface Harness {

    /** Launches the session; answers its command id. Throws when it did not launch. */
    String launch(Plan plan);

    boolean running(String commandId);

    Optional<Integer> exitCode(String commandId);

    /** The harness session id the command reported, once it has. */
    Optional<String> sessionId(String commandId);

    /** Whether {@code sessionId}'s transcript is on the credential volume, so it can be resumed. */
    boolean transcriptExists(String sessionId);

    boolean terminate(String commandId);

    /** Types {@code text} and Enter into the session, unless a person left a draft there. */
    GuardedInput type(String commandId, String text);
  }

  /** Runs a step later, on the keeper's one thread. */
  interface Scheduler {
    void schedule(Runnable step, long delayMs);
  }

  /**
   * What a move needs of the container's volumes (qits-3212), behind one seam a test can fake;
   * {@link Migration} is the real one. Each may throw; the keeper tries again on its next read.
   */
  interface Migrator {

    /** The work a purge of the work volume would lose, read-only; empty when none. */
    List<String> leftovers();

    /**
     * The memory and, when {@code sessionId} is not null and its transcript is there, that session;
     * over the cap, the memory alone. {@code bytes} null when there is nothing at all.
     */
    MigrationBundle.Packed pack(String sessionId, int generation);

    /** Restores {@code bundle}; the carried session whose transcript it wrote, if any. */
    Optional<String> restore(byte[] bundle);

    /** No volumes: nothing to lose, nothing to pack, nothing restored. */
    Migrator NONE =
        new Migrator() {
          @Override
          public List<String> leftovers() {
            return List.of();
          }

          @Override
          public MigrationBundle.Packed pack(String sessionId, int generation) {
            return new MigrationBundle.Packed(null, null);
          }

          @Override
          public Optional<String> restore(byte[] bundle) {
            return Optional.empty();
          }
        };
  }

  private final AgentsDoors doors;
  private final Harness harness;
  private final Scheduler scheduler;
  private final LongSupplier clock;
  private final Timing timing;
  private final String project;
  private final String name;
  private final String wrapper;
  private final Supplier<String> pendingDetail;
  private final SessionLedger ledger;
  private final Migrator migrator;

  // --- keeper-thread state ---------------------------------------------------------------------
  private volatile AgentsDoors.Launch launch;
  private boolean retired;
  private volatile String commandId;
  private volatile int runningGeneration = -1;
  private volatile String sessionId;
  private long launchedAt;
  private long backoffMs;
  /** Bumped on every launch and stop, so a relaunch scheduled before is void. */
  private long epoch;
  private boolean relaunchPending;
  private String activity;
  private long typedAt = -1;
  private final List<AgentsDoors.Turn> queue = new ArrayList<>();
  /** Taken by a session (its BUSY came); still owed an acknowledgement. */
  private final Set<UUID> taken = new HashSet<>();
  private final Set<UUID> acknowledged = new HashSet<>();
  private String lastReport;
  /** What was typed into {@code commandId} and not yet taken; nothing else is typed meanwhile. */
  private InFlight inFlight;
  /** The generation whose recovery prompt the running (fresh) session still owes, else -1. */
  private int recoveryOwed = -1;
  /** The running (resumed) session still owes the {@link ResumeNotice}. */
  private boolean resumeNoticeOwed;
  /** What the running session last took from the keeper, until its turn ends or fails. */
  private InFlight lastTaken;
  /** What a failed turn put back: typed before anything else once the failure backoff ran out. */
  private InFlight retype;
  /** Turns of the running session an API error ended in a row; 0 since its last good one. */
  private int failedTurns;
  /** Nothing is typed before this clock time (the failure backoff); -1 when none runs. */
  private long failedUntil = -1;
  /** The failure the reports carry until a turn ends well, else null. */
  private String failureDetail;
  /** The command that took the running generation's recovery prompt, else null. */
  private String recoveryTakenBy;
  /** Set once, from the shutdown thread: the container is stopping. */
  private volatile boolean stopping;

  /**
   * {@code text} typed into {@code commandId} at {@code generation}: a turn of the inbox, the
   * {@link ResumeNotice} ({@code notice}), or (turn null) the row's recovery prompt; {@code recovery}
   * when it is that generation's recovery prompt; {@code retry} when it is typed again after a turn
   * of it failed — already taken once, so never acknowledged again.
   */
  private record InFlight(
      String commandId,
      AgentsDoors.Turn turn,
      String text,
      boolean recovery,
      boolean notice,
      boolean retry,
      int generation,
      long typedAt) {

    String what() {
      return notice ? "the resume notice" : turn == null ? "the recovery prompt" : turn.kind() + " turn " + turn.id();
    }

    String key() {
      String key = notice ? "resume-notice" : turn == null ? "recovery-" + generation : turn.id().toString();
      return retry ? "retry-" + key : key;
    }

    String notTaken() {
      String which = notice ? "resume notice" : turn == null ? "recovery prompt" : "turn " + turn.id();
      return which + " not taken after " + TAKE_TRIES + " tries";
    }

    /** This, to be typed again after a failed turn, at {@code at}. */
    InFlight again(String into, long at) {
      return new InFlight(into, turn, text, recovery, notice, true, generation, at);
    }
  }

  /** Times each thing was typed into the running session, by {@link InFlight#key}. */
  private final Map<String, Integer> tries = new java.util.HashMap<>();
  /** Typed {@value #TAKE_TRIES} times into the running session and never taken: left pending. */
  private final Set<String> givenUp = new HashSet<>();
  /** A detail the next report carries, once. */
  private String owedDetail;

  // --- moves (qits-3212), keeper-thread state --------------------------------------------------
  /** Moves packed and reported READY: the session stays ended until the container is removed. */
  private final Set<UUID> packedMoves = new HashSet<>();
  /** Moves refused, with the findings the refusal carries; the session runs again. */
  private final Map<UUID, List<String>> refusedMoves = new java.util.HashMap<>();
  /** Refusals whose report has not landed yet. */
  private final Set<UUID> refusalsOwed = new HashSet<>();
  /** Moves whose bundle was fetched and restored here (or held none): launches go on. */
  private final Set<UUID> restoredMoves = new HashSet<>();
  /** Moves whose RESTORED report landed. */
  private final Set<UUID> restoreReported = new HashSet<>();

  AgentKeeper(
      AgentsDoors doors,
      Harness harness,
      Scheduler scheduler,
      LongSupplier clock,
      Timing timing,
      String project,
      String name,
      String wrapper,
      Supplier<String> pendingDetail,
      SessionLedger ledger) {
    this(doors, harness, scheduler, clock, timing, project, name, wrapper, pendingDetail, ledger, Migrator.NONE);
  }

  AgentKeeper(
      AgentsDoors doors,
      Harness harness,
      Scheduler scheduler,
      LongSupplier clock,
      Timing timing,
      String project,
      String name,
      String wrapper,
      Supplier<String> pendingDetail,
      SessionLedger ledger,
      Migrator migrator) {
    this.doors = doors;
    this.harness = harness;
    this.scheduler = scheduler;
    this.clock = clock;
    this.timing = timing;
    this.project = project;
    this.name = name;
    this.wrapper = wrapper;
    this.pendingDetail = pendingDetail == null ? () -> null : pendingDetail;
    this.ledger = ledger == null ? SessionLedger.inMemory() : ledger;
    this.migrator = migrator == null ? Migrator.NONE : migrator;
    this.backoffMs = timing.initialBackoffMs();
  }

  // --- entry points, from any thread -----------------------------------------------------------

  /** Starts the three loops: launch every 30 s, turns every 10 s, the session's exit every 2 s. */
  void start() {
    scheduler.schedule(this::refreshLoop, 0);
    scheduler.schedule(this::turnsLoop, timing.turnsPollMs());
    scheduler.schedule(this::watchLoop, timing.watchMs());
  }

  /** Reads {@code launch} again soon: a {@code ProjectAgentChanged} for this agent arrived. */
  void refreshSoon() {
    scheduler.schedule(this::refresh, 0);
  }

  /** A hook reported the session's activity. */
  void activity(String commandId, String state, String sessionId) {
    activity(commandId, state, sessionId, null);
  }

  /** A hook reported the session's activity; {@code error} is a failed turn's (see HookWebhook). */
  void activity(String commandId, String state, String sessionId, String error) {
    scheduler.schedule(() -> onActivity(commandId, state, sessionId, error), 0);
  }

  /**
   * The container is stopping: from now on nothing is typed, acknowledged, reported or launched. A
   * turn typed and not yet taken stays pending at the service, for the next container's session.
   * Called before the sessions are terminated.
   */
  void stop() {
    if (!stopping) {
      stopping = true;
      LOG.info("AgentKeeper stopping: no turn is acknowledged from now on");
    }
  }

  /** The project id {@code launch} names; null before the first answer. */
  String projectId() {
    AgentsDoors.Launch current = launch;
    return current == null || current.projectId() == null ? null : current.projectId().toString();
  }

  /**
   * The project {@code launch} names, by its id and its slug, as an event may name it
   * (qits-2980); null before the first answer.
   */
  EventFollower.Project project() {
    AgentsDoors.Launch current = launch;
    return current == null || current.projectId() == null
        ? null
        : new EventFollower.Project(current.projectId().toString(), current.project());
  }

  /** The running session's id, once known; else the last one, or null. */
  String sessionId() {
    return sessionId;
  }

  /** The generation of the running (or last) session; -1 before the first launch. */
  int generation() {
    return runningGeneration;
  }

  /** The command id of the running session, or null. */
  String commandId() {
    return commandId;
  }

  // --- the loops -------------------------------------------------------------------------------

  private void refreshLoop() {
    refresh();
    scheduler.schedule(this::refreshLoop, timing.launchPollMs());
  }

  private void turnsLoop() {
    pollTurns();
    scheduler.schedule(this::turnsLoop, timing.turnsPollMs());
  }

  private void watchLoop() {
    watch();
    scheduler.schedule(this::watchLoop, timing.watchMs());
  }

  // --- keeper-thread steps ---------------------------------------------------------------------

  /** Reads {@code launch} and converges: launch, replace on a new generation, or stop if retired. */
  void refresh() {
    if (stopping || !readLaunch()) {
      return;
    }
    if (retired) {
      return;
    }
    if (migrate()) {
      return; // a move holds the session
    }
    if (commandId != null && launch.generation() > runningGeneration) {
      LOG.infof(
          "AgentKeeper: generation %d replaces %d; ending session %s and launching a fresh one",
          launch.generation(), runningGeneration, commandId);
      stopSession();
      launchNow(true);
    } else if (commandId == null && runningGeneration >= 0 && launch.generation() > runningGeneration) {
      // Waiting out a backoff when the generation moved: the new one starts now, fresh.
      launchNow(true);
    } else if (commandId == null && !relaunchPending) {
      launchNow(false);
    }
  }

  /** Reads {@code launch}. False when the door did not answer usefully (nothing changes then). */
  private boolean readLaunch() {
    AgentsDoors.Launch next;
    try {
      next = doors.launch();
    } catch (AgentsDoors.Retired e) {
      onRetired(e.getMessage());
      return false;
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: launch not read: %s", e.getMessage());
      return launch != null && !retired;
    }
    if (retired) {
      LOG.infof("AgentKeeper: the agent is declared again at generation %d", next.generation());
      retired = false;
    }
    launch = next;
    return true;
  }

  private void onRetired(String why) {
    if (!retired) {
      LOG.infof("AgentKeeper: the agent is retired (%s); stopping its session and idling", why);
    }
    retired = true;
    epoch++;
    relaunchPending = false;
    queue.clear();
    inFlight = null;
    clearFailures();
    if (commandId != null) {
      stopSession();
      report(AgentsDoors.Report.EXITED, "retired");
    }
  }

  /** Ends the running session; its exit is not a crash, so nothing relaunches it. */
  private void stopSession() {
    String ending = commandId;
    epoch++;
    commandId = null;
    activity = null;
    typedAt = -1;
    clearFailures();
    if (inFlight != null) {
      LOG.infof("AgentKeeper: %s typed into %s was not taken; it stays pending", inFlight.what(), ending);
      inFlight = null;
    }
    try {
      harness.terminate(ending);
    } catch (RuntimeException e) {
      LOG.warnf("AgentKeeper: could not end session %s: %s", ending, e.getMessage());
    }
  }

  /**
   * Launches the session: fresh, or resuming what {@code launch} (else the last session) names —
   * only a session the ledger places at the launch's generation.
   */
  private void launchNow(boolean fresh) {
    if (launch == null || retired || stopping || heldByMove()) {
      return;
    }
    epoch++;
    relaunchPending = false;
    int generation = launch.generation();
    String resume = null;
    if (!fresh) {
      resume = resumable(launch.sessionId(), generation);
      if (resume == null && sessionId != null && !sessionId.equals(launch.sessionId())) {
        resume = resumable(sessionId, generation);
      }
    }
    Plan plan = new Plan(request(resume), configuration(launch), generation);
    if (fresh) {
      // Whatever was queued was for the session being replaced: the inbox is read again below.
      queue.clear();
    }
    inFlight = null;
    tries.clear();
    givenUp.clear();
    runningGeneration = generation;
    sessionId = resume;
    // A fresh session knows nothing: past the first generation it begins with the recovery prompt.
    recoveryOwed = resume == null && generation > 1 ? generation : -1;
    // A resumed one remembers everything but its subagents, which died with the old process.
    resumeNoticeOwed = resume != null;
    recoveryTakenBy = null;
    clearFailures();
    report(AgentsDoors.Report.STARTING, null);
    String launched;
    try {
      launched = harness.launch(plan);
    } catch (RuntimeException e) {
      String why = "launch failed: " + e.getMessage();
      LOG.warnf("AgentKeeper: %s", why);
      report(AgentsDoors.Report.FAILED, why);
      scheduleRelaunch(nextBackoff());
      return;
    }
    commandId = launched;
    launchedAt = clock.getAsLong();
    activity = null;
    typedAt = -1;
    LOG.infof(
        "AgentKeeper launched %s at generation %d (%s)",
        commandId, generation, resume == null ? "fresh" : "resuming " + resume);
    try {
      harness.sessionId(launched).ifPresent(this::learnSession);
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: session id of %s not read yet: %s", launched, e.getMessage());
    }
    pollTurns();
  }

  /**
   * {@code candidate}, when the ledger places it at {@code generation} and its transcript is on the
   * credential volume; else null.
   */
  private String resumable(String candidate, int generation) {
    if (candidate == null) {
      return null;
    }
    OptionalInt belongs = ledger.generationOf(candidate);
    if (belongs.isEmpty() || belongs.getAsInt() != generation) {
      LOG.infof(
          "AgentKeeper: not resuming %s at generation %d: it belongs to %s",
          candidate,
          generation,
          belongs.isEmpty() ? "no generation this daemon recorded" : "generation " + belongs.getAsInt());
      return null;
    }
    return transcriptPresent(candidate) ? candidate : null;
  }

  /** The running command reported {@code id}: it is this generation's session. */
  private void learnSession(String id) {
    if (id == null || id.isBlank() || commandId == null) {
      return;
    }
    sessionId = id;
    ledger.record(id, runningGeneration);
  }

  private void scheduleRelaunch(long delayMs) {
    relaunchPending = true;
    long scheduledIn = epoch;
    scheduler.schedule(
        () -> {
          if (scheduledIn != epoch || commandId != null || stopping) {
            return;
          }
          relaunchPending = false;
          readLaunch();
          if (retired || launch == null) {
            return;
          }
          launchNow(runningGeneration >= 0 && launch.generation() > runningGeneration);
        },
        delayMs);
  }

  /** Notices the session's exit, and its session id once the harness reports one. */
  void watch() {
    if (commandId == null || stopping) {
      return;
    }
    Optional<String> reported = harness.sessionId(commandId);
    if (reported.isPresent() && !reported.get().equals(sessionId)) {
      learnSession(reported.get());
      if (activity != null) {
        report(activity, null);
      }
    }
    if (harness.running(commandId)) {
      return;
    }
    String exited = commandId;
    int code = harness.exitCode(exited).orElse(-1);
    commandId = null;
    activity = null;
    typedAt = -1;
    clearFailures();
    if (inFlight != null) {
      LOG.infof("AgentKeeper: %s typed into %s was not taken; it stays pending", inFlight.what(), exited);
      inFlight = null;
    }
    if (clock.getAsLong() - launchedAt >= timing.resetAfterMs()) {
      backoffMs = timing.initialBackoffMs();
    }
    long delay = nextBackoff();
    String detail = "exit " + code + "; relaunching in " + (delay / 1000) + " s";
    // Never the daemon's end, a clean exit 0 included: the session is relaunched in place.
    LOG.infof("AgentKeeper: session %s exited (%s): %s", exited, detail, SessionEnd.describe(code));
    report(AgentsDoors.Report.EXITED, detail);
    scheduleRelaunch(delay);
  }

  /** Reads the pending turns and queues the new ones; types one if the session is idle. */
  void pollTurns() {
    if (retired || launch == null || stopping) {
      return;
    }
    List<AgentsDoors.Turn> pending;
    try {
      pending = doors.pendingTurns();
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: turns not read: %s", e.getMessage());
      return;
    }
    for (AgentsDoors.Turn turn : pending) {
      if (acknowledged.contains(turn.id())) {
        continue;
      }
      if (taken.contains(turn.id())) {
        acknowledge(turn); // taken, but the acknowledgement did not land: owed, not retyped
        continue;
      }
      if (inFlight != null && inFlight.turn() != null && inFlight.turn().id().equals(turn.id())) {
        continue; // typed, not yet taken
      }
      if (givenUp.contains(turn.id().toString())) {
        continue; // never taken by this session: left pending, for the next one
      }
      if (recoveryTaken(turn)) {
        // This session already took its generation's recovery prompt: the same text, not retyped.
        taken.add(turn.id());
        acknowledge(turn);
        continue;
      }
      boolean queued = queue.stream().anyMatch(q -> q.id().equals(turn.id()));
      if (!queued && queue.size() < CAPACITY) {
        queue.add(turn);
      }
    }
    queue.sort(ORDER);
    flushOne();
  }

  /** RECOVERY first, then oldest first. */
  static final Comparator<AgentsDoors.Turn> ORDER =
      Comparator.comparing((AgentsDoors.Turn t) -> !t.recovery())
          .thenComparing(t -> t.createdAt() == null ? "" : t.createdAt());

  void onActivity(String forCommand, String state, String reportedSession) {
    onActivity(forCommand, state, reportedSession, null);
  }

  /**
   * One hook's word, as HookWebhook maps it: IDLE (a Stop — the turn ended well — or a
   * SessionStart), IDLE_PROMPT (idle, but no proof of a good turn: it follows a failed one too),
   * FAILED_TURN (an API error ended the turn, {@code error} says which), BUSY, WAITING, ENDED.
   */
  void onActivity(String forCommand, String state, String reportedSession, String error) {
    if (stopping || forCommand == null || !forCommand.equals(commandId) || state == null) {
      return;
    }
    if (reportedSession != null && !reportedSession.isBlank()) {
      learnSession(reportedSession);
    }
    switch (state) {
      case "IDLE" -> {
        turnEnded();
        activity = AgentsDoors.Report.IDLE;
        report(AgentsDoors.Report.IDLE, null);
        flushOne();
      }
      case HookWebhook.IDLE_PROMPT -> {
        activity = AgentsDoors.Report.IDLE;
        report(AgentsDoors.Report.IDLE, null);
        flushOne();
      }
      case HookWebhook.FAILED_TURN -> turnFailed(error);
      case "BUSY", "WAITING" -> {
        activity = AgentsDoors.Report.BUSY;
        typedAt = -1;
        if ("BUSY".equals(state)) {
          if (inFlight == null) {
            lastTaken = null; // a prompt the keeper did not type: a failure of it is not retyped
          }
          onTaken(forCommand); // UserPromptSubmit: the session took what was typed
        }
        report(AgentsDoors.Report.BUSY, null);
      }
      default -> {
        // ENDED: the watch sees the exit and decides what follows.
      }
    }
  }

  /**
   * A Stop: the session's turn ended well. Whatever it last took is done with, and a failure streak
   * ends — the backoff, the count and the reports' failure detail. What a failure put back to be
   * typed again is still owed: it was not what just succeeded.
   */
  private void turnEnded() {
    lastTaken = null;
    if (failedTurns > 0) {
      LOG.infof("AgentKeeper: %s ended a turn well after %d failed ones", commandId, failedTurns);
    }
    failedTurns = 0;
    failedUntil = -1;
    failureDetail = null;
  }

  /**
   * A StopFailure: an API error ended the session's turn. What it last took (a turn, the recovery
   * prompt or the resume notice; acknowledged already, never again) is put back first, to be typed
   * again once the failure backoff — {@code failedTurnBackoffMs} doubling to {@code
   * maxFailedTurnBackoffMs} — ran out; nothing is typed meanwhile. The reports carry the failure
   * until a turn ends well. Retried for as long as the session runs.
   */
  private void turnFailed(String error) {
    activity = AgentsDoors.Report.IDLE;
    typedAt = -1;
    failedTurns++;
    long delay = timing.failedTurnBackoffMs();
    for (int i = 1; i < failedTurns && delay < timing.maxFailedTurnBackoffMs(); i++) {
      delay = Math.min(timing.maxFailedTurnBackoffMs(), Math.max(1, delay) * 2);
    }
    failedUntil = clock.getAsLong() + delay;
    failureDetail = "turn failed (" + failedTurns + " in a row)" + (error == null ? "" : ": " + error);
    if (lastTaken != null && retype == null) {
      retype = lastTaken.again(commandId, -1);
      tries.remove(retype.key()); // each failure earns the retype its own TAKE_TRIES
      givenUp.remove(retype.key());
    }
    lastTaken = null;
    LOG.warnf(
        "AgentKeeper: a turn of %s failed (%d in a row: %s); %s in %d s",
        commandId,
        failedTurns,
        error == null ? "no error named" : error,
        retype == null ? "typing nothing" : "typing " + retype.what() + " again",
        delay / 1000);
    report(AgentsDoors.Report.IDLE, failureDetail);
    long scheduledIn = epoch;
    scheduler.schedule(
        () -> {
          if (scheduledIn == epoch) {
            flushOne();
          }
        },
        delay);
  }

  /** Forgets a failure streak and what it would retype: the session it was about is gone. */
  private void clearFailures() {
    lastTaken = null;
    retype = null;
    failedTurns = 0;
    failedUntil = -1;
    failureDetail = null;
  }

  /**
   * Types the next thing into the session, if it is idle, up for the running generation, not still
   * taking the last one and not backing off a failed turn: what a failed turn put back, else the
   * resume notice a resumed session owes, else the recovery prompt a fresh session owes, else the
   * first queued turn.
   */
  private void flushOne() {
    if (stopping || commandId == null || !AgentsDoors.Report.IDLE.equals(activity)) {
      return;
    }
    if (inFlight != null && !untake()) {
      return;
    }
    if (launch == null || launch.generation() != runningGeneration) {
      return; // a generation switch is due: the next session gets the turns
    }
    if (failedUntil >= 0 && clock.getAsLong() < failedUntil) {
      return; // the failure backoff: its scheduled step flushes again
    }
    if (typedAt >= 0 && clock.getAsLong() - typedAt < timing.startGraceMs()) {
      return;
    }
    if (retype != null) {
      typeAgain();
      return;
    }
    if (resumeNoticeOwed) {
      typeResumeNotice();
      return;
    }
    if (recoveryOwed == runningGeneration) {
      Optional<AgentsDoors.Turn> pending =
          queue.stream().filter(t -> t.recovery() && t.generation() == runningGeneration).findFirst();
      if (pending.isPresent()) {
        typeTurn(pending.get(), true);
      } else {
        typeRecoveryFromRow();
      }
      return;
    }
    if (!queue.isEmpty()) {
      typeTurn(queue.getFirst(), false);
    }
  }

  /**
   * What is in flight was not taken within {@code takeTimeoutMs} while the session sits idle: put
   * back to be typed again, or — after {@value #TAKE_TRIES} tries — left pending and named on the
   * next report. True when nothing is in flight any more.
   */
  private boolean untake() {
    InFlight typed = inFlight;
    long waited = clock.getAsLong() - typed.typedAt();
    if (waited < timing.takeTimeoutMs()) {
      return false;
    }
    inFlight = null;
    typedAt = -1;
    if (tries.getOrDefault(typed.key(), 0) >= TAKE_TRIES) {
      givenUp.add(typed.key());
      if (typed.recovery()) {
        recoveryOwed = -1; // the session goes on without it; the next fresh one owes it again
      }
      if (typed.notice()) {
        resumeNoticeOwed = false; // likewise: the next resumed one owes it again
      }
      LOG.warnf(
          "AgentKeeper: %s typed into %s was not taken after %d tries; left pending",
          typed.what(), typed.commandId(), TAKE_TRIES);
      owedDetail = typed.notTaken();
      report(AgentsDoors.Report.IDLE, null);
      return true;
    }
    LOG.warnf(
        "AgentKeeper: %s typed into %s was not taken within %d s; typing it again",
        typed.what(), typed.commandId(), timing.takeTimeoutMs() / 1000);
    if (typed.retry()) {
      retype = typed; // still before anything else; never into the queue, it was acknowledged
    } else if (typed.turn() != null) {
      queue.removeIf(t -> t.id().equals(typed.turn().id()));
      queue.addFirst(typed.turn()); // first again; a RECOVERY one is still what flushOne owes
    }
    // A recovery prompt from the row or the resume notice: still owed, so it is typed again.
    return true;
  }

  private void typeTurn(AgentsDoors.Turn turn, boolean recovery) {
    if (givenUp.contains(turn.id().toString())) {
      return;
    }
    if (!type(turn.text(), turn.id().toString())) {
      return;
    }
    queue.remove(turn);
    typedAt = clock.getAsLong();
    inFlight = new InFlight(commandId, turn, turn.text(), recovery, false, false, runningGeneration, typedAt);
    tries.merge(inFlight.key(), 1, Integer::sum);
    LOG.infof("AgentKeeper typed %s turn %s into %s", turn.kind(), turn.id(), commandId);
  }

  /** The running generation's recovery prompt, from the row: no RECOVERY turn of it is pending. */
  private void typeRecoveryFromRow() {
    AgentsDoors.Agent row;
    try {
      row = doors.agent();
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: the agent's row not read (recovery prompt owed): %s", e.getMessage());
      return; // owed still: the next idle or turns poll asks again, and nothing else is typed first
    }
    if (row.generation() != runningGeneration) {
      LOG.debugf(
          "AgentKeeper: the row is at generation %d, the session at %d; the recovery prompt waits",
          row.generation(), runningGeneration);
      return;
    }
    if (row.recoveryPrompt().isBlank()) {
      recoveryOwed = -1;
      flushOne();
      return;
    }
    if (!type(row.recoveryPrompt(), "the recovery prompt")) {
      return;
    }
    typedAt = clock.getAsLong();
    inFlight = new InFlight(commandId, null, row.recoveryPrompt(), true, false, false, runningGeneration, typedAt);
    tries.merge(inFlight.key(), 1, Integer::sum);
    LOG.infof(
        "AgentKeeper typed the generation %d recovery prompt into %s (from the agent's row)",
        runningGeneration, commandId);
  }

  /** What a failed turn put back, typed again; taken, it is not acknowledged a second time. */
  private void typeAgain() {
    InFlight again = retype;
    if (!type(again.text(), again.what())) {
      return;
    }
    retype = null;
    typedAt = clock.getAsLong();
    inFlight = again.again(commandId, typedAt);
    tries.merge(inFlight.key(), 1, Integer::sum);
    LOG.infof("AgentKeeper typed %s into %s again, after a failed turn", again.what(), commandId);
  }

  /** The resumed session's {@link ResumeNotice}: typed once, before any queued turn. */
  private void typeResumeNotice() {
    String text = ResumeNotice.text();
    if (!type(text, "the resume notice")) {
      return;
    }
    typedAt = clock.getAsLong();
    inFlight = new InFlight(commandId, null, text, false, true, false, runningGeneration, typedAt);
    tries.merge(inFlight.key(), 1, Integer::sum);
    LOG.infof("AgentKeeper typed the resume notice into %s", commandId);
  }

  /** Types {@code text} into the running session; true when it was written. */
  private boolean type(String text, String what) {
    GuardedInput written;
    try {
      written = harness.type(commandId, text);
    } catch (RuntimeException e) {
      LOG.warnf("AgentKeeper: %s not typed: %s", what, e.getMessage());
      return false;
    }
    if (written != GuardedInput.WRITTEN) {
      LOG.debugf("AgentKeeper: %s kept (%s)", what, written);
      return false;
    }
    return true;
  }

  /**
   * {@code forCommand} submitted a prompt: what was typed into it is taken, and acknowledged — unless
   * the daemon is stopping or the generation is being replaced, when it stays pending.
   */
  private void onTaken(String forCommand) {
    InFlight typed = inFlight;
    if (typed == null || !typed.commandId().equals(forCommand)) {
      return;
    }
    inFlight = null;
    if (stopping
        || launch == null
        || typed.generation() != runningGeneration
        || launch.generation() != runningGeneration) {
      LOG.infof(
          "AgentKeeper: %s taken by %s at generation %d is not acknowledged: the generation is being replaced",
          typed.what(), forCommand, typed.generation());
      return;
    }
    lastTaken = typed;
    if (typed.retry()) {
      LOG.infof("AgentKeeper: %s took %s again", forCommand, typed.what());
      return; // acknowledged (or owed) when it was first taken: never twice
    }
    if (typed.notice()) {
      resumeNoticeOwed = false;
      LOG.infof("AgentKeeper: %s took the resume notice", forCommand);
    }
    if (typed.recovery()) {
      recoveryOwed = -1;
      recoveryTakenBy = forCommand;
      LOG.infof("AgentKeeper: %s took the generation %d recovery prompt", forCommand, runningGeneration);
    }
    if (typed.turn() != null) {
      taken.add(typed.turn().id());
      acknowledge(typed.turn());
    }
    if (typed.recovery()) {
      // A pending RECOVERY turn of this generation carries the same text: acknowledged, not retyped.
      for (AgentsDoors.Turn turn : List.copyOf(queue)) {
        if (recoveryTaken(turn)) {
          queue.remove(turn);
          taken.add(turn.id());
          acknowledge(turn);
        }
      }
    }
  }

  /** {@code turn} is the running generation's RECOVERY, and the running session took that prompt. */
  private boolean recoveryTaken(AgentsDoors.Turn turn) {
    return turn.recovery()
        && turn.generation() == runningGeneration
        && commandId != null
        && commandId.equals(recoveryTakenBy);
  }

  private void acknowledge(AgentsDoors.Turn turn) {
    if (stopping) {
      return;
    }
    try {
      doors.delivered(turn.id());
      acknowledged.add(turn.id());
      taken.remove(turn.id());
      LOG.infof("AgentKeeper acknowledged %s turn %s", turn.kind(), turn.id());
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: turn %s not acknowledged yet: %s", turn.id(), e.getMessage());
    }
  }

  private void report(String state, String detail) {
    if (stopping) {
      return; // the next container reports; a late report here would overwrite it
    }
    String said = detail;
    if (said == null && owedDetail != null) {
      said = owedDetail;
      owedDetail = null;
    }
    if (said == null) {
      said = failureDetail;
    }
    if (said == null) {
      said = pendingDetail.get();
    }
    if (said != null && said.length() > DETAIL_LIMIT) {
      said = said.substring(0, DETAIL_LIMIT);
    }
    int generation = runningGeneration >= 0 ? runningGeneration : launch == null ? 0 : launch.generation();
    String session = sessionId;
    OptionalInt belongs = ledger.generationOf(session);
    if (belongs.isPresent() && belongs.getAsInt() != generation) {
      session = null; // never a session id under a generation it does not belong to
    }
    String key = generation + "|" + state + "|" + session + "|" + said;
    if (said == null && Objects.equals(key, lastReport)) {
      return;
    }
    lastReport = key;
    try {
      doors.report(new AgentsDoors.Report(generation, state, session, said));
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: %s not reported: %s", state, e.getMessage());
    }
  }

  private boolean transcriptPresent(String candidate) {
    try {
      return harness.transcriptExists(candidate);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private long nextBackoff() {
    long delay = backoffMs;
    backoffMs = Math.min(timing.maxBackoffMs(), Math.max(1, backoffMs) * 2);
    return delay;
  }

  // --- moves (qits-3212) -----------------------------------------------------------------------

  /**
   * Steps the open move {@code launch} names, if any. True when the move holds the session: {@link
   * #refresh} launches nothing then.
   */
  private boolean migrate() {
    AgentsDoors.MigrationOrder move = launch.migration();
    if (move == null) {
      return false;
    }
    return switch (move.state()) {
      case AgentsDoors.MigrationOrder.REQUESTED -> requested(move);
      case AgentsDoors.MigrationOrder.PACKED, AgentsDoors.MigrationOrder.MOVING -> {
        endForMove(move);
        yield true;
      }
      case AgentsDoors.MigrationOrder.RESTORING -> !restoring(move);
      default -> false;
    };
  }

  /** Whether the open move forbids a launch now. */
  private boolean heldByMove() {
    AgentsDoors.MigrationOrder move = launch == null ? null : launch.migration();
    if (move == null) {
      return false;
    }
    return switch (move.state()) {
      case AgentsDoors.MigrationOrder.REQUESTED -> !refusedMoves.containsKey(move.id());
      case AgentsDoors.MigrationOrder.PACKED, AgentsDoors.MigrationOrder.MOVING -> true;
      case AgentsDoors.MigrationOrder.RESTORING -> !restoredMoves.contains(move.id());
      default -> false;
    };
  }

  /** Ends the session the way a stop does, for {@code move}; nothing relaunches it. */
  private void endForMove(AgentsDoors.MigrationOrder move) {
    epoch++;
    relaunchPending = false;
    if (commandId == null) {
      return;
    }
    LOG.infof("AgentKeeper: ending session %s for move %s (%s)", commandId, move.id(), move.state());
    stopSession();
    report(AgentsDoors.Report.EXITED, "ended for a move to another execution target");
  }

  /**
   * A REQUESTED move: the session ended, the leftover check run, then REFUSED (and the session
   * launched again) or packed, uploaded and READY. True while the session stays held.
   */
  private boolean requested(AgentsDoors.MigrationOrder move) {
    UUID id = move.id();
    if (refusedMoves.containsKey(id)) {
      if (refusalsOwed.contains(id)) {
        reportRefusal(id);
      }
      return false; // refused: the session runs as before
    }
    endForMove(move);
    if (packedMoves.contains(id)) {
      return true;
    }
    List<String> findings;
    try {
      findings = migrator.leftovers();
    } catch (RuntimeException e) {
      findings = List.of("the work volume could not be checked: " + e.getMessage());
    }
    if (!findings.isEmpty() && !move.force()) {
      LOG.warnf(
          "AgentKeeper refused move %s: %d finding(s): %s", id, findings.size(), String.join("; ", findings));
      refusedMoves.put(id, List.copyOf(findings));
      refusalsOwed.add(id);
      reportRefusal(id);
      return false; // the session is launched again, resuming as a restart would
    }
    String carried = carriedSession();
    MigrationBundle.Packed packed;
    try {
      packed = migrator.pack(carried, launch.generation());
      if (packed.bytes() != null) {
        try {
          doors.putMigrationBundle(packed.bytes());
        } catch (AgentsDoors.BundleTooLarge tooLarge) {
          LOG.warnf(
              "AgentKeeper: the bundle of move %s (%d bytes) is over the service's cap; packing the memory alone",
              id, packed.bytes().length);
          packed = migrator.pack(null, launch.generation());
          if (packed.bytes() != null) {
            doors.putMigrationBundle(packed.bytes());
          }
        }
      }
      doors.reportMigration(
          new AgentsDoors.MigrationReport(
              id,
              AgentsDoors.MigrationReport.READY,
              findings,
              packed.bytes() == null ? null : packed.sessionId()));
    } catch (RuntimeException e) {
      LOG.warnf("AgentKeeper: move %s not packed yet (%s); tried again on the next launch read", id, e.getMessage());
      return true;
    }
    packedMoves.add(id);
    LOG.infof(
        "AgentKeeper packed move %s (%s)%s; the session stays ended",
        id,
        packed.bytes() == null ? "nothing to carry" : packed.bytes().length + " bytes",
        packed.sessionId() == null || packed.bytes() == null ? "" : ", carrying session " + packed.sessionId());
    return true;
  }

  private void reportRefusal(UUID id) {
    try {
      doors.reportMigration(
          new AgentsDoors.MigrationReport(id, AgentsDoors.MigrationReport.REFUSED, refusedMoves.get(id), null));
      refusalsOwed.remove(id);
    } catch (RuntimeException e) {
      LOG.debugf("AgentKeeper: the refusal of move %s not reported yet: %s", id, e.getMessage());
    }
  }

  /**
   * The session a bundle carries: the running (or last) one, else {@code launch.sessionId} — only
   * one the ledger places at the launch's generation and whose transcript is here.
   */
  private String carriedSession() {
    for (String candidate : new String[] {sessionId, launch.sessionId()}) {
      if (candidate == null) {
        continue;
      }
      OptionalInt belongs = ledger.generationOf(candidate);
      if (belongs.isPresent() && belongs.getAsInt() == launch.generation() && transcriptPresent(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  /**
   * A RESTORING move: the bundle fetched and restored once, then RESTORED reported (again on every
   * read until it lands). True when the launch may go on; false while the bundle could not be read.
   */
  private boolean restoring(AgentsDoors.MigrationOrder move) {
    UUID id = move.id();
    if (!restoredMoves.contains(id)) {
      Optional<byte[]> bundle;
      try {
        bundle = doors.migrationBundle();
      } catch (RuntimeException e) {
        LOG.warnf(
            "AgentKeeper: the bundle of move %s not read (%s); nothing is launched before it is",
            id, e.getMessage());
        return false;
      }
      if (bundle.isEmpty() || bundle.get().length == 0) {
        LOG.infof("AgentKeeper: move %s holds no bundle; nothing to restore", id);
      } else {
        if (commandId != null) {
          endForMove(move); // restored under no running session; launched again below
        }
        try {
          Optional<String> carried = migrator.restore(bundle.get());
          if (carried.isPresent()) {
            ledger.record(carried.get(), launch.generation());
            sessionId = carried.get(); // what the launch resumes, when launch.sessionId is not it
          }
          LOG.infof(
              "AgentKeeper restored move %s%s",
              id, carried.map(s -> ", carrying session " + s).orElse(", no session carried"));
        } catch (RuntimeException e) {
          LOG.warnf("AgentKeeper: the bundle of move %s could not be restored (%s); the agent starts without it", id, e.getMessage());
        }
      }
      restoredMoves.add(id);
    }
    if (!restoreReported.contains(id)) {
      try {
        doors.reportMigration(
            new AgentsDoors.MigrationReport(id, AgentsDoors.MigrationReport.RESTORED, List.of(), null));
        restoreReported.add(id);
      } catch (RuntimeException e) {
        LOG.warnf("AgentKeeper: RESTORED of move %s not reported yet (%s); tried again on the next launch read", id, e.getMessage());
      }
    }
    return true;
  }

  // --- what a launch is ------------------------------------------------------------------------

  /** An interactive, REPOSITORY-scoped {@code project.agent} session, resuming {@code resume}. */
  static AgentLaunchRequest request(String resume) {
    return new AgentLaunchRequest(
        AgentMcpScope.REPOSITORY,
        AgentSurface.PROJECT_AGENT,
        AgentLaunchMode.INTERACTIVE,
        null,
        resume,
        false,
        false,
        null,
        null,
        Map.of());
  }

  /**
   * The {@code project.agent} configuration: the shipped one, with this launch's steering and the
   * plugins it runs without.
   */
  AgentSurfaceConfiguration configuration(AgentsDoors.Launch from) {
    AgentSurfaceConfiguration shipped =
        AgentSurfaceConfigurations.shippedFor(AgentSurface.PROJECT_AGENT, AgentType.CLAUDE, true);
    String prompt = OverseerBrief.render(project, name, wrapper);
    if (!from.brief().isBlank()) {
      prompt = prompt + "\n\n" + from.brief();
    }
    return new AgentSurfaceConfiguration(
        shipped.surface(),
        shipped.harness(),
        from.model(),
        from.effort(),
        shipped.remoteControl(),
        shipped.permissionMode(),
        // The hooks are how the keeper knows the session is idle: never off here.
        true,
        prompt,
        "",
        null,
        List.of(),
        false,
        // The roster's word on which plugins this agent runs without (qits-2967), rendered false in
        // the session's one --settings.
        from.disabledPlugins());
  }
}
