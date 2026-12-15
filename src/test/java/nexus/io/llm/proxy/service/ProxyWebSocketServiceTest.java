package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import java.sql.DriverManager;
import java.util.Random;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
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

  @Test public void adaptedErrorForksEvenAfterSpillAndDeletesWithRequest() throws Exception {
    String previous = EnvUtils.get("proxy.data-dir");
    var root = folder.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db")); var sql = db.createStatement()) {
      StorageService storage = new StorageService();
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
      var rawDetail = com.alibaba.fastjson2.JSON.parseObject(json.toString()).getJSONObject("data");
      assertEquals(text, rawDetail.getString("requestBody"));
      assertEquals(text, rawDetail.getString("upstreamRequestBody"));
      assertEquals(loaded.responseBody, rawDetail.getString("responseBody"));
      assertEquals(loaded.upstreamResponseBody, rawDetail.getString("upstreamResponseBody"));
      assertNull(storage.detail("missing", () -> { throw new AssertionError(); }));
      assertNull(storage.queuedUsage(1).getFirst().responseBody);
      sql.executeUpdate("DELETE FROM requests");
      assertFalse(sql.executeQuery("SELECT 1 FROM request_body_chunks").next());
      sql.execute("CREATE TRIGGER fail BEFORE INSERT ON request_body_chunks BEGIN SELECT RAISE(ABORT,'full'); END");
      RequestRecord bad = new RequestRecord();
      bad.id = "rollback";
      bad.requestBody = text;
      try { storage.record(bad); fail(); } catch (IllegalStateException expected) { assertNotNull(expected.getCause()); }
      assertNull(storage.detail(bad.id));
      assertTrue(storage.queuedUsage(1).isEmpty());
    } finally { EnvUtils.set("proxy.data-dir", previous); }
  }
}
