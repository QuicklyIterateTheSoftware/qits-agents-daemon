package eu.wohlben.qits.agentsdaemon;

import io.vertx.core.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The state a migration carries (qits-3212): the agent's Claude memory and its current session's
 * transcript, packed on the old target and restored on the new one. The bundle is opaque to
 * qits-agents-service, so its container is this daemon's choice: a <b>ZIP</b> (deflated, from the
 * JDK's {@code java.util.zip}, so nothing reflective reaches the native image) holding
 *
 * <ul>
 *   <li>{@code manifest.json}: {@code {"sessionId", "generation", "cwdSlug"}}, {@code sessionId}
 *       null when no transcript is in the bundle;
 *   <li>{@code memory/**}: the project's memory directory, {@code
 *       /claude-home/.claude/projects/<cwdSlug>/memory/}, when it exists;
 *   <li>{@code session/<sessionId>.jsonl} and {@code session/<sessionId>/**}: the transcript and its
 *       subagent directory, when a session id is known and its transcript exists.
 * </ul>
 *
 * <p>Regular files and directories only: a symbolic link is never packed and never written. A
 * bundle over the cap is packed again with the memory and the manifest alone.
 *
 * <p>Unpacking is checked whole before anything is written: an absolute name, a {@code ..} or an
 * empty segment, a backslash, a session id that is not one plain name, or more than {@value
 * #MAX_UNPACKED_BYTES} bytes unpacked refuses the whole bundle ({@link Unsafe}). The memory
 * directory is <em>replaced</em> by the bundle's {@code memory/} (when it holds one), never merged;
 * the transcript files are written under the local project directory — the local cwd slug, never
 * the manifest's. Unpacking the same bundle twice is harmless.
 */
final class MigrationBundle {

  static final String MANIFEST = "manifest.json";
  static final String MEMORY = "memory/";
  static final String SESSION = "session/";

  /** The most a bundle may unpack to: a bomb is refused, not written. */
  static final long MAX_UNPACKED_BYTES = 1L << 30;

  /** A session id: one plain file name. */
  private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

  /** What was packed: {@code bytes} null when there was nothing at all; {@code sessionId} null when no transcript is in it. */
  record Packed(byte[] bytes, String sessionId) {}

  /** What was restored: the carried session (its transcript written), else null; files written. */
  record Restored(String sessionId, int memoryFiles, int sessionFiles) {}

  /** A bundle that would write outside its place, or is not one. Nothing was written. */
  static final class Unsafe extends IOException {
    Unsafe(String message) {
      super(message);
    }
  }

  private MigrationBundle() {}

  /** {@code cwd} as Claude Code names its project directory: every non-alphanumeric char a {@code -}. */
  static String cwdSlug(String cwd) {
    return cwd.replaceAll("[^A-Za-z0-9]", "-");
  }

  /**
   * Packs {@code projectDir}'s memory and, when {@code sessionId} names a transcript there, the
   * session; over {@code maxBytes}, the memory alone.
   */
  static Packed pack(Path projectDir, String sessionId, int generation, String cwdSlug, long maxBytes)
      throws IOException {
    Path memory = projectDir.resolve("memory");
    boolean hasMemory = Files.isDirectory(memory, LinkOption.NOFOLLOW_LINKS);
    boolean hasSession =
        sessionId != null
            && SESSION_ID.matcher(sessionId).matches()
            && Files.isRegularFile(projectDir.resolve(sessionId + ".jsonl"), LinkOption.NOFOLLOW_LINKS);
    if (!hasMemory && !hasSession) {
      return new Packed(null, null);
    }
    if (hasSession) {
      byte[] whole = zip(projectDir, hasMemory, sessionId, generation, cwdSlug);
      if (whole.length <= maxBytes) {
        return new Packed(whole, sessionId);
      }
    }
    return new Packed(zip(projectDir, hasMemory, null, generation, cwdSlug), null);
  }

  private static byte[] zip(Path projectDir, boolean memory, String sessionId, int generation, String cwdSlug)
      throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      JsonObject manifest =
          new JsonObject().put("sessionId", sessionId).put("generation", generation).put("cwdSlug", cwdSlug);
      put(zip, MANIFEST, manifest.encode().getBytes(StandardCharsets.UTF_8));
      if (memory) {
        tree(zip, projectDir.resolve("memory"), MEMORY);
      }
      if (sessionId != null) {
        put(zip, SESSION + sessionId + ".jsonl", Files.readAllBytes(projectDir.resolve(sessionId + ".jsonl")));
        Path subagents = projectDir.resolve(sessionId);
        if (Files.isDirectory(subagents, LinkOption.NOFOLLOW_LINKS)) {
          tree(zip, subagents, SESSION + sessionId + "/");
        }
      }
    }
    return bytes.toByteArray();
  }

  /** {@code dir}'s directories and regular files under {@code prefix}, in name order; links skipped. */
  private static void tree(ZipOutputStream zip, Path dir, String prefix) throws IOException {
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(dir)) {
      paths = walk.sorted().toList();
    }
    for (Path path : paths) {
      String relative = dir.relativize(path).toString().replace('\\', '/');
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        ZipEntry entry = new ZipEntry(prefix + (relative.isEmpty() ? "" : relative + "/"));
        zip.putNextEntry(entry);
        zip.closeEntry();
      } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        put(zip, prefix + relative, Files.readAllBytes(path));
      }
    }
  }

  private static void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    zip.write(content);
    zip.closeEntry();
  }

  /**
   * Restores {@code bundle} under {@code projectDir}: the memory replaced by the bundle's (when it
   * holds one), the session's files written beside it.
   *
   * @throws Unsafe when an entry would land outside its place; nothing is written then
   */
  static Restored unpack(byte[] bundle, Path projectDir) throws IOException {
    Map<String, byte[]> files = new LinkedHashMap<>();
    List<String> dirs = new ArrayList<>();
    byte[] manifest = null;
    long total = 0;
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bundle))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        String name = entry.getName();
        checkName(name);
        byte[] content = entry.isDirectory() ? null : readCapped(zip, MAX_UNPACKED_BYTES - total);
        if (content != null) {
          total += content.length;
        }
        if (name.equals(MANIFEST)) {
          manifest = content;
        } else if (name.startsWith(MEMORY) || name.startsWith(SESSION)) {
          if (name.startsWith(SESSION)) {
            checkSession(name);
          }
          if (entry.isDirectory()) {
            dirs.add(name);
          } else {
            files.put(name, content);
          }
        }
        // anything else: a later daemon's, not this one's to write
      }
    }
    String carried = null;
    if (manifest != null) {
      try {
        carried = new JsonObject(new String(manifest, StandardCharsets.UTF_8)).getString("sessionId");
      } catch (RuntimeException notJson) {
        throw new Unsafe("the manifest is no JSON object");
      }
    }
    boolean memory = files.keySet().stream().anyMatch(n -> n.startsWith(MEMORY)) || dirs.contains(MEMORY);
    // Every place is settled before anything is touched: one bad entry refuses the whole bundle.
    List<Path> dirTargets = new ArrayList<>();
    for (String dir : dirs) {
      if (!dir.equals(SESSION)) { // the session files land in the project directory itself
        dirTargets.add(target(projectDir, dir));
      }
    }
    Map<Path, byte[]> fileTargets = new LinkedHashMap<>();
    for (Map.Entry<String, byte[]> file : files.entrySet()) {
      fileTargets.put(target(projectDir, file.getKey()), file.getValue());
    }
    Files.createDirectories(projectDir);
    Path memoryDir = projectDir.toAbsolutePath().normalize().resolve("memory");
    if (memory) {
      deleteTree(memoryDir);
      Files.createDirectories(memoryDir);
    }
    for (Path dir : dirTargets) {
      Files.createDirectories(dir);
    }
    int memoryFiles = 0;
    int sessionFiles = 0;
    for (Map.Entry<Path, byte[]> file : fileTargets.entrySet()) {
      Path to = file.getKey();
      Files.createDirectories(to.getParent());
      if (Files.isSymbolicLink(to)) {
        Files.delete(to);
      }
      Files.write(to, file.getValue());
      if (to.startsWith(memoryDir)) {
        memoryFiles++;
      } else {
        sessionFiles++;
      }
    }
    boolean transcript =
        carried != null
            && SESSION_ID.matcher(carried).matches()
            && files.containsKey(SESSION + carried + ".jsonl");
    return new Restored(transcript ? carried : null, memoryFiles, sessionFiles);
  }

  /** Where entry {@code name} lands: {@code memory/x} → {@code memory/x}, {@code session/x} → {@code x}. */
  private static Path target(Path projectDir, String name) throws Unsafe {
    String relative = name.startsWith(SESSION) ? name.substring(SESSION.length()) : name;
    Path base = projectDir.toAbsolutePath().normalize();
    Path to = base.resolve(relative).normalize();
    if (!to.startsWith(base) || to.equals(base)) {
      throw new Unsafe("entry " + name + " lands outside " + base);
    }
    // No directory on the way may be a link: it would carry the write elsewhere.
    // The memory directory itself is replaced (a link there is deleted, not followed).
    Path memoryDir = base.resolve("memory");
    for (Path step = to.getParent(); step != null && !step.equals(base); step = step.getParent()) {
      if (!step.equals(memoryDir) && Files.isSymbolicLink(step)) {
        throw new Unsafe("entry " + name + " passes the link " + step);
      }
    }
    return to;
  }

  private static void checkName(String name) throws Unsafe {
    if (name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains("\u0000")) {
      throw new Unsafe("entry name refused: " + name);
    }
    String trimmed = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
    for (String segment : trimmed.split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new Unsafe("entry name refused: " + name);
      }
    }
  }

  /** {@code session/<id>.jsonl} or {@code session/<id>/…}, {@code <id>} one plain name. */
  private static void checkSession(String name) throws Unsafe {
    String rest = name.substring(SESSION.length());
    if (rest.isEmpty()) {
      return; // the session/ directory itself
    }
    int slash = rest.indexOf('/');
    String id = slash < 0 ? rest : rest.substring(0, slash);
    if (slash < 0 && id.endsWith(".jsonl")) {
      id = id.substring(0, id.length() - ".jsonl".length());
    }
    if (!SESSION_ID.matcher(id).matches()) {
      throw new Unsafe("entry name refused: " + name);
    }
  }

  private static byte[] readCapped(ZipInputStream zip, long left) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[64 * 1024];
    long read = 0;
    int n;
    while ((n = zip.read(buffer)) > 0) {
      read += n;
      if (read > left) {
        throw new Unsafe("the bundle unpacks to more than " + MAX_UNPACKED_BYTES + " bytes");
      }
      out.write(buffer, 0, n);
    }
    return out.toByteArray();
  }

  /** Deletes {@code dir} and what it holds, never following a link (a link itself is deleted). */
  static void deleteTree(Path dir) throws IOException {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      Files.delete(dir);
      return;
    }
    Files.walkFileTree(
        dir,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
            if (e != null) {
              throw e;
            }
            Files.delete(d);
            return FileVisitResult.CONTINUE;
          }
        });
  }
}
