package eu.wohlben.qits.agentsdaemon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The migration's leftover-work check (qits-3212): what a move would lose if the work volume were
 * purged now. Read-only git, over the wrapper checkout, every submodule at any depth and every
 * repository a worktree of theirs holds — {@link OriginPush#everyRepository}'s enumeration — and,
 * per repository, every one of its worktrees:
 *
 * <ul>
 *   <li>{@code git status --porcelain} (plus {@code --ignore-submodules=all} for the wrapper) of
 *       each worktree, non-empty: {@code <path>: <n> uncommitted paths};
 *   <li>each local branch, {@code main} included: {@code git rev-list --count <tip> --not
 *       --remotes=origin} above 0: {@code <path>: branch <name> holds <n> commits no remote ref
 *       has};
 *   <li>a detached HEAD, likewise: {@code <path>: detached HEAD holds <n> commits no remote ref
 *       has}.
 * </ul>
 *
 * <p>{@code <path>} is relative to the wrapper checkout (the wrapper by its directory name), and a
 * worktree outside it relative to the work volume ({@code worktrees/qits-1/alpha}). A git call that
 * fails is itself a finding, {@code <path>: could not be checked: <reason>}: an error never reads
 * as clean. Every status runs with {@code --no-optional-locks}, so not even the index's stat cache
 * is written.
 */
final class Leftovers {

  private final Git git;
  private final Checkout checkout;
  private final OriginPush repositories;

  Leftovers(Git git, Checkout checkout, OriginPush repositories) {
    this.git = git;
    this.checkout = checkout;
    this.repositories = repositories;
  }

  /** The findings, in walk order; empty when nothing would be lost. */
  List<String> findings() {
    List<String> out = new ArrayList<>();
    if (!checkout.cloned()) {
      return out; // nothing on the volume to lose
    }
    Git.Result wrapperCommon =
        git.in(checkout.root(), "rev-parse", "--path-format=absolute", "--git-common-dir");
    if (!wrapperCommon.ok() || wrapperCommon.line().isEmpty()) {
      out.add(name(checkout.root()) + ": could not be checked: " + Checkout.firstLine(wrapperCommon.message()));
      return out;
    }
    Path wrapper = Path.of(wrapperCommon.line()).normalize();
    List<OriginPush.Repository> all =
        repositories.everyRepository(
            (dir, why) -> out.add(name(dir) + ": could not be checked: submodules not listed: " + why));
    // A repository of the checkout the enumeration could not read (no git dir, no origin) is named,
    // never skipped: an error is not clean.
    Set<Path> walked = new HashSet<>();
    for (OriginPush.Repository repo : all) {
      walked.add(repo.workDir().toAbsolutePath().normalize());
    }
    for (Checkout.Repo repo : checkout.repos()) {
      if (!walked.contains(repo.dir().toAbsolutePath().normalize())) {
        out.add(name(repo.dir()) + ": could not be checked: not a git repository with an origin");
      }
    }
    for (OriginPush.Repository repo : all) {
      check(repo, repo.commonDir().equals(wrapper), out);
    }
    return out;
  }

  private void check(OriginPush.Repository repo, boolean wrapper, List<String> out) {
    String at = name(repo.workDir());
    Git.Result listed = git.in(repo.workDir(), "worktree", "list", "--porcelain");
    if (!listed.ok()) {
      out.add(at + ": could not be checked: " + Checkout.firstLine(listed.message()));
    } else {
      List<Worktree> worktrees = worktrees(listed.stdout());
      for (int i = 0; i < worktrees.size(); i++) {
        Worktree worktree = worktrees.get(i);
        if (worktree.bare()) {
          continue;
        }
        if (i == 0) {
          // The main worktree: a submodule's is listed by its git dir (.git/modules/<name>), so it
          // is checked where the enumeration found it.
          worktree = new Worktree(repo.workDir(), worktree.head(), worktree.detached(), false);
        } else if (!Files.isDirectory(worktree.path())) {
          continue; // prunable: its directory is gone
        }
        checkWorktree(worktree, wrapper, out);
      }
    }
    Git.Result refs =
        git.in(repo.workDir(), "for-each-ref", "--format=%(refname:short)%09%(objectname)", "refs/heads");
    if (!refs.ok()) {
      out.add(at + ": could not be checked: " + Checkout.firstLine(refs.message()));
      return;
    }
    for (String line : refs.stdout().split("\n")) {
      int tab = line.indexOf('\t');
      if (tab <= 0) {
        continue;
      }
      String branch = line.substring(0, tab);
      String tip = line.substring(tab + 1).strip();
      ahead(repo.workDir(), tip, at, "branch " + branch, out);
    }
  }

  private void checkWorktree(Worktree worktree, boolean wrapper, List<String> out) {
    String at = name(worktree.path());
    List<String> args = new ArrayList<>(List.of("--no-optional-locks", "status", "--porcelain"));
    if (wrapper) {
      args.add("--ignore-submodules=all");
    }
    Git.Result status = git.in(worktree.path(), args.toArray(String[]::new));
    if (!status.ok()) {
      out.add(at + ": could not be checked: " + Checkout.firstLine(status.message()));
    } else {
      long paths = status.stdout().lines().filter(l -> !l.isBlank()).count();
      if (paths > 0) {
        out.add(at + ": " + paths + " uncommitted paths");
      }
    }
    if (worktree.detached() && worktree.head() != null) {
      ahead(worktree.path(), worktree.head(), at, "detached HEAD", out);
    }
  }

  /** {@code what} (a branch, a detached HEAD) at {@code tip}: a finding when no remote ref has it. */
  private void ahead(Path dir, String tip, String at, String what, List<String> out) {
    Git.Result count = git.in(dir, "rev-list", "--count", tip, "--not", "--remotes=origin");
    if (!count.ok()) {
      out.add(at + ": could not be checked: " + what + ": " + Checkout.firstLine(count.message()));
      return;
    }
    long n;
    try {
      n = Long.parseLong(count.line());
    } catch (NumberFormatException e) {
      out.add(at + ": could not be checked: " + what + ": rev-list said " + count.line());
      return;
    }
    if (n > 0) {
      out.add(at + ": " + what + " holds " + n + " commits no remote ref has");
    }
  }

  /** One worktree of {@code git worktree list --porcelain}: its directory, HEAD, whether detached or bare. */
  record Worktree(Path path, String head, boolean detached, boolean bare) {}

  /** Every worktree listed, the main one first. */
  static List<Worktree> worktrees(String porcelain) {
    List<Worktree> out = new ArrayList<>();
    Path path = null;
    String head = null;
    boolean detached = false;
    boolean bare = false;
    for (String line : (porcelain + "\n\n").split("\n", -1)) {
      if (line.isEmpty()) {
        if (path != null) {
          out.add(new Worktree(path, isZero(head) ? null : head, detached, bare));
        }
        path = null;
        head = null;
        detached = false;
        bare = false;
      } else if (line.startsWith("worktree ")) {
        path = Path.of(line.substring("worktree ".length()));
      } else if (line.startsWith("HEAD ")) {
        head = line.substring("HEAD ".length()).strip();
      } else if (line.equals("detached")) {
        detached = true;
      } else if (line.equals("bare")) {
        bare = true;
      }
    }
    return out;
  }

  private static boolean isZero(String sha) {
    return sha == null || sha.isEmpty() || sha.chars().allMatch(c -> c == '0');
  }

  /**
   * {@code dir} as a finding names it: relative to the wrapper checkout, the wrapper itself by its
   * directory name; outside it, relative to the work volume; else absolute.
   */
  String name(Path dir) {
    Path root = real(checkout.root());
    Path d = real(dir);
    if (d.equals(root)) {
      return String.valueOf(root.getFileName());
    }
    if (d.startsWith(root)) {
      return root.relativize(d).toString();
    }
    Path volume = root.getParent();
    if (volume != null && d.startsWith(volume)) {
      return volume.relativize(d).toString();
    }
    return d.toString();
  }

  private static Path real(Path path) {
    try {
      return path.toRealPath();
    } catch (IOException | RuntimeException e) {
      return path.toAbsolutePath().normalize();
    }
  }
}
