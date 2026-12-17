package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.json.JsonUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LogServiceTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private final String oldData = EnvUtils.get("proxy.data-dir");
  private final String oldLogs = EnvUtils.get("proxy.logs-dir");
  private final LogService logs = new LogService();
  private final RequestRecord record = new RequestRecord();
  private Path root;

  @Before public void setup() {
    root = temporary.getRoot().toPath();
    EnvUtils.set("proxy.data-dir", root.toString());
    EnvUtils.set("proxy.logs-dir", null);
    record.id = "123456";
    record.status = 429;
  }

  @After public void restore() {
    EnvUtils.set("proxy.data-dir", oldData);
    EnvUtils.set("proxy.logs-dir", oldLogs);
  }

  @Test public void defaultsToDataDirectory() throws Exception {
    logs.recordError(record);
    assertTrue(Files.isRegularFile(root.resolve("logs/error-123456.log")));
    assertTrue(logs.error("error-123456.log").contains("429"));
  }

  @Test public void respectsExplicitDirectory() {
    EnvUtils.set("proxy.logs-dir", root.resolve("custom").toString());
    logs.recordError(record);
    assertTrue(Files.isRegularFile(root.resolve("custom/error-123456.log")));
  }

  @Test public void inlineErrorStreamsAllFourBodiesWithoutBuildingTheWholeLog() throws Exception {
    String text = "😀中文\n\t\"\\".repeat(32000);
    record.requestBody = "in:" + text;
    record.upstreamRequestBody = "out:" + text;
    record.upstreamResponseBody = "reply:" + text;
    record.responseBody = "delivered:" + text;
    var out = new StringWriter() {
      @Override public void write(String value) {
        assertTrue(value.length() <= 8192);
        super.write(value);
      }
      @Override public void write(char[] chars, int off, int len) {
        assertTrue(len <= 8192);
        super.write(chars, off, len);
      }
    };
    RequestBodies.writeError(record, out);
    assertEquals(JsonUtils.toJson(record), out.toString());
  }

  @Test public void errorLogStreamsPackedFieldsWithoutChangingTheRecord() throws Exception {
    String original = "x".repeat(8191) + "🙂中\r\n\t\"\\".repeat(120000);
    record.requestBody = original;
    RequestBodies.stage(record, new String[]{"[", original, "]"});
    logs.recordError(record);
    var saved = com.alibaba.fastjson2.JSON.parseObject(logs.error("error-123456.log"));
    assertEquals(original, saved.getString("requestBody"));
    assertEquals("[" + original + "]", saved.getString("upstreamRequestBody"));
    assertNull(record.requestBody);
    assertNull(record.upstreamRequestBody);
  }

  @Test public void cancelledResponseStreamsBothSpilledFieldsBeforeClosingSharedFile() throws Exception {
    record.status = 499;
    record.timestamp = System.currentTimeMillis();
    String text = "x".repeat(8191) + "🙂中\r\n\t\"\\".repeat(3000);
    try (var capture = new BodyCapture(1024)) {
      capture.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      capture.finish(record, "responseBody", "upstreamResponseBody");
    }
    var file = record.captures().get("responseBody");
    assertSame(file, record.captures().get("upstreamResponseBody"));
    try (var storage = new StorageService()) {
      storage.record(record, 1, logs);
      assertFalse(file.isOpen());
      assertNull(record.responseBody);
      assertEquals(text, storage.detail(record.id).responseBody);
    }
    var saved = com.alibaba.fastjson2.JSON.parseObject(logs.error("error-123456.log"));
    assertEquals(text, saved.getString("responseBody"));
    assertEquals(text, saved.getString("upstreamResponseBody"));
  }

  @Test public void retentionFailureLeavesCommittedErrorAndLog() throws Exception {
    try (var storage = new StorageService();
        var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db"));
        var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER fail BEFORE DELETE ON requests BEGIN SELECT RAISE(ABORT,'busy'); END");
      record.timestamp = 1;
      try { storage.record(record, 1, logs); fail(); } catch (IllegalStateException expected) {
        assertEquals("Cannot prune usage", expected.getMessage());
      }
      assertEquals(429, storage.detail(record.id).status);
      assertTrue(logs.error("error-123456.log").contains("429"));
    }
  }

  @Test public void unwritablePathDoesNotThrow() throws Exception {
    EnvUtils.set("proxy.logs-dir", temporary.newFile().toString());
    logs.recordError(record);
  }
}
