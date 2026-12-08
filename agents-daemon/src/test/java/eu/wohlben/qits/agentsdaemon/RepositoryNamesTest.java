package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The githost's repository row read, against a local server: path and bearer, a found row, an
 * unknown id (404), a githost that is down or answers an error, and an answer that is not the row's
 * shape. The provider's own recording of the read is {@link GithostPactTest}.
 */
class RepositoryNamesTest {

  static final String ID = "00000000-0000-4000-8000-000000000002";
  static final String PROJECT = "00000000-0000-4000-8000-000000000001";

  HttpServer server;
  final List<String> paths = new CopyOnWriteArrayList<>();
  final AtomicReference<String> authorization = new AtomicReference<>();
  final AtomicInteger status = new AtomicInteger(200);
  final AtomicReference<String> body =
      new AtomicReference<>(
          "{\"repository\":{\"id\":\"" + ID + "\",\"name\":\"contract-service\",\"projectId\":\"" + PROJECT + "\"}}");

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
          authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] answer = body.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), answer.length);
          exchange.getResponseBody().write(answer);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  RepositoryNames names(String token) {
    return new RepositoryNames(
        HttpAgentsDoors.client(), "http://127.0.0.1:" + server.getAddress().getPort() + "/", token);
  }

  @Test
  void aFoundRowIsNamedAskedOfTheGithostWithTheBearerAndCached() {
    RepositoryNames names = names("a-token");

    assertEquals(Optional.of("contract-service"), names.nameOf(ID, PROJECT));
    assertEquals(Optional.of("contract-service"), names.nameOf(ID, null), "any project when none is given");
    assertEquals(List.of("GET /githost/api/repository-records/" + ID), paths, "asked once");
    assertEquals("Bearer a-token", authorization.get());
  }

  @Test
  void aRowOfAnotherProjectIsNotNamed() {
    assertEquals(Optional.empty(), names("a-token").nameOf(ID, "another-project"));
  }

  @Test
  void noTokenSendsNoBearer() {
    names(" ").nameOf(ID, PROJECT);
    assertEquals(null, authorization.get());
  }

  @Test
  void aBlankIdIsNotAsked() {
    RepositoryNames names = names("a-token");
    assertEquals(Optional.empty(), names.nameOf(null, PROJECT));
    assertEquals(Optional.empty(), names.nameOf(" ", PROJECT));
    assertEquals(List.of(), paths);
  }

  @Test
  void anUnknownIdIsNotFoundAndCached() {
    status.set(404);
    body.set("{\"error\":\"no-such-repository\"}");
    RepositoryNames names = names("a-token");

    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    assertEquals(1, paths.size(), "a 404 is an answer: not asked again");
  }

  @Test
  void aRowWithNoNameYetIsNotNamed() {
    body.set("{\"repository\":{\"id\":\"" + ID + "\",\"name\":null,\"projectId\":\"" + PROJECT + "\"}}");
    assertEquals(Optional.empty(), names("a-token").nameOf(ID, PROJECT));
  }

  @Test
  void anAnswerWithNoRowIsNotNamed() {
    body.set("{}");
    assertEquals(Optional.empty(), names("a-token").nameOf(ID, PROJECT));
  }

  @Test
  void anErrorAnswerIsAskedAgainNextTime() {
    status.set(503);
    body.set("down");
    RepositoryNames names = names("a-token");

    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    status.set(200);
    body.set("{\"repository\":{\"name\":\"contract-service\",\"projectId\":\"" + PROJECT + "\"}}");
    assertEquals(Optional.of("contract-service"), names.nameOf(ID, PROJECT));
    assertEquals(2, paths.size());
  }

  @Test
  void aMalformedAnswerIsAskedAgainNextTime() {
    body.set("not json");
    RepositoryNames names = names("a-token");

    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    assertEquals(2, paths.size(), "a failure is not cached");
  }

  @Test
  void aGithostThatIsDownIsAskedAgainNextTime() throws IOException {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    RepositoryNames names = new RepositoryNames(HttpAgentsDoors.client(), "http://127.0.0.1:" + closed, "a-token");

    assertEquals(Optional.empty(), names.nameOf(ID, PROJECT));
    assertEquals(null, names.lookup(ID), "a failure, not an answer");
  }

  @Test
  void anInterruptedLookupKeepsTheInterrupt() {
    Thread.currentThread().interrupt();
    try {
      assertEquals(null, names("a-token").lookup(ID));
      assertEquals(true, Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }
}
