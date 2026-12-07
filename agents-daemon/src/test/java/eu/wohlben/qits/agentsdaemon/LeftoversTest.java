package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The migration's leftover-work check against real repositories (qits-3212). */
class LeftoversTest {

  @TempDir Path tmp;

  GitFixture fx;
  Leftovers leftovers;

  @BeforeEach
  void provisioned() {
    fx = new GitFixture(tmp).seed();
    fx.provision();
    leftovers = new Leftovers(fx.git, fx.checkout, new OriginPush(fx.git, fx.checkout));
  }

  private String commit(Path repo, String file) {
    GitFixture.write(repo.resolve(file), file + "\n");
    fx.ok(fx.git.in(repo, "add", file));
    fx.ok(fx.git.in(repo, "commit", "-q", "-m", "add " + file));
    return fx.head(repo);
  }

  @Test
  void aCleanCheckoutHasNoFindings() {
    assertEquals(List.of(), leftovers.findings());
  }

  @Test
  void aModifiedTrackedFileOfTheWrapperIsNamedByTheWrappersDirectory() {
    GitFixture.write(fx.root().resolve("README.md"), "changed\n");

    assertEquals(List.of("qits-qits: 1 uncommitted paths"), leftovers.findings());
  }

  @Test
  void anUntrackedFileInASubmoduleIsNamedByItsRelativePath() {
    GitFixture.write(fx.sub("alpha").resolve("notes.txt"), "mine\n");
    GitFixture.write(fx.sub("alpha").resolve("README.md"), "changed\n");

    assertEquals(List.of("components/c/alpha: 2 uncommitted paths"), leftovers.findings());
  }

  @Test
  void anUnpushedCommitOnABranchIsNamed() {
    fx.ok(fx.git.in(fx.sub("beta"), "switch", "-q", "-c", "ticket/qits-1"));
    commit(fx.sub("beta"), "a.txt");
    commit(fx.sub("beta"), "b.txt");

    assertEquals(
        List.of("components/c/beta: branch ticket/qits-1 holds 2 commits no remote ref has"),
        leftovers.findings());
  }

  @Test
  void aPushedBranchIsClean() {
    fx.ok(fx.git.in(fx.sub("beta"), "switch", "-q", "-c", "ticket/qits-1"));
    commit(fx.sub("beta"), "a.txt");
    fx.ok(fx.git.in(fx.sub("beta"), "push", "-q", "origin", "ticket/qits-1"));

    assertEquals(List.of(), leftovers.findings());
  }

  @Test
  void anUnpushedCommitOnLocalMainIsNamed() {
    commit(fx.root(), "local.txt");

    assertEquals(
        List.of("qits-qits: branch main holds 1 commits no remote ref has"), leftovers.findings());
  }

  @Test
  void aCommitOnADetachedHeadIsNamed() {
    fx.ok(fx.git.in(fx.sub("alpha"), "switch", "-q", "--detach"));
    commit(fx.sub("alpha"), "d.txt");

    assertEquals(
        List.of("components/c/alpha: detached HEAD holds 1 commits no remote ref has"),
        leftovers.findings());
  }

  @Test
  void aDirtyWorktreeOutsideTheCheckoutIsNamedFromTheWorkVolume() {
    Path worktree = fx.root().getParent().resolve("worktrees/qits-3/alpha");
    fx.ok(fx.git.in(fx.sub("alpha"), "worktree", "add", "-q", worktree.toString(), "-b", "ticket/qits-3", "origin/main"));
    GitFixture.write(worktree.resolve("wip.txt"), "wip\n");

    assertEquals(List.of("worktrees/qits-3/alpha: 1 uncommitted paths"), leftovers.findings());
  }

  @Test
  void aNestedSubmoduleIsCheckedToo() {
    fx.repository("gamma");
    Path alphaSeed = fx.seed("alpha");
    fx.ok(fx.git.in(alphaSeed, "submodule", "add", "-q", "--name", "gamma", fx.origins.resolve("gamma").toString(), "webui"));
    fx.ok(fx.git.in(alphaSeed, "commit", "-q", "-m", "nest gamma"));
    fx.ok(fx.git.in(alphaSeed, "push", "-q", "origin", "main"));
    fx.ok(fx.git.in(fx.sub("alpha"), "pull", "-q", "--ff-only"));
    fx.ok(fx.git.in(fx.sub("alpha"), "submodule", "update", "-q", "--init", "webui"));
    Path nested = fx.sub("alpha").resolve("webui");
    fx.ok(fx.git.in(nested, "switch", "-q", "-c", "ticket/qits-2"));
    commit(nested, "n.txt");

    List<String> findings = leftovers.findings();

    assertTrue(
        findings.contains("components/c/alpha/webui: branch ticket/qits-2 holds 1 commits no remote ref has"),
        "the nested submodule's own branch: " + findings);
  }

  @Test
  void aRepositoryThatCannotBeReadIsAFindingNeverClean() throws Exception {
    Files.writeString(fx.sub("beta").resolve(".git"), "gitdir: /nowhere/at/all\n");

    List<String> findings = leftovers.findings();

    assertTrue(
        findings.stream().anyMatch(f -> f.startsWith("components/c/beta: could not be checked:")),
        "an unreadable repository is named: " + findings);
  }
}
