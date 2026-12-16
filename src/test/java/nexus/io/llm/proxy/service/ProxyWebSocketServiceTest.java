package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import java.sql.DriverManager;
import java.util.Random;
import com.alibaba.fastjson2.JSON;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ProxyWebSocketServiceTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();

  @Test public void parsedEventsAccumulateUsageWithoutCapturedText() {
    ProtocolFormatService format = new ProtocolFormatService();
    RequestRecord record = new RequestRecord();
    format.usageEvent(record, ProxyJson.parse("""
        {"type":"response.created","response":{"model":"actual","usage":{"input_tokens":12}}}
        """));
    format.usageEvent(record, ProxyJson.parse("""
        {"type":"response.completed","response":{"usage":{"input_tokens":10,"output_tokens":8,
          "input_tokens_details":{"cached_tokens":4},"output_tokens_details":{"reasoning_tokens":3}}}}
        """));
    assertEquals("actual", record.responseModel);
    assertEquals(12, record.inputTokens);
    assertEquals(8, record.outputTokens);
    assertEquals(4, record.cachedTokens);
    assertEquals(3, record.reasoningTokens);
    assertNull(record.responseBody);
  }

  @Test public void inlineRecordRemainsJsonTextWithOriginalTypes() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    var root = folder.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement();
        StorageService storage = new StorageService()) {
      RequestRecord record = new RequestRecord();
      record.id = "inline";
      record.timestamp = 1800000000123L;
      record.session_id = "session";
      record.thread_id = "thread";
      record.requestHeaders.set("custom", java.util.List.of("一", "two"));
      record.requestBody = "中文🙂\t\r\n\0\u001f\\\"";
      try (var capture = new BodyCapture(4)) {
        capture.write('a');
        capture.writeFrame(new byte[]{'b'}, new byte[]{'c'}, new byte[]{'d'});
        capture.finish(record, "responseBody");
      }
      storage.record(record);
      try (var row = sql.executeQuery("SELECT typeof(body),json_type(body,'$.timestamp'),body FROM requests")) {
        assertTrue(row.next());
        assertEquals("text", row.getString(1));
        assertEquals("text", row.getString(2));
        assertEquals(JSON.parseObject(JsonUtils.toJson(record)), JSON.parseObject(row.getString(3)));
      }
      assertEquals("abcd", storage.detail(record.id).responseBody);
    } finally { EnvUtils.set("proxy.data-dir", previous); }
  }

  @Test public void sharesOnlyEqualBodiesAndReadsExistingInlineRows() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    var root = folder.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement();
        StorageService storage = new StorageService()) {
      RequestRecord record = new RequestRecord();
      record.id = "shared";
      record.requestBody = "r".repeat(65536);
      record.upstreamRequestBody = new String(record.requestBody);
      record.responseBody = "中文🙂\r\n\t\\\"".repeat(10000);
      record.upstreamResponseBody = new String(record.responseBody);
      storage.record(record);
      try (var row = sql.executeQuery("SELECT body FROM requests")) {
        assertTrue(row.next());
        assertTrue(row.getString(1).length() < 4096);
      }
      try (var rows = sql.executeQuery("SELECT fields FROM request_body_chunks WHERE seq=0 ORDER BY fields")) {
        assertTrue(rows.next());
        assertEquals("requestBody,upstreamRequestBody", rows.getString(1));
        assertTrue(rows.next());
        assertEquals("responseBody,upstreamResponseBody", rows.getString(1));
        assertFalse(rows.next());
      }
      var loaded = new StorageService().detail(record.id);
      assertEquals(record.responseBody, loaded.responseBody);
      assertSame(loaded.responseBody, loaded.upstreamResponseBody);
      assertSame(loaded.requestBody, loaded.upstreamRequestBody);
      var json = new java.io.StringWriter();
      storage.detail(record.id, () -> json);
      assertEquals(JSON.parseObject(JsonUtils.toJson(record)), JSON.parseObject(json.toString()).getJSONObject("data"));

      record.id = "distinct";
      record.requestBody = record.upstreamRequestBody = "r".repeat(65535);
      record.upstreamResponseBody += "!";
      storage.record(record);
      var inline = storage.detail(record.id, () -> { throw new AssertionError("Expected inline bodies"); });
      assertEquals(record.requestBody, inline.upstreamRequestBody);
      assertEquals(record.responseBody, inline.responseBody);
      assertEquals(record.upstreamResponseBody, inline.upstreamResponseBody);
      sql.executeUpdate("UPDATE requests SET body=json_set(body,'$.upstreamResponseBody',json_extract(body,'$.responseBody')) WHERE id='distinct'");
      assertEquals(record.responseBody, storage.detail(record.id).upstreamResponseBody);
    } finally { EnvUtils.set("proxy.data-dir", previous); }
  }

  @Test public void mediumRequestsJoinExistingChunkTransactionWithoutMergingDistinctBodies() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    var root = folder.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement();
        StorageService storage = new StorageService()) {
      RequestRecord record = new RequestRecord();
      record.responseBody = record.upstreamResponseBody = "r".repeat(65536);
      for (int size : new int[]{32767, 32768, 65535}) {
        record.id = "medium" + size;
        record.requestBody = "a".repeat(size - 3) + "中🙂";
        record.upstreamRequestBody = "b".repeat(size);
        storage.record(record);
        try (var row = sql.executeQuery("SELECT count(*) FROM request_body_chunks WHERE request_id='" + record.id + "' AND seq=0")) {
          assertTrue(row.next());
          assertEquals(size < 32768 ? 1 : 3, row.getInt(1));
        }
        var restored = storage.detail(record.id);
        assertEquals(record.requestBody, restored.requestBody);
        assertEquals(record.upstreamRequestBody, restored.upstreamRequestBody);
        assertEquals(record.responseBody, restored.responseBody);
        assertEquals(record.upstreamResponseBody, restored.upstreamResponseBody);
      }
    } finally { EnvUtils.set("proxy.data-dir", previous); }
  }

  @Test public void adaptedErrorForksEvenAfterSpillAndDeletesWithRequest() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    var root = folder.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement();
        StorageService storage = new StorageService()) {
      RequestRecord record = new RequestRecord();
      record.id = "large";
      byte[] random = new byte[900000];
      new Random(42).nextBytes(random);
      String text = "中文🙂\t\r\n\0\u001f\\\"" + java.util.Base64.getEncoder().encodeToString(random);
      record.requestBody = record.upstreamRequestBody = text;
      String error = "{\"error\":{\"type\":\"server_error\",\"message\":\"Model x isn't included in OpenCode Go.\"}}";
      byte[] first = text.getBytes(UTF_8);
      byte[] raw = error.getBytes(UTF_8);
      byte[] adapted = OpenCodeGoService.modelError(ProxyJson.parse(error), raw, "x");
      try (var capture = new ProxyWebSocketService.EventCapture()) {
        capture.write(first, first);
        capture.write(raw, adapted);
        capture.finish(record);
      }
      storage.record(record);
      assertTrue(record.captures().values().stream().noneMatch(java.nio.channels.FileChannel::isOpen));
      var loaded = new StorageService().detail(record.id);
      assertEquals(text, loaded.requestBody);
      assertSame(loaded.requestBody, loaded.upstreamRequestBody);
      String prefix = "data: " + text + "\n\ndata: ";
      assertEquals(prefix + error + "\n\n", loaded.upstreamResponseBody);
      assertEquals(prefix + new String(adapted, UTF_8) + "\n\n", loaded.responseBody);
      assertTrue(loaded.responseBody.contains("model_not_found"));
      assertFalse(loaded.responseTruncated);
      var json = new java.io.StringWriter();
      storage.detail(record.id, () -> json);
      var rawDetail = JSON.parseObject(json.toString()).getJSONObject("data");
      assertEquals(text, rawDetail.getString("requestBody"));
      assertEquals(text, rawDetail.getString("upstreamRequestBody"));
      assertEquals(loaded.responseBody, rawDetail.getString("responseBody"));
      assertEquals(loaded.upstreamResponseBody, rawDetail.getString("upstreamResponseBody"));
      assertNull(storage.detail("missing", () -> { throw new AssertionError(); }));
      assertNull(storage.queuedUsage(1).getFirst().responseBody);
      sql.executeUpdate("DELETE FROM requests");
      assertFalse(sql.executeQuery("SELECT 1 FROM request_body_chunks").next());
      RequestRecord bad = new RequestRecord();
      bad.id = "rollback";
      bad.requestBody = text;
      for (String table : new String[] { "request_body_chunks", "requests" }) {
        sql.execute("CREATE TRIGGER fail BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(ABORT,'full'); END");
        try { storage.record(bad); fail(); } catch (IllegalStateException expected) { assertNotNull(expected.getCause()); }
        assertNull(storage.detail(bad.id));
        assertTrue(storage.queuedUsage(1).isEmpty());
        assertFalse(sql.executeQuery("SELECT 1 FROM request_body_chunks").next());
        sql.execute("DROP TRIGGER fail");
      }
    } finally { EnvUtils.set("proxy.data-dir", previous); }
  }
}
