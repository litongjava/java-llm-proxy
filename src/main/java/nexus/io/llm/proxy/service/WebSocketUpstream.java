package nexus.io.llm.proxy.service;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import com.jfinal.kit.Kv;
import nexus.io.tio.core.exception.TioDecodeException;
import nexus.io.tio.websocket.client.WebSocketConnection;
import nexus.io.tio.websocket.common.Opcode;
import nexus.io.tio.websocket.common.WebSocketPacket;
import nexus.io.tio.websocket.common.WebSocketText;
import okhttp3.Request;

/** One upstream connection. Only the session worker mutates turn state. */
final class WebSocketUpstream {
  interface Listener {
    void received(WebSocketUpstream source, byte[] payload, boolean binary);
    void lost(WebSocketUpstream source);
  }

  record Handshake(int status, Kv headers, String body) {}
  private final CompletableFuture<Handshake> handshake;
  private final WebSocketConnection socket;
  private final long opened = System.nanoTime();
  private final Semaphore consumed = new Semaphore(0);
  private final Semaphore pendingBytes;
  // Keep ordered writes off the session worker so cancellation and the first-event timer can always run.
  private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
      new ArrayBlockingQueue<>(64), Thread.ofVirtual().name("ws-write").factory());

  WebSocketUpstream(Request request, String proxyUrl, boolean compression, int max, Listener listener,
      CompletableFuture<Handshake> handshake) {
    this.handshake = handshake;
    pendingBytes = new Semaphore(max);
    var outbound = ManagementHttpService.outboundProxy(proxyUrl);
    socket = new WebSocketConnection(outbound.proxy(), max);
    URI uri = URI.create(request.url().toString().replaceFirst("^http", "ws"));
    var headers = new LinkedHashMap<String, String>();
    request.headers().forEach(pair -> headers.put(pair.getFirst(), pair.getSecond()));
    Thread.ofVirtual().name("ws-read").start(() -> {
      try (socket) {
        var result = socket.connect(uri, headers, outbound.authorization(), compression, ResponsesWebSocketSupport::accountError);
        handshake.complete(new Handshake(result.status, HeaderService.redact(result.headers), result.body));
        if (result.status != 101) return;
        while (!writer.isShutdown()) {
          WebSocketPacket packet = socket.read();
          if (packet == null) break;
          listener.received(this, packet.getBody(), packet.getWsOpcode() == Opcode.BINARY);
          consumed.acquire(); // Do not inflate or enqueue another message until the worker drains this one.
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (IOException | TioDecodeException closed) {
        // The session owns retry and fallback. Never log response bodies or credentials here.
      } finally {
        writer.shutdownNow();
        if (!handshake.isDone()) handshake.complete(new Handshake(502, Kv.create(), ""));
        listener.lost(this);
      }
    });
  }

  boolean upgrading() { return !handshake.isDone(); }
  void resume() { consumed.release(); }
  boolean reusable() { return !writer.isShutdown() && withinLifetime(System.nanoTime() - opened); }
  static boolean withinLifetime(long age) { return age < TimeUnit.MINUTES.toNanos(55); }
  void send(String[] parts) {
    if (parts.length == 1) send(parts[0]);
    else send(WebSocketText.ofParts(parts));
  }
  void send(String message) {
    if (message.length() < 1024 * 1024) {
      byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
      enqueue(bytes.length, () -> socket.send(bytes, false));
    } else {
      send(new WebSocketText(message));
    }
  }
  private void send(WebSocketText text) { enqueue(text.byteLength(), () -> socket.send(text)); }
  void send(byte[] bytes) { enqueue(bytes.length, () -> socket.send(bytes, true)); }

  @FunctionalInterface private interface Write { void run() throws IOException; }

  private void enqueue(int size, Write write) {
    // Bound slow peers by bytes as well as frame count. Never block the session worker.
    if (!pendingBytes.tryAcquire(size)) { cancel(); return; }
    try {
      writer.execute(() -> {
        try { write.run(); }
        catch (IOException failed) { cancel(); }
        finally { pendingBytes.release(size); }
      });
    } catch (RejectedExecutionException closedOrFull) { cancel(); }
  }

  void cancel() {
    socket.cancel();
    writer.shutdownNow();
    consumed.release();
  }
}
