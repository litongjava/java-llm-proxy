package nexus.io.llm.proxy.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import com.jfinal.kit.Kv;
import junit.framework.TestCase;
import nexus.io.llm.proxy.model.RequestRecord;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okhttp3.Response;
import okhttp3.Protocol;
import nexus.io.llm.proxy.model.Provider;
import nexus.io.llm.proxy.model.ProxySettings;
import nexus.io.tio.core.ChannelContext;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.common.sse.SseFrameReader;
import java.io.ByteArrayOutputStream;

public class ProxyAllocationTest extends TestCase {
  public void testJsonBodyHasExactLengthAndReplaysAcrossUtf8Boundaries() throws Exception {
    for (String text : List.of("", "{}", "a".repeat(8191) + "🙂中é".repeat(9000),
        "b".repeat(8191) + "\ud800!\udc00")) {
      RequestBody original = RequestBody.create(text, MediaType.get("application/json"));
      RequestBody body = ProxyService.jsonBody(text);
      assertEquals(original.contentType(), body.contentType());
      assertFalse(body.isOneShot());
      for (int i = 0; i < 2; i++) {
        assertEquals(original.contentLength(), body.contentLength());
        okio.Buffer expected = new okio.Buffer();
        okio.Buffer actual = new okio.Buffer();
        original.writeTo(expected);
        body.writeTo(actual);
        assertEquals(expected, actual);
      }
    }
  }

  public void testLargeSseCaptureKeepsOwnedFramesAndCopiesReusableBuffers() throws Exception {
    byte[] frame = ("data: " + "中文🙂".repeat(9000) + "\n\n").getBytes(StandardCharsets.UTF_8);
    byte[] reusable = frame.clone();
    RequestRecord record = new RequestRecord();
    record.stream = true;
    try (var capture = new BodyCapture(BodyCapture.INLINE)) {
      capture.writeFrame(frame);
      capture.write(reusable);
      reusable[0] = 0;
      capture.finish(record, "responseBody");
    }
    var sink = new ByteArrayOutputStream() {
      boolean shared;
      @Override public void write(byte[] bytes, int offset, int length) {
        if (bytes == frame) shared = true;
        super.write(bytes, offset, length);
      }
    };
    record.bufferedResponses().get("responseBody").writeTo(sink);
    assertTrue(sink.shared);
    assertEquals(new String(frame, StandardCharsets.UTF_8).repeat(2), sink.toString(StandardCharsets.UTF_8));
  }

  private final PluginHookService hooks = new PluginHookService() {
    @Override List<NativePlugin> enabled(String capability) { return List.of(); }
  };

  public void testNoPluginsPreserveBodiesWithoutSerialization() throws Exception {
    Kv payload = Kv.create().set("model", "test").set("input", "hello");
    assertSame(payload, hooks.transformRequest(payload, "responses", "responses", "test", true));
    assertSame(payload, hooks.thinking(payload, null, "test"));
    byte[] bytes = "data: test\n\n".getBytes(StandardCharsets.UTF_8);
    assertSame(bytes, hooks.responsePhase(bytes, "responses", null, null, null, "response_translator", "response.translate"));
    assertSame(bytes, hooks.response(bytes, null, null));
    assertSame(bytes, hooks.streamChunk(hooks.streamHooks(), bytes, 0, null, null, null, null, null));
    assertFalse(hooks.streamHooks().history());
    assertEquals("identity", hooks.authenticate(null, "identity"));
    assertEquals("test", hooks.route(null, payload, "responses", "test", true).model());
  }

  public void testUnchangedRequestNeedsNoBodyReadback() throws Exception {
    Request request = new Request.Builder().url("http://localhost/responses")
        .post(RequestBody.create("{}", MediaType.get("application/json"))).build();
    PluginHookService.Prepared before = hooks.before(request, null, null);
    assertSame(request, before.request());
    assertFalse(before.bodyChanged());
    assertNull(before.terminated());
    assertSame(request, hooks.request(request, null, null, null).request());
  }

  public void testStreamSnapshotDoesNotRefreshPluginsForEachChunk() throws Exception {
    int[] lookups = { 0 };
    PluginHookService counting = new PluginHookService() {
      @Override List<NativePlugin> enabled(String capability) { lookups[0]++; return List.of(); }
    };
    PluginHookService.StreamHooks snapshot = counting.streamHooks();
    byte[] bytes = { 1, 2, 3 };
    assertSame(bytes, counting.streamChunk(snapshot, bytes, -1, null, null, null, null, List.of()));
    assertSame(bytes, counting.streamChunk(snapshot, bytes, 0, null, null, null, null, List.of()));
    assertSame(bytes, counting.streamChunk(snapshot, bytes, 1, null, null, null, null, List.of()));
    assertEquals(1, lookups[0]);
  }

  public void testUtf8CaptureBoundariesForEveryByteLimit() {
    String original = "ASCII\u00e9\u4e2d\ud83d\ude80tail";
    byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
    for (int limit = 0; limit <= bytes.length + 1; limit++) {
      String prefix = Utf8Capture.prefix(original, limit);
      assertTrue(original.startsWith(prefix));
      assertTrue(prefix.getBytes(StandardCharsets.UTF_8).length <= limit);
      assertEquals(prefix, Utf8Capture.prefix(bytes, limit));
      Utf8Capture capture = new Utf8Capture();
      capture.write(bytes, 0, Math.min(limit, bytes.length));
      assertEquals(prefix, capture.utf8());
    }
    assertSame(original, Utf8Capture.prefix(original, bytes.length));
  }

  public void testCapturedUpstreamPreservesWireAcrossSpillAndClose() throws Exception {
    byte[] bytes = "a\ud83d\ude80z".getBytes(StandardCharsets.UTF_8);
    RequestRecord record = new RequestRecord();
    try (CapturedResponseBody captured = new CapturedResponseBody(ResponseBody.create(bytes, MediaType.get("application/json")), record, 3)) {
      assertEquals(new String(bytes, StandardCharsets.UTF_8), captured.string());
      assertFalse(record.responseTruncated);
    }
    try (var file = record.captures().get("upstreamResponseBody")) {
      assertTrue(java.util.Arrays.equals(bytes, java.nio.channels.Channels.newInputStream(file.position(0)).readAllBytes()));
    }
  }

  public void testBufferedResponseSharesOnlyUnchangedCompleteCaptures() throws Exception {
    String wire = "{\"text\":\"" + "中🙂".repeat(12000) + "\"}";
    for (int limit : new int[] { 32, BodyCapture.INLINE }) {
      for (boolean stream : new boolean[] { false, true }) {
        RequestRecord record = new RequestRecord();
        record.stream = stream;
        try (var body = new CapturedResponseBody(ResponseBody.create(wire, MediaType.get("application/json")), record, limit)) {
          assertTrue(body.source().peek().request(1));
          byte[] original = body.bytes();
          byte[] changed = original.clone();
          changed[2] = 'T';
          assertFalse(body.shareBuffered(record, original, changed));
          record.responseTruncated = true;
          assertFalse(body.shareBuffered(record, original, original));
          record.responseTruncated = false;
          assertTrue(body.shareBuffered(record, original, original));
          if (limit == 32) {
            assertSame(record.captures().get("upstreamResponseBody"), record.captures().get("responseBody"));
            assertEquals(wire, fileText(record, "responseBody"));
          } else if (stream) {
            var buffer = record.bufferedResponses().get("responseBody");
            assertSame(record.bufferedResponses().get("upstreamResponseBody"), buffer);
            assertEquals(wire, buffer.toString(StandardCharsets.UTF_8));
          } else {
            assertSame(record.upstreamResponseBody, record.responseBody);
            assertEquals(wire, record.responseBody);
          }
        } finally { record.captures().values().forEach(BodyCapture::close); }
      }
    }
  }

  public void testNoPluginStreamStillSendsAndPersistsCapturedResponse() throws Exception {
    String wire = "data: {\"text\":\"\u4e2d\ud83d\ude80\"}\n\ndata: [DONE]\n\n";
    byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
    for (boolean capture : new boolean[] { true, false }) {
      ByteArrayOutputStream sent = new ByteArrayOutputStream();
      RequestRecord record = new RequestRecord();
      record.protocol = "responses";
      record.requestBody = "saved request";
      record.status = 200;
      boolean[] completed = { false, false, false };
      ProxyService proxy = new ProxyService() {
        @Override boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) { return true; }
        @Override boolean sendStreamChunk(ChannelContext downstream, byte[] chunk) { sent.writeBytes(chunk); return true; }
        @Override void endStream(ChannelContext downstream) { completed[1] = true; }
        @Override void closeStream(ChannelContext downstream) { completed[2] = true; }
        @Override void finish(RequestRecord saved, Provider provider, ProxySettings settings) {
          assertSame(record, saved);
          assertEquals("saved request", saved.requestBody);
          assertEquals(capture ? wire : null, saved.responseBody);
          completed[0] = true;
        }
      };
      ProxySettings settings = new ProxySettings();
      settings.captureBodies = capture;
      Request request = new Request.Builder().url("http://localhost/responses").build();
      Response upstream = new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
          .header("Content-Type", "text/event-stream").body(ResponseBody.create(bytes, MediaType.get("text/event-stream"))).build();
      proxy.stream(null, null, new HttpResponse(), upstream, record, new Provider(), settings, 4096, null, hooks.streamHooks());
      assertEquals(wire, sent.toString(StandardCharsets.UTF_8));
      assertNull(record.error);
      assertFalse(record.responseTruncated);
      assertTrue(completed[0]);
      // A complete stream ends its body and keeps the connection for reuse.
      assertTrue(completed[1]);
      assertFalse(completed[2]);
    }
  }
  public void testDirectSseMetersOnceAndPreservesCommentsMalformedDataAndTrailingFrame() throws Exception {
    String wire = ": ping\r\n\r\ndata: invalid\n\nevent: delta\r\ndata: {\"type\":\"response.output_text.delta\",\r\n"
        + "data: \"delta\":\"中🙂\"}\r\n\r\ndata: {\"response\":{\"model\":\"actual\",\"usage\":{\"output_tokens\":12}}}";
    for (boolean translated : new boolean[] { false, true }) {
      RequestRecord record = new RequestRecord();
      record.status = 200;
      record.timestamp = System.currentTimeMillis();
      ByteArrayOutputStream sent = new ByteArrayOutputStream();
      ProxyService proxy = new ProxyService() {
        @Override boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) { return true; }
        @Override boolean sendStreamFrame(ChannelContext downstream, SseFrameReader.Chunk chunk) {
          assertFalse(translated);
          sent.write(chunk.wire(), chunk.offset(), chunk.length());
          assertEquals(sent.toString(StandardCharsets.UTF_8).contains("中🙂"), record.firstByteMs > 0);
          return true;
        }
        @Override boolean sendStreamChunk(ChannelContext downstream, byte[] chunk) {
          assertTrue(translated);
          sent.writeBytes(chunk);
          assertEquals(sent.toString(StandardCharsets.UTF_8).contains("中🙂"), record.firstByteMs > 0);
          return true;
        }
        @Override void endStream(ChannelContext downstream) { }
        @Override void closeStream(ChannelContext downstream) { fail("Unexpected stream interruption"); }
        @Override void finish(RequestRecord saved, Provider provider, ProxySettings settings) { }
      };
      Response upstream = new Response.Builder().request(new Request.Builder().url("http://localhost/test").build())
          .protocol(Protocol.HTTP_1_1).code(200).message("OK")
          .body(ResponseBody.create(wire.getBytes(StandardCharsets.UTF_8), MediaType.get("text/event-stream"))).build();
      var events = new ProxyService.ResponseStream(upstream.body().byteStream(), translated, "session", "issuer");
      ProxySettings settings = new ProxySettings();
      settings.captureBodies = false;
      proxy.stream(null, null, new HttpResponse(), upstream, record, new Provider(), settings, 4096, null, hooks.streamHooks(), events);
      assertEquals(wire, sent.toString(StandardCharsets.UTF_8));
      assertEquals(translated ? 0 : 12, record.outputTokens);
      assertEquals(translated ? null : "actual", record.responseModel);
      assertNull(record.responseBody);
    }
  }

  public void testDirectSseSendsFirstOutputAloneAndMetersBufferedEventsBeforeDisconnect() throws Exception {
    String first = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"中🙂\"}\n\n";
    String ready = "data: {\"model\":\"actual\"}\r\n\r\n: ping\n\ndata: {\"usage\":{\"output_tokens\":12}}\n\n";
    String wire = first + ready + "data: never sent";
    RequestRecord record = new RequestRecord();
    record.status = 200;
    java.util.ArrayList<String> sends = new java.util.ArrayList<>();
    ProxyService proxy = new ProxyService() {
      @Override boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) { return true; }
      @Override boolean sendStreamFrame(ChannelContext downstream, SseFrameReader.Chunk chunk) {
        sends.add(new String(chunk.wire(), chunk.offset(), chunk.length(), StandardCharsets.UTF_8));
        return sends.size() == 1;
      }
      @Override void closeStream(ChannelContext downstream) { }
      @Override void finish(RequestRecord saved, Provider provider, ProxySettings settings) { }
    };
    var body = new CapturedResponseBody(ResponseBody.create(wire, MediaType.get("text/event-stream")), record, 4096);
    var upstream = new Response.Builder().request(new Request.Builder().url("http://localhost/test").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build();
    proxy.stream(null, null, new HttpResponse(), upstream, record, new Provider(), new ProxySettings(), 4096, null,
        hooks.streamHooks(), new ProxyService.ResponseStream(body.byteStream(), false, "session", "issuer"));
    assertEquals(List.of(first, ready), sends);
    assertEquals(499, record.status);
    assertEquals("actual", record.responseModel);
    assertEquals(12, record.outputTokens);
    assertEquals(first + ready, record.responseBody);
    assertEquals(wire, record.upstreamResponseBody);
  }

  public void testDirectSseSharesOnlyTheUnchangedResponse() throws Exception {
    String first = ": ping\r\n\r\n";
    String wire = first + "data: " + "中🙂".repeat(12000);
    for (int limit : new int[] { 32, BodyCapture.INLINE }) {
      RequestRecord record = streamCapture(wire, limit, false, false);
      try {
        assertEquals(200, record.status);
        if (limit == 32) {
          assertSame(record.captures().get("upstreamResponseBody"), record.captures().get("responseBody"));
          assertEquals(wire, fileText(record, "responseBody"));
        } else {
          var bytes = record.bufferedResponses().get("responseBody");
          assertSame(record.bufferedResponses().get("upstreamResponseBody"), bytes);
          assertEquals(wire, bytes.toString(StandardCharsets.UTF_8));
        }
      } finally { record.captures().values().forEach(BodyCapture::close); }
    }
    RequestRecord changed = streamCapture(first, 4096, false, true);
    assertEquals(first, changed.upstreamResponseBody);
    assertEquals(": pong\r\n\r\n", changed.responseBody);
  }

  public void testStreamCaptureReleasesPrivateBlocksOnlyAfterBothFieldsAreConsumed() throws Exception {
    for (int remaining : new int[] { 0, 64 }) {
      // At an exact block boundary a disconnect prevents the next read altogether.
      String first = "data: " + "x".repeat(8192 * 9 - 8 - remaining) + "\n\n";
      String wire = first + "data: later\n\n";
      RequestRecord record = streamCapture(wire, BodyCapture.INLINE, true, false);
      var original = record.bufferedResponses().get("upstreamResponseBody");
      var response = record.bufferedResponses().get("responseBody");
      assertEquals(remaining == 0 ? first : wire, original.toString(StandardCharsets.UTF_8));
      assertEquals(first, response.toString(StandardCharsets.UTF_8));
      assertEquals(remaining == 0, original == response);
      BodyCapture.release(record);
      BodyCapture.release(record);
      assertEquals(0, original.size());
      assertEquals(0, response.size());
      assertTrue(record.bufferedResponses().isEmpty());
    }
  }

  public void testClientDisconnectKeepsOnlyForwardedPrefixDespiteReadAhead() throws Exception {
    String first = "data: 中🙂\n\n";
    String wire = first + "data: later\n\n";
    for (int limit : new int[] { 1, 4096 }) {
      RequestRecord record = streamCapture(wire, limit, true, false);
      try {
        assertEquals(499, record.status);
        assertEquals(wire, limit == 1 ? fileText(record, "upstreamResponseBody") : record.upstreamResponseBody);
        assertEquals(first, limit == 1 ? fileText(record, "responseBody") : record.responseBody);
      } finally { record.captures().values().forEach(BodyCapture::close); }
    }
  }

  public void testKnownLargeStreamSpillsEarlyButStoresOnlyActualBytesOnDisconnect() throws Exception {
    String first = "data: " + "a".repeat(70000) + "\n\n";
    String wire = first + "data: " + "b".repeat(BodyCapture.INLINE) + "\n\n";
    RequestRecord record = streamCapture(wire, BodyCapture.INLINE, true, false);
    try {
      assertEquals(499, record.status);
      assertNotNull(record.captures().get("upstreamResponseBody"));
      String received = fileText(record, "upstreamResponseBody");
      assertTrue(received.length() > first.length() && received.length() < wire.length());
      assertTrue(wire.startsWith(received));
      assertEquals(first, fileText(record, "responseBody"));
    } finally { record.captures().values().forEach(BodyCapture::close); }
  }

  public void testConsumedUpstreamPrefixPreventsSharing() throws Exception {
    RequestRecord record = new RequestRecord();
    String wire = "data: earlier\n\ndata: later\n\n";
    try (var body = new CapturedResponseBody(ResponseBody.create(wire, MediaType.get("text/event-stream")), record, 4096)) {
      body.source().skip(15);
      assertFalse(body.claimStream());
      byte[] suffix = body.source().readByteArray();
      assertEquals("data: later\n\n", new String(suffix, StandardCharsets.UTF_8));
      assertFalse(body.shareBuffered(record, suffix, suffix));
    }
    assertEquals(wire, record.upstreamResponseBody);
  }

  private static String fileText(RequestRecord record, String field) throws Exception {
    return new String(java.nio.channels.Channels.newInputStream(record.captures().get(field).position(0)).readAllBytes(), StandardCharsets.UTF_8);
  }

  private RequestRecord streamCapture(String wire, int limit, boolean cancel, boolean rewrite) throws Exception {
    RequestRecord record = new RequestRecord();
    record.stream = true;
    record.status = 200;
    ProxyService proxy = new ProxyService() {
      @Override boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) { return true; }
      @Override boolean sendStreamChunk(ChannelContext downstream, byte[] chunk) { assertTrue(rewrite); return !cancel; }
      @Override boolean sendStreamFrame(ChannelContext downstream, SseFrameReader.Chunk chunk) {
        assertFalse(rewrite);
        String frame = new String(chunk.wire(), chunk.offset(), chunk.length(), StandardCharsets.UTF_8);
        assertTrue(wire.contains(frame));
        assertEquals(Integer.toHexString(chunk.length()) + "\r\n" + frame + "\r\n", new String(chunk.wire(), StandardCharsets.UTF_8));
        return !cancel;
      }
      @Override void endStream(ChannelContext downstream) { }
      @Override void closeStream(ChannelContext downstream) { }
      @Override void finish(RequestRecord saved, Provider provider, ProxySettings settings) { }
    };
    var body = new CapturedResponseBody(ResponseBody.create(wire, MediaType.get("text/event-stream")), record, limit);
    Response raw = new Response.Builder().request(new Request.Builder().url("http://localhost/test").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build();
    Response upstream = UpstreamResponseService.normalizeContentType(raw);
    var input = body.byteStream();
    if (rewrite) input = new SseFrameInputStream(input, 4096, frame -> ": pong\r\n\r\n".getBytes(StandardCharsets.UTF_8));
    proxy.stream(null, null, new HttpResponse(), upstream, record, new Provider(), new ProxySettings(), limit, null,
        hooks.streamHooks(), new ProxyService.ResponseStream(input, rewrite, "session", "issuer"));
    assertFalse(record.responseTruncated);
    return record;
  }

  public void testClientDisconnectIsNotUpstreamFailure() throws Exception {
    RequestRecord record = new RequestRecord();
    record.status = 200;
    boolean[] closed = { false, false };
    ProxyService proxy = new ProxyService() {
      @Override boolean sendStreamHeaders(ChannelContext downstream, HttpResponse response) { return true; }
      @Override boolean sendStreamChunk(ChannelContext downstream, byte[] chunk) { return false; }
      @Override void endStream(ChannelContext downstream) { closed[1] = true; }
      @Override void closeStream(ChannelContext downstream) { closed[0] = true; }
      @Override void finish(RequestRecord saved, Provider provider, ProxySettings settings) { }
    };
    Response upstream = new Response.Builder().request(new Request.Builder().url("http://localhost/test").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(ResponseBody.create("data: {}\n\n", MediaType.get("text/event-stream"))).build();
    proxy.stream(null, null, new HttpResponse(), upstream, record, new Provider(), new ProxySettings(), 4096, null, hooks.streamHooks());
    assertEquals(499, record.status);
    assertEquals("Client disconnected", record.error);
    // An interrupted stream still closes the connection.
    assertTrue(closed[0]);
    assertFalse(closed[1]);
  }
}
