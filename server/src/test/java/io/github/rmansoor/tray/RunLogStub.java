package io.github.rmansoor.tray;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** A Carte that answers {@code /kettle/trayLog/} as told, and keeps what it was sent. */
final class RunLogStub implements AutoCloseable {

  record Call(String method, String path, String signature, String authorization, String body) {}

  final HttpServer server;
  final List<Call> calls = new CopyOnWriteArrayList<>();
  volatile int status = 200;
  volatile String answer = "{}";
  /** Instead of {@link #answer}, if set. */
  volatile java.util.function.Function<Call, String> answers;
  volatile String location;
  /** Sends the answer's headers, then a byte every 50 ms without end. */
  volatile boolean drip;

  RunLogStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r, "run-log-stub");
      t.setDaemon(true);
      return t;
    }));
    server.createContext("/", this::handle);
    server.start();
  }

  private void handle(HttpExchange ex) throws IOException {
    var h = ex.getRequestHeaders();
    Call call = new Call(ex.getRequestMethod(), ex.getRequestURI().toString(), h.getFirst("X-Tray-Signature"),
        h.getFirst("Authorization"), new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    calls.add(call);
    try (ex) {
      if (location != null) {
        ex.getResponseHeaders().add("Location", location);
      }
      if (drip) {
        ex.sendResponseHeaders(200, 0);
        while (true) {
          ex.getResponseBody().write(' ');
          ex.getResponseBody().flush();
          Thread.sleep(50);
        }
      }
      byte[] b = (answers == null ? answer : answers.apply(call)).getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
      ex.getResponseBody().write(b);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
