package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.agents.AgentAuthStatus;
import eu.wohlben.qits.agents.AgentCommands;
import eu.wohlben.qits.agents.AgentLaunchService;
import eu.wohlben.qits.agents.AgentSessionStore;
import eu.wohlben.qits.agents.AgentSurface;
import eu.wohlben.qits.agents.AgentSurfaceConfigurations;
import eu.wohlben.qits.agents.AgentTranscriptService;
import eu.wohlben.qits.agents.AgentTranscriptTailService;
import eu.wohlben.qits.agents.AgentType;
import eu.wohlben.qits.agents.ProcessRunner;
import eu.wohlben.qits.commands.AgentLaunchMetadata;
import eu.wohlben.qits.commands.AgentSessionRef;
import eu.wohlben.qits.commands.ChatProtocolFactory;
import eu.wohlben.qits.commands.CheckoutContext;
import eu.wohlben.qits.commands.Command;
import eu.wohlben.qits.commands.CommandExitListener;
import eu.wohlben.qits.commands.CommandKind;
import eu.wohlben.qits.commands.CommandLogService;
import eu.wohlben.qits.commands.CommandStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3028: the project agent's {@code claude} is launched with the qits MCP server's bearer in its
 * environment, never on its command line — {@code /proc/<pid>/cmdline} is readable by every process
 * in the container, and {@code ps} or {@code pgrep -a} print it into transcripts. Wired the way
 * {@link AgentDaemon} wires it: {@link AgentMcp} with the agent's own token, the library's launch
 * service, the keeper's request.
 */
class ProjectAgentLaunchCredentialTest {

  private static final String TOKEN = "qits_tok_qits3028_not_a_real_one";
  private static final String MCP_URL = "http://qits-platform-access-mcp-service:8080/mcp";

  @TempDir Path workspace;

  /** The script and environment the keeper's launch would spawn. */
  private String script;

  private Map<String, String> environment;

  @Test
  void theBearerReachesClaudeThroughItsEnvironmentAndNotItsCommandLine() {
    ProjectAgentDefaults defaults = new ProjectAgentDefaults("example.test");
    defaults.use(
        AgentSurfaceConfigurations.shippedFor(AgentSurface.PROJECT_AGENT, AgentType.CLAUDE, true));

    service(defaults).launch(AgentKeeper.request(null));

    assertTrue(script.contains("--mcp-config "), script);
    assertFalse(script.contains(TOKEN), "the bearer is not on the command line");
    assertTrue(
        script.contains("\"Authorization\":\"${QITS_MCP_HEADER_0}\""),
        "the MCP config names it by reference");
    assertEquals("Bearer " + TOKEN, environment.get("QITS_MCP_HEADER_0"));
  }

  private AgentLaunchService service(ProjectAgentDefaults defaults) {
    ProcessRunner signedIn =
        (command, cwd, env, timeout) -> new ProcessRunner.Result(0, "", "", false);
    CommandStore store = new CommandStore();
    AgentTranscriptService transcripts =
        new AgentTranscriptService(
            store,
            new CommandLogService(store, null),
            new AgentSessionStore(),
            workspace.toString(),
            null);
    return new AgentLaunchService(
        new Recording(),
        new AgentAuthStatus(signedIn, workspace.toString(), workspace),
        transcripts,
        new AgentTranscriptTailService(transcripts, new CommandLogService(store, null)),
        defaults,
        new AgentMcp(Optional.of(MCP_URL), TOKEN),
        new CheckoutContext() {
          @Override
          public String branch() {
            return "main";
          }

          @Override
          public String commitHash() {
            return "abc1234";
          }
        },
        workspace.toString(),
        13337);
  }

  /** Records the launch instead of spawning it. */
  private final class Recording implements AgentCommands {

    @Override
    public Command launchAgent(
        String name,
        String script,
        boolean interactive,
        Map<String, String> environment,
        String commandId,
        AgentSessionRef agentSession,
        CommandExitListener onExit,
        AgentLaunchMetadata agent) {
      ProjectAgentLaunchCredentialTest.this.script = script;
      ProjectAgentLaunchCredentialTest.this.environment = environment;
      return Command.running(
          commandId == null ? "generated" : commandId,
          CommandKind.TERMINAL,
          "main",
          "abc1234",
          null,
          name,
          script,
          interactive,
          "CLAUDE",
          Instant.now());
    }

    @Override
    public Command launchChat(
        String name,
        String script,
        Map<String, String> environment,
        String commandId,
        AgentSessionRef agentSession,
        CommandExitListener onExit,
        ChatProtocolFactory protocolFactory,
        AgentLaunchMetadata agent) {
      throw new UnsupportedOperationException("the project agent is interactive");
    }

    @Override
    public boolean chatSend(String commandId, String text) {
      return false;
    }

    @Override
    public boolean sendKeystrokes(String commandId, String text) {
      return false;
    }

    @Override
    public void reportAgentSession(String commandId, String sessionId, String transcriptPath) {}

    @Override
    public boolean ownsSession(String sessionId) {
      return false;
    }

    @Override
    public Optional<String> agentTypeForSession(String sessionId) {
      return Optional.empty();
    }
  }
}
