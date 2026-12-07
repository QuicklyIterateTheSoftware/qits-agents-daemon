package eu.wohlben.qits.agentsdaemon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * {@link AgentKeeper.Migrator} over the container's volumes (qits-3212): the {@link Leftovers} check
 * of the work volume, and the {@link MigrationBundle} of the credential volume's project directory
 * for this checkout, {@code /claude-home/.claude/projects/<escaped /workspace/<wrapper>>/}. The
 * escaped cwd is computed here, as Claude Code computes it, never read from a bundle.
 */
final class Migration implements AgentKeeper.Migrator {

  private static final Logger LOG = Logger.getLogger(Migration.class);

  private final Leftovers leftovers;
  private final Path projectDir;
  private final String cwdSlug;
  private final long maxBytes;

  /**
   * @param claudeProjects {@code /claude-home/.claude/projects}
   * @param checkout the session's cwd, {@code /workspace/<wrapper>}
   * @param maxBytes the cap past which the transcript is left out
   */
  Migration(Leftovers leftovers, Path claudeProjects, Path checkout, long maxBytes) {
    this.leftovers = leftovers;
    this.cwdSlug = MigrationBundle.cwdSlug(checkout.toString());
    this.projectDir = claudeProjects.resolve(cwdSlug);
    this.maxBytes = maxBytes;
  }

  Path projectDir() {
    return projectDir;
  }

  @Override
  public List<String> leftovers() {
    return leftovers.findings();
  }

  @Override
  public MigrationBundle.Packed pack(String sessionId, int generation) {
    try {
      MigrationBundle.Packed packed = MigrationBundle.pack(projectDir, sessionId, generation, cwdSlug, maxBytes);
      if (sessionId != null && packed.bytes() != null && packed.sessionId() == null) {
        LOG.warnf(
            "Migration: session %s is not in the bundle (no transcript, or over %d bytes with it); the memory goes alone",
            sessionId, maxBytes);
      }
      return packed;
    } catch (IOException e) {
      throw new UncheckedIOException("packing " + projectDir + " failed: " + e.getMessage(), e);
    }
  }

  @Override
  public Optional<String> restore(byte[] bundle) {
    try {
      MigrationBundle.Restored restored = MigrationBundle.unpack(bundle, projectDir);
      LOG.infof(
          "Migration restored %d memory file(s) and %d session file(s) into %s%s",
          restored.memoryFiles(),
          restored.sessionFiles(),
          projectDir,
          restored.sessionId() == null ? "" : "; session " + restored.sessionId() + " is carried");
      return Optional.ofNullable(restored.sessionId());
    } catch (IOException e) {
      throw new UncheckedIOException("restoring into " + projectDir + " failed: " + e.getMessage(), e);
    }
  }
}
