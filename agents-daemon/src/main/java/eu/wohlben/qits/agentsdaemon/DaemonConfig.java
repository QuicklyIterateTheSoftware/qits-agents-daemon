package eu.wohlben.qits.agentsdaemon;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the container is told, read from its environment ({@code AgentSpecs} in qits-agents-service
 * composes it). The project id is not among it: it comes from {@code launch}.
 *
 * @param project {@code QITS_AGENTS_DAEMON_PROJECT}, the project slug
 * @param agentName {@code QITS_AGENTS_DAEMON_AGENT_NAME}
 * @param wrapper {@code QITS_AGENTS_DAEMON_WRAPPER}, the wrapper repository's name
 * @param gitBase {@code QITS_AGENTS_DAEMON_GIT_BASE}, {@code https://githost.qits.<domain>/git/<slug>}
 * @param serviceUrl {@code QITS_AGENTS_DAEMON_SERVICE_URL}, {@code https://agents.qits.<domain>/agents}
 * @param token {@code QITS_TOKEN}, the agent's own commissioned token
 * @param domain {@code QITS_DOMAIN}
 * @param eventsUrl qits-events' base: {@code QITS_AGENTS_DAEMON_EVENTS_URL}, else {@code
 *     https://events.qits.<domain>}
 * @param githostUrl the githost's base, for repository names by id: {@code
 *     QITS_AGENTS_DAEMON_GITHOST_URL}, else {@code https://githost.qits.<domain>}
 * @param platformMcpUrl the {@code qits} MCP server: {@code QITS_PLATFORM_MCP_URL}, else {@code
 *     https://mcp.qits.<domain>/mcp}, the address the desk's container is given
 * @param workspace where the work volume mounts: {@code /workspace}
 * @param claudeMount the shared credential volume: {@code /claude-home}
 * @param hooksPort the loopback hook webhook's port
 * @param migrationBundleMaxBytes the largest migration bundle the daemon uploads with the session's
 *     transcript in it (qits-3212): {@code QITS_AGENTS_MIGRATION_BUNDLE_MAX_BYTES}, else {@value
 *     #MIGRATION_BUNDLE_MAX_BYTES} (16 MiB, qits-agents-service's own cap); a larger one is packed
 *     again with the memory alone
 */
record DaemonConfig(
    String project,
    String agentName,
    String wrapper,
    String gitBase,
    String serviceUrl,
    String token,
    String domain,
    String eventsUrl,
    String githostUrl,
    Optional<String> platformMcpUrl,
    Path workspace,
    String claudeMount,
    int hooksPort,
    long migrationBundleMaxBytes) {

  static final int HOOKS_PORT = 13337;

  static final long MIGRATION_BUNDLE_MAX_BYTES = 67_108_864L;

  static DaemonConfig from(Map<String, String> env) {
    String domain = value(env, "QITS_DOMAIN");
    String events = value(env, "QITS_AGENTS_DAEMON_EVENTS_URL");
    String githost = value(env, "QITS_AGENTS_DAEMON_GITHOST_URL");
    String mcp = value(env, "QITS_PLATFORM_MCP_URL");
    return new DaemonConfig(
        value(env, "QITS_AGENTS_DAEMON_PROJECT"),
        value(env, "QITS_AGENTS_DAEMON_AGENT_NAME"),
        value(env, "QITS_AGENTS_DAEMON_WRAPPER"),
        value(env, "QITS_AGENTS_DAEMON_GIT_BASE"),
        value(env, "QITS_AGENTS_DAEMON_SERVICE_URL"),
        value(env, "QITS_TOKEN"),
        domain,
        events != null ? events : domain == null ? null : "https://events.qits." + domain,
        githost != null ? githost : domain == null ? null : "https://githost.qits." + domain,
        Optional.ofNullable(mcp != null ? mcp : domain == null ? null : "https://mcp.qits." + domain + "/mcp"),
        Path.of(env.getOrDefault("QITS_AGENTS_DAEMON_WORKSPACE", "/workspace")),
        env.getOrDefault("QITS_AGENTS_DAEMON_CLAUDE_MOUNT", "/claude-home"),
        HOOKS_PORT,
        positive(value(env, "QITS_AGENTS_MIGRATION_BUNDLE_MAX_BYTES"), MIGRATION_BUNDLE_MAX_BYTES));
  }

  /** {@code value} as a positive number, else {@code fallback}. */
  private static long positive(String value, long fallback) {
    if (value == null) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(value);
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException notANumber) {
      return fallback;
    }
  }

  /** The names that must be set for the daemon to do anything; empty when all are. */
  List<String> missing() {
    List<String> missing = new ArrayList<>();
    if (project == null) missing.add("QITS_AGENTS_DAEMON_PROJECT");
    if (agentName == null) missing.add("QITS_AGENTS_DAEMON_AGENT_NAME");
    if (wrapper == null) missing.add("QITS_AGENTS_DAEMON_WRAPPER");
    if (gitBase == null) missing.add("QITS_AGENTS_DAEMON_GIT_BASE");
    if (serviceUrl == null) missing.add("QITS_AGENTS_DAEMON_SERVICE_URL");
    if (token == null) missing.add("QITS_TOKEN");
    if (eventsUrl == null || githostUrl == null) missing.add("QITS_DOMAIN");
    return missing;
  }

  /** The wrapper checkout: {@code /workspace/<wrapper>}. */
  Path checkout() {
    return workspace.resolve(wrapper);
  }

  private static String value(Map<String, String> env, String name) {
    String value = env.get(name);
    return value == null || value.isBlank() ? null : value.strip();
  }
}
