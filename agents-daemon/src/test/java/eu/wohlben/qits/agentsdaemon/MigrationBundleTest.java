package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The migration bundle: packed on one credential volume, restored on another (qits-3212). */
class MigrationBundleTest {

  static final Path CHECKOUT = Path.of("/workspace/qits-qits");
  static final String SLUG = "-workspace-qits-qits";
  static final String SESSION = "0b6f6a52-1c43-4a39-9d7e-3f3a5b1c2d4e";

  @TempDir Path from;
  @TempDir Path to;

  Migration on(Path claudeHome, long cap) {
    return new Migration(null, claudeHome.resolve(".claude/projects"), CHECKOUT, cap);
  }

  Path project(Path claudeHome) {
    return claudeHome.resolve(".claude/projects").resolve(SLUG);
  }

  void write(Path file, String content) throws Exception {
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  /** Memory of two files (one nested), a transcript and a subagent transcript, on {@code from}. */
  void state() throws Exception {
    write(project(from).resolve("memory/MEMORY.md"), "- [a](a.md) a note\n");
    write(project(from).resolve("memory/topics/a.md"), "a note\n");
    write(project(from).resolve(SESSION + ".jsonl"), "{\"type\":\"user\"}\n");
    write(project(from).resolve(SESSION + "/subagents/agent-1.jsonl"), "{\"type\":\"assistant\"}\n");
  }

  @Test
  void theSlugIsTheCwdWithEveryNonAlphanumericADash() {
    assertEquals(SLUG, MigrationBundle.cwdSlug("/workspace/qits-qits"));
    assertEquals("-workspace-qits-my-repo", MigrationBundle.cwdSlug("/workspace/qits_my.repo"));
  }

  @Test
  void packThenRestoreCarriesTheMemoryAndTheSession() throws Exception {
    state();
    MigrationBundle.Packed packed = on(from, 1 << 20).pack(SESSION, 4);
    assertNotNull(packed.bytes());
    assertEquals(SESSION, packed.sessionId());
    JsonObject manifest = manifest(packed.bytes());
    assertEquals(SESSION, manifest.getString("sessionId"));
    assertEquals(4, manifest.getInteger("generation"));
    assertEquals(SLUG, manifest.getString("cwdSlug"));

    Optional<String> carried = on(to, 1 << 20).restore(packed.bytes());

    assertEquals(Optional.of(SESSION), carried);
    for (String file :
        List.of(
            "memory/MEMORY.md",
            "memory/topics/a.md",
            SESSION + ".jsonl",
            SESSION + "/subagents/agent-1.jsonl")) {
      assertArrayEquals(
          Files.readAllBytes(project(from).resolve(file)),
          Files.readAllBytes(project(to).resolve(file)),
          file + " arrives byte for byte");
    }
    // The ledger line the keeper writes for it lets resumable accept it there.
    SessionLedger ledger = SessionLedger.at(to.resolve("workspace/.qits-agents-daemon/sessions"));
    ledger.record(carried.get(), 4);
    assertEquals(4, SessionLedger.at(to.resolve("workspace/.qits-agents-daemon/sessions")).generationOf(SESSION).getAsInt());
  }

  @Test
  void theMemoryIsReplacedNotMerged() throws Exception {
    state();
    byte[] bundle = on(from, 1 << 20).pack(SESSION, 1).bytes();
    write(project(to).resolve("memory/stale.md"), "from an older life\n");
    write(project(to).resolve("memory/MEMORY.md"), "an older index\n");

    on(to, 1 << 20).restore(bundle);

    assertFalse(Files.exists(project(to).resolve("memory/stale.md")), "replaced, not merged");
    assertEquals("- [a](a.md) a note\n", Files.readString(project(to).resolve("memory/MEMORY.md")));
  }

  @Test
  void restoringTheSameBundleTwiceIsHarmless() throws Exception {
    state();
    byte[] bundle = on(from, 1 << 20).pack(SESSION, 1).bytes();

    on(to, 1 << 20).restore(bundle);
    Optional<String> again = on(to, 1 << 20).restore(bundle);

    assertEquals(Optional.of(SESSION), again);
    assertEquals(files(project(from)), files(project(to)));
  }

  @Test
  void overTheCapTheMemoryGoesAlone() throws Exception {
    state();
    byte[] noise = new byte[200_000];
    new java.util.Random(7).nextBytes(noise); // incompressible
    Files.write(project(from).resolve(SESSION + ".jsonl"), noise);

    MigrationBundle.Packed packed = on(from, 10_000).pack(SESSION, 1);

    assertNotNull(packed.bytes());
    assertTrue(packed.bytes().length <= 10_000);
    assertNull(packed.sessionId(), "no transcript in the bundle");
    assertNull(manifest(packed.bytes()).getString("sessionId"));
    assertTrue(names(packed.bytes()).stream().noneMatch(n -> n.startsWith("session/")));
    assertEquals(Optional.empty(), on(to, 10_000).restore(packed.bytes()));
    assertTrue(Files.exists(project(to).resolve("memory/topics/a.md")));
  }

  @Test
  void nothingAtAllPacksToNothing() {
    MigrationBundle.Packed packed = on(from, 1 << 20).pack(SESSION, 1);

    assertNull(packed.bytes());
    assertNull(packed.sessionId());
  }

  @Test
  void anUnknownSessionPacksTheMemoryAlone() throws Exception {
    write(project(from).resolve("memory/MEMORY.md"), "index\n");

    MigrationBundle.Packed packed = on(from, 1 << 20).pack("no-such-session", 1);

    assertNull(packed.sessionId());
    assertEquals(List.of("manifest.json", "memory/", "memory/MEMORY.md"), names(packed.bytes()));
  }

  @Test
  void aLinkIsNeverPacked() throws Exception {
    write(project(from).resolve("memory/MEMORY.md"), "index\n");
    write(from.resolve("secret"), "not memory\n");
    Files.createSymbolicLink(project(from).resolve("memory/leak.md"), from.resolve("secret"));

    List<String> names = names(on(from, 1 << 20).pack(null, 1).bytes());

    assertFalse(names.contains("memory/leak.md"), names.toString());
  }

  @Test
  void anEntryClimbingOutIsRefusedAndNothingIsWritten() throws Exception {
    write(project(to).resolve("memory/MEMORY.md"), "kept\n");
    byte[] bundle = zip("memory/MEMORY.md", "replaced\n", "memory/../../x", "escaped\n");

    UncheckedIOException refused = assertThrows(UncheckedIOException.class, () -> on(to, 1 << 20).restore(bundle));

    assertTrue(refused.getMessage().contains("refused"), refused.getMessage());
    assertEquals("kept\n", Files.readString(project(to).resolve("memory/MEMORY.md")), "nothing written");
    assertFalse(Files.exists(project(to).resolve("../x").normalize()));
  }

  @Test
  void anAbsoluteEntryOrASessionThatIsNoPlainNameIsRefused() throws Exception {
    assertThrows(
        UncheckedIOException.class, () -> on(to, 1 << 20).restore(zip("/etc/passwd", "x\n")));
    assertThrows(
        UncheckedIOException.class, () -> on(to, 1 << 20).restore(zip("session/../../x.jsonl", "x\n")));
    assertThrows(
        UncheckedIOException.class, () -> on(to, 1 << 20).restore(zip("session/..jsonl/x", "x\n")));
  }

  // --- helpers ---------------------------------------------------------------------------------

  static byte[] zip(String... nameThenContent) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (int i = 0; i < nameThenContent.length; i += 2) {
        zip.putNextEntry(new ZipEntry(nameThenContent[i]));
        zip.write(nameThenContent[i + 1].getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  static List<String> names(byte[] bundle) throws Exception {
    List<String> names = new ArrayList<>();
    try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bundle))) {
      for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
        names.add(e.getName());
      }
    }
    return names;
  }

  static JsonObject manifest(byte[] bundle) throws Exception {
    try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bundle))) {
      for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
        if (e.getName().equals("manifest.json")) {
          return new JsonObject(new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        }
      }
    }
    throw new AssertionError("no manifest");
  }

  static List<String> files(Path dir) throws Exception {
    try (Stream<Path> walk = Files.walk(dir)) {
      return walk.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString()).sorted().toList();
    }
  }
}
