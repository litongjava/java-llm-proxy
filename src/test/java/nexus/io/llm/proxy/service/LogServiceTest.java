package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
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

  @Test public void unwritablePathDoesNotThrow() throws Exception {
    EnvUtils.set("proxy.logs-dir", temporary.newFile().toString());
    logs.recordError(record);
  }
}
