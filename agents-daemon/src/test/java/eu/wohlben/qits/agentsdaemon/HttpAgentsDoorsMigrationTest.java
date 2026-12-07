package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The move's side of the doors over HTTP (qits-3212): {@code launch.migration} read whether present,
 * null or absent, a 413 as {@link AgentsDoors.BundleTooLarge}, a 404 bundle as none. The provider's
 * own recordings are the migration rows of {@link AgentsServicePactTest}.
 */
class HttpAgentsDoorsMigrationTest {

  static final UUID MOVE = UUID.fromString("00000000-0000-4000-8000-000000000001");

  HttpServer server;
  final AtomicReference<String> request = new AtomicReference<>();
  final AtomicReference<byte[]> received = new AtomicReference<>();
  final AtomicReference<String> contentType = new AtomicReference<>();
  final AtomicInteger status = new AtomicInteger(200);
  final AtomicReference<byte[]> answer = new AtomicReference<>(new byte[0]);

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
          contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
          received.set(exchange.getRequestBody().readAllBytes());
          byte[] body = answer.get();
          exchange.sendResponseHeaders(status.get(), body.length == 0 ? -1 : body.length);
          if (body.length > 0) {
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  HttpAgentsDoors doors() {
    return new HttpAgentsDoors(
        HttpAgentsDoors.client(),
        "http://127.0.0.1:" + server.getAddress().getPort() + "/agents",
        "qits",
        "developer",
        "qits_tok_x");
  }

  void answerJson(JsonObject body) {
    answer.set(body.encode().getBytes(StandardCharsets.UTF_8));
  }

  JsonObject launchBody() {
    return new JsonObject()
        .put("project", "qits")
        .put("projectId", "00000000-0000-4000-8000-000000000002")
        .put("name", "developer")
        .put("generation", 2);
  }

  @Test
  void aLaunchCarriesItsOpenMove() {
    answerJson(launchBody().put("migration", new JsonObject().put("id", MOVE.toString()).put("state", "REQUESTED").put("force", true)));

    assertEquals(
        new AgentsDoors.MigrationOrder(MOVE, "REQUESTED", true), doors().launch().migration());
  }

  @Test
  void aNullOrAbsentMoveIsNone() {
    answerJson(launchBody().putNull("migration"));
    assertNull(doors().launch().migration());

    answerJson(launchBody());
    assertNull(doors().launch().migration(), "an older service never sends the field");
  }

  @Test
  void theBundleGoesAsOctetsAnd413IsTooLarge() {
    status.set(204);
    doors().putMigrationBundle(new byte[] {1, 2, 3});
    assertEquals("PUT /agents/api/projects/qits/agents/developer/migration/bundle", request.get());
    assertEquals("application/octet-stream", contentType.get());
    assertArrayEquals(new byte[] {1, 2, 3}, received.get());

    status.set(413);
    answer.set("{\"error\":\"a bundle is at most 3 bytes\"}".getBytes(StandardCharsets.UTF_8));
    assertThrows(AgentsDoors.BundleTooLarge.class, () -> doors().putMigrationBundle(new byte[] {1, 2, 3, 4}));
  }

  @Test
  void aRestoredReportCarriesNoFindingsAndAReadyOneDoes() {
    answerJson(new JsonObject().put("id", MOVE.toString()));
    doors().reportMigration(new AgentsDoors.MigrationReport(MOVE, "RESTORED", List.of(), null));
    assertEquals(
        new JsonObject().put("migrationId", MOVE.toString()).put("state", "RESTORED"),
        new JsonObject(new String(received.get(), StandardCharsets.UTF_8)));

    doors().reportMigration(new AgentsDoors.MigrationReport(MOVE, "READY", List.of(), "s-1"));
    JsonObject ready = new JsonObject(new String(received.get(), StandardCharsets.UTF_8));
    assertEquals(List.of(), ready.getJsonArray("findings").getList());
    assertEquals("s-1", ready.getString("sessionId"));
    assertEquals("PUT /agents/api/projects/qits/agents/developer/migration/report", request.get());
  }

  @Test
  void theBundleIsReadAndA404IsNone() {
    answer.set(new byte[] {9, 8});
    assertArrayEquals(new byte[] {9, 8}, doors().migrationBundle().orElseThrow());

    status.set(404);
    answer.set(new byte[0]);
    assertEquals(Optional.empty(), doors().migrationBundle());

    status.set(502);
    assertThrows(AgentsDoors.Unavailable.class, () -> doors().migrationBundle());
    assertTrue(request.get().endsWith("/migration/bundle"));
  }
}
