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

  @After public void restoreDirectory() { EnvUtils.set("proxy.data-dir", previous); }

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

  @Test public void lateCancellationRetainsTextForErrorLog() {
    capture("upstreamResponseBody", text, 8192);
    record.status = 499;
    capture("responseBody", text, 8192);
    storage.record(record);
    assertEquals(text, record.upstreamResponseBody);
    assertEquals(text, record.responseBody);
    assertEquals(text, storage.detail(record.id).responseBody);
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

  @Test public void rolledBackSharedCaptureCanBeSavedAgain() throws Exception {
    String value = "中".repeat(22000);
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
  }
}
