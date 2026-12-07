package eu.wohlben.qits.agentsdaemon;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * qits-agents-service's four runner doors, its usage door, and the agent's own row, as this
 * daemon calls them: always for its own agent and always with its own bearer. The seam {@code
 * AgentKeeper} and {@code UsageScanner} are tested through.
 */
interface AgentsDoors {

  /**
   * What {@code launch} answers: what to run the agent as, at which generation. {@code
   * disabledPlugins} are the Claude Code plugins its declaration runs without (qits-2967); empty
   * when the declaration names none, or the service is older than the field. {@code migration} is
   * the agent's open move to another execution target (qits-3212); null when there is none, or the
   * service is older than the field.
   */
  record Launch(
      String project,
      UUID projectId,
      String name,
      int generation,
      String brief,
      String model,
      String effort,
      String sessionId,
      List<String> disabledPlugins,
      MigrationOrder migration) {

    public Launch {
      brief = brief == null ? "" : brief;
      model = model == null ? "" : model;
      effort = effort == null ? "" : effort;
      sessionId = sessionId == null || sessionId.isBlank() ? null : sessionId;
      disabledPlugins = disabledPlugins == null ? List.of() : List.copyOf(disabledPlugins);
    }

    /** A launch with no open move. */
    public Launch(
        String project,
        UUID projectId,
        String name,
        int generation,
        String brief,
        String model,
        String effort,
        String sessionId,
        List<String> disabledPlugins) {
      this(project, projectId, name, generation, brief, model, effort, sessionId, disabledPlugins, null);
    }

    /** A launch that disables no plugin. */
    public Launch(
        String project,
        UUID projectId,
        String name,
        int generation,
        String brief,
        String model,
        String effort,
        String sessionId) {
      this(project, projectId, name, generation, brief, model, effort, sessionId, List.of(), null);
    }

    /** The same launch, carrying {@code order} as its open move. */
    Launch withMigration(MigrationOrder order) {
      return new Launch(
          project, projectId, name, generation, brief, model, effort, sessionId, disabledPlugins, order);
    }
  }

  /**
   * {@code launch.migration}: the agent's open move (qits-3212), {@code state} one of {@value
   * #REQUESTED}, {@value #PACKED}, {@value #MOVING}, {@value #RESTORING}.
   */
  record MigrationOrder(UUID id, String state, boolean force) {

    static final String REQUESTED = "REQUESTED";
    static final String PACKED = "PACKED";
    static final String MOVING = "MOVING";
    static final String RESTORING = "RESTORING";
  }

  /**
   * {@code PUT .../migration/report}: {@value #READY} or {@value #REFUSED} on a REQUESTED move,
   * {@value #RESTORED} on a RESTORING one. {@code findings} are sent with READY and REFUSED only;
   * {@code sessionId} only when it is not null (the session whose transcript the bundle holds).
   */
  record MigrationReport(UUID migrationId, String state, List<String> findings, String sessionId) {

    static final String READY = "READY";
    static final String REFUSED = "REFUSED";
    static final String RESTORED = "RESTORED";

    public MigrationReport {
      findings = findings == null ? List.of() : List.copyOf(findings);
    }
  }

  /** One turn of the agent's inbox. */
  record Turn(UUID id, int generation, String kind, String text, String createdAt) {

    static final String RECOVERY = "RECOVERY";

    public boolean recovery() {
      return RECOVERY.equals(kind);
    }
  }

  /** What the runtime says the agent is doing. {@code sessionId} and {@code detail} may be null. */
  record Report(int generation, String state, String sessionId, String detail) {

    static final String STARTING = "STARTING";
    static final String IDLE = "IDLE";
    static final String BUSY = "BUSY";
    static final String EXITED = "EXITED";
    static final String FAILED = "FAILED";
  }

  /** What the agent's row says of its current generation: the recovery prompt a fresh session begins with. */
  record Agent(int generation, String recoveryPrompt) {

    public Agent {
      recoveryPrompt = recoveryPrompt == null ? "" : recoveryPrompt;
    }
  }

  /**
   * One assistant message of the agent's transcripts, counted once per session: its token usage,
   * the work item its working directory names ({@code workQualifiedId}, null for the agent's own
   * overhead) and its time.
   */
  record UsageMessage(
      String messageId,
      String workQualifiedId,
      String model,
      long inputTokens,
      long outputTokens,
      long cacheCreationTokens,
      long cacheReadTokens,
      Instant at) {}

  /** One call of the usage door: at most {@value #MAX} messages of one session. */
  record UsageReport(String sessionId, List<UsageMessage> messages) {

    static final int MAX = 500;
  }

  /** {@code launch} answered 409: the agent is RETIRED (or holds no credential yet). */
  final class Retired extends RuntimeException {
    public Retired(String message) {
      super(message);
    }
  }

  /** A door answered something this daemon cannot use; the caller tries again later. */
  final class Unavailable extends RuntimeException {
    public Unavailable(String message) {
      super(message);
    }

    public Unavailable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** {@code PUT .../migration/bundle} answered 413: the bundle is over the service's cap. */
  final class BundleTooLarge extends RuntimeException {
    public BundleTooLarge(String message) {
      super(message);
    }
  }

  /** {@code GET /projects/{p}/agents/{name}/launch}. */
  Launch launch();

  /** {@code GET /projects/{p}/agents/{name}/turns} — the undelivered turns, oldest first. */
  List<Turn> pendingTurns();

  /** {@code POST /projects/{p}/agents/{name}/turns/{turnId}/delivered}. */
  void delivered(UUID turnId);

  /** {@code PUT /projects/{p}/agents/{name}/report}. */
  void report(Report report);

  /**
   * {@code POST /projects/{p}/agents/{name}/usage}: idempotent on {@code (sessionId, messageId)},
   * so a batch may be sent again.
   */
  void usage(UsageReport report);

  /** {@code GET /projects/{p}/agents/{name}}: the row, for its generation's recovery prompt. */
  Agent agent();

  /**
   * {@code PUT /projects/{p}/agents/{name}/migration/bundle}: the packed state of the REQUESTED
   * move, as {@code application/octet-stream}.
   *
   * @throws BundleTooLarge when the service answers 413
   */
  void putMigrationBundle(byte[] bundle);

  /** {@code PUT /projects/{p}/agents/{name}/migration/report}. */
  void reportMigration(MigrationReport report);

  /**
   * {@code GET /projects/{p}/agents/{name}/migration/bundle}: the open move's bundle; empty when the
   * service answers 404 (no move, or a move holding none).
   */
  Optional<byte[]> migrationBundle();
}
