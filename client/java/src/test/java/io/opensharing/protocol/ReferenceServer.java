package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.extension.ExtensionContext;

final class ReferenceServer implements ExtensionContext.Store.CloseableResource {
  static final String PROTOCOL_PATH = "/sdk-tests/open-sharing";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
  private final Process process;
  private final String endpoint;
  private final Path log;

  private ReferenceServer(Process process, String endpoint, Path log) {
    this.process = process;
    this.endpoint = endpoint;
    this.log = log;
  }

  static ReferenceServer open() throws Exception {
    String configured = System.getenv("OPENSHARING_SERVER_URL");
    if (configured != null && !configured.isBlank()) {
      var server = new ReferenceServer(null, configured.strip().replaceAll("/+$", ""), null);
      server.awaitReady();
      return server;
    }
    Path directory = Files.createTempDirectory("opensharing-reference-server-");
    Path jar = executableJar();
    int port;
    try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      port = socket.getLocalPort();
    }
    String endpoint = "http://127.0.0.1:" + port;
    Path log = directory.resolve("server.log");
    Process process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx768m",
                "-Dserver.port=" + port,
                "-Dserver.public-url=" + endpoint,
                "-Dprotocol.base-path=" + PROTOCOL_PATH,
                "-Dhibernate.connection.url=jdbc:h2:mem:sdk;DB_CLOSE_DELAY=-1",
                "-Dhibernate.connection.driver_class=org.h2.Driver",
                "-Dhibernate.connection.username=sa",
                "-Dhibernate.connection.password=",
                "-Dcom.linecorp.armeria.numCommonWorkers=2",
                "-jar",
                jar.toString())
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    var server = new ReferenceServer(process, endpoint, log);
    try {
      server.awaitReady();
      return server;
    } catch (Exception | AssertionError e) {
      server.close();
      throw e;
    }
  }

  JsonNode request(String method, String path, String token, String body, int status)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(endpoint + path)).timeout(Duration.ofSeconds(10));
    if (token != null) request.header("Authorization", "Bearer " + token);
    if (body != null) request.header("Content-Type", "application/json");
    request.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    var response = http.send(request.build(), BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), method + " " + path);
    return JSON.readTree(response.body());
  }

  private static Path executableJar() throws IOException {
    String configured = System.getenv("OPENSHARING_SERVER_JAR");
    if (configured != null && !configured.isBlank()) {
      Path jar = Path.of(configured).toAbsolutePath();
      assertTrue(Files.isRegularFile(jar), "Missing reference-server executable: " + jar);
      return jar;
    }
    Path target = Path.of("..", "..", "server", "opensharing-server", "target");
    String missing = "Build the reference server first, or set OPENSHARING_SERVER_JAR.";
    assertTrue(Files.isDirectory(target), missing);
    try (var files = Files.list(target)) {
      var jars =
          files
              .filter(
                  path -> path.getFileName().toString().matches("opensharing-server-.*-exec\\.jar"))
              .toList();
      assertEquals(1, jars.size(), missing);
      return jars.get(0).toAbsolutePath();
    }
  }

  private void awaitReady() throws Exception {
    String diagnostic = log == null ? endpoint : log.toString();
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (System.nanoTime() < deadline) {
      if (process != null) {
        assertTrue(process.isAlive(), "Reference server exited; inspect " + diagnostic);
      }
      try {
        var request =
            HttpRequest.newBuilder(URI.create(endpoint + "/"))
                .timeout(Duration.ofMillis(500))
                .build();
        if (http.send(request, BodyHandlers.discarding()).statusCode() == 404) return;
      } catch (IOException e) {
        // The process may be starting before its listener is ready.
      }
      Thread.sleep(100);
    }
    throw new AssertionError("Reference server did not become ready; inspect " + diagnostic);
  }

  @Override
  public void close() throws InterruptedException {
    if (process == null) return;
    process.destroy();
    if (!process.waitFor(15, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      assertTrue(
          process.waitFor(5, TimeUnit.SECONDS), "Reference server did not stop; inspect " + log);
    }
  }
}
