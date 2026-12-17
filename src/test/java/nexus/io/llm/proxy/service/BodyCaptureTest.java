package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import java.io.StringWriter;
import java.sql.DriverManager;
import com.alibaba.fastjson2.JSON;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BodyCaptureTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private String previous;
  private StorageService storage;
  private final RequestRecord record = new RequestRecord();
  private final String text = "x".repeat(8191) + "🙂中\t\r\n\"\\".repeat(8200);

  @Before public void setup() {
    previous = EnvUtils.get("proxy.data-dir");
    EnvUtils.set("proxy.data-dir", folder.getRoot().toString());
    storage = new StorageService();
    record.id = "stream";
    record.stream = true;
    record.status = 200;
  }

  @After public void restoreDirectory() {
    EnvUtils.set("proxy.data-dir", previous);
    if (storage != null) storage.close();
  }

  @Test public void writerRecyclesWalDuringSmallIndependentCommits() throws Exception {
    var wal = folder.getRoot().toPath().resolve("proxy.db-wal");
    for (int i = 0; i < 120; i++) {
      record.id = "wal-" + i;
      record.requestBody = "a".repeat(16000) + i;
      storage.record(record);
    }
    // No long-lived reader: the writer can reuse the WAL before the default 1000-page checkpoint.
    assertTrue(java.nio.file.Files.size(wal) < 900L * 4096);
    assertEquals(120, storage.queuedUsage(120).size());
    assertEquals("a".repeat(16000) + 0, storage.detail("wal-0").requestBody);
    assertEquals(record.requestBody, storage.detail(record.id).requestBody);
  }

  @Test public void usageQueueKeepsTimestampAndIdOrderAcrossAcknowledgements() throws Exception {
    assertTrue(storage.queuedUsage(200).isEmpty());
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var statement = connection.createStatement()) {
      statement.executeUpdate("""
          WITH RECURSIVE ids(n) AS (SELECT 1025 UNION ALL SELECT n-1 FROM ids WHERE n>1)
          INSERT INTO requests(id,timestamp,summary,body)
          SELECT printf('%04d',n),n%2,json_object('id',printf('%04d',n)),'{}' FROM ids
          """);
    }
    assertEquals(java.util.List.of("0002", "0004"), storage.queuedUsage(2).stream().map(r -> r.id).toList());
    storage.acknowledgeUsage(java.util.List.of("0002"));
    assertEquals(java.util.List.of("0004", "0006"), storage.queuedUsage(2).stream().map(r -> r.id).toList());
    assertTrue(storage.queuedUsage(0).isEmpty());
    var remaining = storage.queuedUsage(-1);
    assertEquals(1024, remaining.size());
    storage.acknowledgeUsage(remaining.stream().map(r -> r.id).toList());
    assertTrue(storage.queuedUsage(200).isEmpty());
  }

  @Test public void parallelRecordsAreReadableBeforeAndAfterWriterShutdown() throws Exception {
    try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var writes = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 16; i++) {
        var item = new RequestRecord();
        item.id = "parallel-" + i;
        item.timestamp = System.currentTimeMillis();
        item.responseBody = i % 2 == 0 ? text + i : item.id;
        writes.add(pool.submit(() -> {
          storage.record(item, 1, null);
          assertEquals(item.responseBody, storage.detail(item.id).responseBody);
        }));
      }
      for (var write : writes) write.get(20, java.util.concurrent.TimeUnit.SECONDS);
    }
    storage.close();
    assertFalse(new java.io.File(folder.getRoot(), "proxy.db-wal").exists());
    try (var reopened = new StorageService()) {
      assertEquals(16, reopened.queuedUsage(20).size());
      assertEquals(text + 10, reopened.detail("parallel-10").responseBody);
    }
  }

  @Test public void concurrentChunkedRecordsKeepStagedAndStreamedBodiesSeparate() throws Exception {
    byte[] bytes = new byte[140000];
    new java.util.Random(91).nextBytes(bytes);
    String body = java.util.Base64.getEncoder().encodeToString(bytes);
    try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var writes = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 8; i++) {
        var item = new RequestRecord();
        item.id = "chunks-" + i;
        item.transport = i % 2 == 0 ? "websocket" : "http";
        item.timestamp = System.currentTimeMillis();
        if (i < 2) {
          item.responseBody = item.upstreamResponseBody = item.id + body;
        } else {
          item.stream = true;
          try (var capture = new BodyCapture(i < 6 ? BodyCapture.INLINE : 8192)) {
            capture.write((item.id + body).getBytes(UTF_8));
            capture.finish(item, "responseBody", "upstreamResponseBody");
          }
        }
        item.requestBody = text + item.id;
        item.upstreamRequestBody = body.repeat(3) + item.id;
        writes.add(pool.submit(() -> storage.record(item, 1, null)));
      }
      for (var write : writes) write.get(20, java.util.concurrent.TimeUnit.SECONDS);
    }
    for (int i = 0; i < 8; i++) {
      String id = "chunks-" + i;
      var saved = storage.detail(id);
      assertEquals(id + body, saved.responseBody);
      assertEquals(saved.responseBody, saved.upstreamResponseBody);
      assertEquals(text + id, saved.requestBody);
      assertEquals(body.repeat(3) + id, saved.upstreamRequestBody);
    }
  }

  private void capture(String field, String value, int step) {
    byte[] bytes = value.getBytes(UTF_8);
    try (var capture = new BodyCapture(BodyCapture.INLINE)) {
      for (int i = 0; i < bytes.length; i += step) capture.write(bytes, i, Math.min(step, bytes.length - i));
      capture.finish(record, field);
    }
  }

  @Test public void identicalStreamsBypassStringsAcrossDifferentReadBoundaries() throws Exception {
    capture("upstreamResponseBody", text, 4096);
    capture("responseBody", text, 19001);
    assertNull(record.responseBody);
    assertNull(record.upstreamResponseBody);
    assertFalse(JsonUtils.toJson(record).contains("bufferedResponses"));
    storage.record(record);
    assertNull(record.responseBody);
    assertNull(record.upstreamResponseBody);
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var query = db.createStatement();
        var rows = query.executeQuery("SELECT fields FROM request_body_chunks WHERE seq=0")) {
      assertTrue(rows.next());
      assertEquals("responseBody,upstreamResponseBody", rows.getString(1));
      assertFalse(rows.next());
    }
    RequestRecord loaded = storage.detail(record.id);
    assertEquals(text, loaded.responseBody);
    assertSame(loaded.responseBody, loaded.upstreamResponseBody);
    var json = new StringWriter();
    storage.detail(record.id, () -> json);
    var detail = JSON.parseObject(json.toString()).getJSONObject("data");
    assertEquals(text, detail.getString("responseBody"));
    assertEquals(text, detail.getString("upstreamResponseBody"));
  }

  @Test public void detailBatchesDenseJsonEscapesWithoutChangingEitherBody() throws Exception {
    StringBuilder controls = new StringBuilder();
    for (char c = 0; c < 32; c++) controls.append(c);
    String body = "x".repeat(8191) + ("🙂中\"\\" + controls).repeat(3000);
    record.responseBody = record.upstreamResponseBody = body;
    storage.record(record);
    var json = new StringWriter() {
      int writes;
      @Override public void write(int c) { writes++; super.write(c); }
      @Override public void write(char[] chars, int off, int len) { writes++; super.write(chars, off, len); }
      @Override public void write(String s, int off, int len) { writes++; super.write(s, off, len); }
    };
    storage.detail(record.id, () -> json);
    var detail = JSON.parseObject(json.toString()).getJSONObject("data");
    assertEquals(body, detail.getString("responseBody"));
    assertEquals(body, detail.getString("upstreamResponseBody"));
    assertTrue(json.toString().contains("\\u000a\\u000b"));
    assertTrue("writes=" + json.writes, json.writes < 2000);
  }

  @Test public void recycledReadsAndSharedFramesKeepIndependentLifetimes() {
    String first = "a".repeat(8192);
    String frame = "中🙂".repeat(10000);
    byte[] shared = frame.getBytes(UTF_8);
    byte[] scratch = first.getBytes(UTF_8);
    try (var capture = new BodyCapture(BodyCapture.INLINE)) {
      capture.write(scratch);
      java.util.Arrays.fill(scratch, (byte) 'b');
      capture.write(scratch, 0, 17);
      capture.writeFrame(shared);
      capture.write(scratch);
      capture.finish(record, "responseBody", "upstreamResponseBody");
    }
    storage.record(record);
    BodyCapture.release(record);
    assertArrayEquals(frame.getBytes(UTF_8), shared);
    var loaded = storage.detail(record.id);
    assertEquals(first + "b".repeat(17) + frame + "b".repeat(8192), loaded.responseBody);
    assertEquals(loaded.responseBody, loaded.upstreamResponseBody);
  }

  @Test public void sameSizeRewritesAndForkedPrefixesStayDistinct() {
    try (var first = new BodyCapture(BodyCapture.INLINE)) {
      first.write(text.getBytes(UTF_8));
      try (var second = first.fork()) {
        first.write('1');
        second.write('2');
        first.finish(record, "upstreamResponseBody");
        second.finish(record, "responseBody");
      }
    }
    storage.record(record);
    RequestRecord loaded = storage.detail(record.id);
    assertEquals(text + "1", loaded.upstreamResponseBody);
    assertEquals(text + "2", loaded.responseBody);
  }

  @Test public void spillFlushesPartialBlocksBeforeForkAndKeepsAppending() throws Exception {
    String prefix = "a".repeat(65535) + "🙂";
    try (var capture = new BodyCapture(32)) {
      capture.write("a".repeat(32).getBytes(UTF_8));
      capture.writeFrame((prefix.substring(32) + "ahead").getBytes(UTF_8));
      try (var copy = capture.fork(prefix.getBytes(UTF_8).length)) {
        capture.write('!');
        copy.write('?');
        capture.finish(record, "upstreamResponseBody");
        copy.finish(record, "responseBody");
      }
    }
    storage.record(record);
    assertFalse(record.responseTruncated);
    var saved = storage.detail(record.id);
    assertEquals(prefix + "ahead!", saved.upstreamResponseBody);
    assertEquals(prefix + "?", saved.responseBody);
  }

  @Test public void separateSpillFilesShareChunksOnlyForByteIdenticalResponses() throws Exception {
    String prefix = "x".repeat(BodyCapture.INLINE) + "🙂\n";
    for (String tail : new String[]{"a", "b", ""}) {
      RequestRecord item = record.copy();
      item.id = "spill-" + tail;
      try (var client = new BodyCapture(); var upstream = new BodyCapture()) {
        upstream.write((prefix + "a").getBytes(UTF_8));
        client.write(prefix.getBytes(UTF_8));
        client.write(tail.getBytes(UTF_8));
        upstream.finish(item, "upstreamResponseBody");
        client.finish(item, "responseBody");
      }
      assertNotSame(item.captures().get("responseBody"), item.captures().get("upstreamResponseBody"));
      storage.record(item);
      item.captures().values().forEach(file -> assertFalse(file.isOpen()));
      var loaded = storage.detail(item.id);
      assertEquals(prefix + tail, loaded.responseBody);
      assertEquals(prefix + "a", loaded.upstreamResponseBody);
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
          var query = db.prepareStatement("SELECT count(*) FROM request_body_chunks WHERE request_id=? AND seq=0")) {
        query.setString(1, item.id);
        try (var rows = query.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(tail.equals("a") ? 1 : 2, rows.getInt(1));
        }
      }
    }
  }

  @Test public void rewrittenBodiesDoNotInflateInlineJsonAndRemainIndependent() throws Exception {
    record.requestBody = "a".repeat(65536);
    record.upstreamRequestBody = "b".repeat(65536);
    capture("responseBody", text, 4096);
    capture("upstreamResponseBody", text + "!", 8192);
    storage.record(record);
    assertNull(record.responseBody);
    assertNull(record.upstreamResponseBody);
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement(); var row = sql.executeQuery("SELECT length(body) FROM requests")) {
      assertTrue(row.next());
      assertTrue(row.getInt(1) < 4096);
    }
    var loaded = storage.detail(record.id);
    assertEquals(record.requestBody, loaded.requestBody);
    assertEquals(record.upstreamRequestBody, loaded.upstreamRequestBody);
    assertEquals(text, loaded.responseBody);
    assertEquals(text + "!", loaded.upstreamResponseBody);
  }

  @Test public void nonStreamingRequestsChunkAt64KWithoutAnExistingStream() throws Exception {
    record.stream = false;
    record.requestBody = "a".repeat(65535);
    record.upstreamRequestBody = "b".repeat(65536);
    storage.record(record);
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement(); var row = sql.executeQuery("SELECT body FROM requests")) {
      assertTrue(row.next());
      var stored = JSON.parseObject(row.getString(1));
      assertEquals(record.requestBody, stored.getString("requestBody"));
      assertNull(stored.getString("upstreamRequestBody"));
    }
    assertEquals(record.upstreamRequestBody, storage.detail(record.id).upstreamRequestBody);
  }

  @Test public void longMediaPreviewsRemainSqliteTextInUtf8AndExistingUtf16Databases() throws Exception {
    String prompt = JSON.toJSONString(text);
    String original = "{\"input\":" + prompt + ",\"file_data\":\"QUJD\"}";
    String preview = "{\"input\":" + prompt + ",\"file_data\":\"[media omitted: file, 4 base64 chars]\"}";
    for (String encoding : java.util.List.of("UTF-8", "UTF-16le")) {
      var root = folder.newFolder().toPath();
      EnvUtils.set("proxy.data-dir", root.toString());
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement()) {
        sql.execute("PRAGMA encoding='" + encoding + "'");
        sql.execute("CREATE TABLE existing(id INTEGER)");
      }
      try (var store = new StorageService(); var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db"));
          var sql = db.createStatement()) {
        record.requestBody = record.upstreamRequestBody = original;
        store.record(record);
        try (var rows = sql.executeQuery("SELECT typeof(body),json_valid(body),body FROM requests")) {
          assertTrue(rows.next());
          assertEquals("text", rows.getString(1));
          assertEquals(1, rows.getInt(2));
          var expected = record.copy();
          expected.requestBody = expected.upstreamRequestBody = preview;
          assertEquals(JsonUtils.toJson(expected), rows.getString(3));
        }
        assertEquals(preview, store.detail(record.id).requestBody);
        var sink = new StringWriter();
        store.detail(record.id, () -> sink);
        var detail = JSON.parseObject(sink.toString()).getJSONObject("data");
        assertEquals(original, detail.getString("requestBody"));
        assertEquals(original, detail.getString("upstreamRequestBody"));
      }
    }
  }

  @Test public void inlineLimitAppliesToPreviewNotOriginalAndPreservesAllFourBodies() throws Exception {
    String prefix = "{\"input\":\"", suffix = "\",\"file_data\":\"[media omitted: file, 4 base64 chars]\"}";
    String input = prefix + "中".repeat(BodyCapture.INLINE - prefix.length() - suffix.length());
    record.requestBody = input + "\",\"file_data\":\"QUJD\"}";
    record.upstreamRequestBody = input + "!\",\"file_data\":\"QUJD\"}";
    record.responseBody = "client";
    record.upstreamResponseBody = "upstream";
    storage.record(record);
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement(); var row = sql.executeQuery("SELECT body FROM requests")) {
      assertTrue(row.next());
      var stored = JSON.parseObject(row.getString(1));
      assertEquals(input + suffix, stored.getString("requestBody"));
      assertNull(stored.getString("upstreamRequestBody"));
    }
    var sink = new StringWriter();
    storage.detail(record.id, () -> sink);
    var detail = JSON.parseObject(sink.toString()).getJSONObject("data");
    assertEquals(record.requestBody, detail.getString("requestBody"));
    assertEquals(record.upstreamRequestBody, detail.getString("upstreamRequestBody"));
    assertEquals(record.responseBody, detail.getString("responseBody"));
    assertEquals(record.upstreamResponseBody, detail.getString("upstreamResponseBody"));
  }

  @Test public void missingFirstChunkCannotSilentlyHideAStoredBody() throws Exception {
    byte[] random = new byte[150000];
    new java.util.Random(42).nextBytes(random);
    record.requestBody = record.upstreamRequestBody = java.util.Base64.getEncoder().encodeToString(random);
    storage.record(record);
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement()) {
      assertEquals(1, sql.executeUpdate("DELETE FROM request_body_chunks WHERE seq=0"));
    }
    try { storage.detail(record.id); fail("Missing first chunk was ignored"); }
    catch (IllegalStateException expected) { assertTrue(expected.getCause() instanceof java.io.IOException); }
  }

  @Test public void lateCancellationRetainsTextForErrorLog() {
    capture("upstreamResponseBody", text, 8192);
    record.status = 499;
    capture("responseBody", text, 4096);
    storage.record(record);
    assertEquals(text, record.upstreamResponseBody);
    assertSame(record.upstreamResponseBody, record.responseBody);
    assertEquals(text, storage.detail(record.id).responseBody);
  }

  @Test public void lateCancellationPreservesSameLengthRewritesInErrorAndStorage() throws Exception {
    capture("upstreamResponseBody", text + "a", 8192);
    capture("responseBody", text + "b", 8192);
    record.status = 499;
    storage.record(record);
    var error = new StringWriter();
    RequestBodies.writeError(record, error);
    var logged = JSON.parseObject(error.toString());
    var saved = storage.detail(record.id);
    assertEquals(text + "a", logged.getString("upstreamResponseBody"));
    assertEquals(text + "b", logged.getString("responseBody"));
    assertEquals(text + "a", saved.upstreamResponseBody);
    assertEquals(text + "b", saved.responseBody);
  }

  @Test public void smallOrUnpairedStreamRemainsReadable() {
    capture("upstreamResponseBody", "a".repeat(65535), 8192);
    capture("responseBody", "b".repeat(65536), 8192);
    assertNotNull(record.upstreamResponseBody);
    storage.record(record);
    RequestRecord loaded = storage.detail(record.id);
    assertEquals("a".repeat(65535), loaded.upstreamResponseBody);
    assertEquals("b".repeat(65536), loaded.responseBody);
  }

  @Test public void largeWebSocketEventSharesPayloadUntilStorageAndForksOnRewrite() throws Exception {
    byte[] payload = text.getBytes(UTF_8);
    try (var capture = new ProxyWebSocketService.EventCapture()) {
      capture.write(payload, payload);
      capture.write("original".getBytes(UTF_8), "rewritten".getBytes(UTF_8));
      capture.finish(record);
    }
    var sink = new java.io.ByteArrayOutputStream() {
      boolean shared;
      @Override public void write(byte[] bytes, int offset, int length) {
        if (bytes == payload) shared = true;
        super.write(bytes, offset, length);
      }
    };
    record.bufferedResponses().get("responseBody").writeTo(sink);
    assertTrue(sink.shared);
    String prefix = "data: " + text + "\n\ndata: ";
    assertEquals(prefix + "rewritten\n\n", sink.toString(UTF_8));
    storage.record(record);
    RequestRecord loaded = storage.detail(record.id);
    assertEquals(prefix + "original\n\n", loaded.upstreamResponseBody);
    assertEquals(prefix + "rewritten\n\n", loaded.responseBody);
  }

  @Test public void rolledBackSharedCaptureCanBeSavedAgain() throws Exception {
    String value = "中".repeat(22000);
    record.requestBody = "a".repeat(BodyCapture.INLINE);
    record.upstreamRequestBody = "中".repeat(BodyCapture.INLINE / 3 + 1);
    try (var capture = new BodyCapture(BodyCapture.INLINE)) {
      capture.write(value.getBytes(UTF_8));
      capture.finish(record, "responseBody", "upstreamResponseBody");
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER fail BEFORE INSERT ON request_body_chunks BEGIN SELECT RAISE(ABORT,'full'); END");
      try { storage.record(record); fail(); } catch (IllegalStateException expected) { assertNotNull(expected.getCause()); }
      assertNull(storage.detail(record.id));
      sql.execute("DROP TRIGGER fail");
    }
    storage.record(record);
    RequestRecord saved = storage.detail(record.id);
    assertEquals(value, saved.responseBody);
    assertSame(saved.responseBody, saved.upstreamResponseBody);
    assertEquals(record.requestBody, saved.requestBody);
    assertEquals(record.upstreamRequestBody, saved.upstreamRequestBody);
  }

  @Test public void retentionRemovesOldChunksAndQueueEntriesAfterCommit() throws Exception {
    record.requestBody = record.upstreamRequestBody = text;
    storage.record(record);
    assertEquals(text, storage.detail(record.id).requestBody);
    RequestRecord current = record.copy();
    current.id = "current";
    current.timestamp = System.currentTimeMillis();
    storage.record(current, 1, null);
    assertNull(storage.detail(record.id));
    assertEquals(text, storage.detail(current.id).requestBody);
    assertEquals(1, storage.queuedUsage(2).size());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement();
        var rows = sql.executeQuery("SELECT request_id FROM request_body_chunks UNION SELECT id FROM usage_queue")) {
      assertTrue(rows.next());
      assertEquals(current.id, rows.getString(1));
      assertFalse(rows.next());
    }
  }

  @Test public void failedRetentionDoesNotRollBackCurrentRequestOrChunks() throws Exception {
    storage.record(record);
    RequestRecord current = record.copy();
    current.id = "current";
    current.timestamp = System.currentTimeMillis();
    current.requestBody = current.upstreamRequestBody = text;
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER fail BEFORE DELETE ON requests BEGIN SELECT RAISE(ABORT,'busy'); END");
      try { storage.record(current, 1, null); fail(); } catch (IllegalStateException expected) {
        assertEquals("Cannot prune usage", expected.getMessage());
      }
      assertNotNull(storage.detail(record.id));
      assertEquals(text, storage.detail(current.id).upstreamRequestBody);
      sql.execute("DROP TRIGGER fail");
    }
    storage.prune(1);
    assertNull(storage.detail(record.id));
    assertEquals(text, storage.detail(current.id).requestBody);
  }

  @Test public void packedRequestsReleaseTextAndReplaceOnlyRetriedPayload() throws Exception {
    String original = "x".repeat(8191) + "🙂中".repeat(300000);
    record.requestBody = original;
    RequestBodies.stage(record, new String[]{original});
    assertNull(record.requestBody);
    assertNull(record.upstreamRequestBody);
    assertFalse(JsonUtils.toJson(record).contains("packedRequests"));
    byte[][] first = record.packedRequests().get("requestBody");
    assertNotNull(first);
    assertSame(first, record.packedRequests().get("upstreamRequestBody"));
    // Split the surrogate pair between independently queued parts.
    RequestBodies.stage(record, new String[]{"[\"", original.substring(0, 8192), original.substring(8192), "\"]"});
    assertSame(first, record.packedRequests().get("requestBody"));
    assertNotSame(first, record.packedRequests().get("upstreamRequestBody"));
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot().toPath().resolve("proxy.db"));
        var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER fail BEFORE INSERT ON request_body_chunks BEGIN SELECT RAISE(ABORT,'full'); END");
      try { storage.record(record); fail(); } catch (IllegalStateException expected) { assertNotNull(expected.getCause()); }
      assertNull(storage.detail(record.id));
      sql.execute("DROP TRIGGER fail");
    }
    storage.record(record);
    var loaded = storage.detail(record.id);
    assertEquals(original, loaded.requestBody);
    assertEquals("[\"" + original + "\"]", loaded.upstreamRequestBody);
    assertNull(record.requestBody);
    assertNull(record.upstreamRequestBody);
  }

  @Test public void cancelledAfterSendingStreamsErrorTextAndDoesNotKeepPriorAttempt() throws Exception {
    byte[] data = new byte[1024 * 1024];
    new java.util.Random(37).nextBytes(data);
    String input = java.util.Base64.getEncoder().encodeToString(data);
    record.requestBody = input;
    RequestBodies.stage(record, new String[]{input, "!"});
    byte[][] chunks = record.packedRequests().get("requestBody");
    assertTrue(chunks.length > 1);
    for (byte[] chunk : chunks) assertTrue(chunk.length <= 65536);
    RequestBodies.stage(record, new String[]{"retry"});
    record.status = 499;
    storage.record(record);
    assertNull(record.requestBody);
    assertEquals("retry", record.upstreamRequestBody);
    var error = new StringWriter();
    RequestBodies.writeError(record, error);
    assertEquals(input, JSON.parseObject(error.toString()).getString("requestBody"));
    assertEquals("retry", JSON.parseObject(error.toString()).getString("upstreamRequestBody"));
    var loaded = storage.detail(record.id);
    assertEquals(input, loaded.requestBody);
    assertEquals("retry", loaded.upstreamRequestBody);
  }

  @Test public void pendingCaptureFinishesBeforeRetryOrRejectedHandshakeIsStored() {
    String first = "a".repeat(1048576);
    record.requestBody = first;
    try (var capture = new ProxyWebSocketService.EventCapture()) {
      capture.prepared(record, new String[]{first});
      capture.pack(record);
      capture.prepared(record, new String[]{"attempt2", first});
      capture.pack(record);
      capture.prepared(record, new String[]{"rejected", first});
      capture.finish(record);
    }
    storage.record(record);
    var saved = storage.detail(record.id);
    assertEquals(first, saved.requestBody);
    assertEquals("rejected" + first, saved.upstreamRequestBody);
  }

  @Test public void byteCapturePreservesEscapesAndOnlySharesIdenticalPayloads() throws Exception {
    String text = "{\"input\":\"" + "x".repeat(BodyCapture.INLINE) + "\\n\\u4e2d\"}";
    byte[] bytes = text.getBytes(UTF_8);
    assertTrue(RequestImageService.plainUtf8(bytes));
    RequestBodies.stage(record, new String[]{text.substring(0, 30), text.substring(30)}, bytes);
    assertNotNull(record.packedRequests().get("requestBody"));
    assertSame(record.packedRequests().get("requestBody"), record.packedRequests().get("upstreamRequestBody"));
    try (var capture = new ProxyWebSocketService.EventCapture()) {
      capture.incoming = bytes;
      capture.prepared(record, new String[]{text, " "});
      capture.pack(record);
      capture.pack(record);
      assertNull(capture.incoming);
      capture.finish(record);
    }
    assertNotSame(record.packedRequests().get("requestBody"), record.packedRequests().get("upstreamRequestBody"));
    storage.record(record);
    var saved = storage.detail(record.id);
    assertEquals(text, saved.requestBody);
    assertEquals(text + " ", saved.upstreamRequestBody);
  }

  @Test public void rejectionBeforePreparingUpstreamRetainsRawInput() throws Exception {
    String text = "a".repeat(BodyCapture.INLINE + 1);
    try (var capture = new ProxyWebSocketService.EventCapture()) {
      capture.incoming = text.getBytes(UTF_8);
      capture.finish(record);
    }
    var error = new StringWriter();
    RequestBodies.writeError(record, error);
    assertEquals(text, JSON.parseObject(error.toString()).getString("requestBody"));
    assertNull(record.upstreamRequestBody);
  }

  @Test public void byteCaptureSharesOnlyMatchingUnicodeAcrossSplitSurrogates() {
    String prefix = "{\"input\":\"" + "x".repeat(8181);
    String value = prefix + "🙂中\\n\\\"".repeat(160000) + "\",\"模型\":123}";
    byte[] bytes = value.getBytes(UTF_8);
    assertTrue(RequestImageService.plainUtf8(bytes));
    assertEquals(ProxyJson.parse(value), ProxyJson.parseBytes(bytes));
    String left = value.substring(0, prefix.length() + 1);
    String right = value.substring(left.length());
    RequestBodies.stage(record, new String[]{left, "", right}, bytes);
    assertSame(record.packedRequests().get("requestBody"), record.packedRequests().get("upstreamRequestBody"));
    RequestBodies.stage(record, new String[]{left, right.replace('中', '文')}, bytes);
    assertNotSame(record.packedRequests().get("requestBody"), record.packedRequests().get("upstreamRequestBody"));
    storage.record(record);
    var saved = storage.detail(record.id);
    assertEquals(value, saved.requestBody);
    assertEquals(value.replace('中', '文'), saved.upstreamRequestBody);
  }

  @Test public void byteCaptureDefersMalformedUtf8AndMediaToTheTextPath() {
    for (String marker : new String[]{";base64,", "\"base64\"", "\"file_data\"", "\"input_audio\"",
        "\"input_video\"", "\"inlineData\"", "\"inline_data\""}) {
      assertFalse(RequestImageService.plainUtf8(("中🙂" + marker).getBytes(UTF_8)));
    }
    assertTrue(RequestImageService.plainUtf8("\"input\";base64".getBytes(UTF_8)));
    byte[] invalid = ("🙂".repeat(5000) + "中").getBytes(UTF_8);
    assertFalse(RequestImageService.plainUtf8(java.util.Arrays.copyOf(invalid, invalid.length - 1)));
    invalid[1] = 0;
    assertFalse(RequestImageService.plainUtf8(invalid));
  }

  @Test public void stagingLeavesMediaForPreviewAndSmallTextInline() {
    assertTrue(RequestImageService.mayContainMedia(new String[]{"data:audio/wav;b", "ase", "64,xx"}));
    String media = "{\"file_data\":\"" + "x".repeat(BodyCapture.INLINE) + "\"}";
    record.requestBody = "hello";
    RequestBodies.stage(record, new String[]{media});
    assertTrue(record.packedRequests().isEmpty());
    assertSame(media, record.upstreamRequestBody);
    storage.record(record);
    assertEquals("hello", storage.detail(record.id).requestBody);
    assertTrue(storage.detail(record.id).upstreamRequestBody.contains(RequestImageService.OMITTED));
    var raw = new StringWriter();
    storage.detail(record.id, () -> raw);
    assertEquals(media, JSON.parseObject(raw.toString()).getJSONObject("data").getString("upstreamRequestBody"));
  }
}
