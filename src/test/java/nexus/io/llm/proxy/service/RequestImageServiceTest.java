package nexus.io.llm.proxy.service;

import com.alibaba.fastjson2.JSON;
import java.nio.file.*;
import java.util.*;
import nexus.io.llm.proxy.model.RequestRecord;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class RequestImageServiceTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();

  @Test public void omitsMediaBeforeTruncatingBothCapturesIncludingNestedToolHistory() {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    String payload = "QUJD".repeat(1100000);
    for (String part : List.of(
        "{\"type\":\"input_file\",\"filename\":\"a.pdf\",\"file_data\":\"data:application/pdf;base64,BYTES\"}",
        "{\"type\":\"file\",\"file\":{\"filename\":\"a.pdf\",\"file_data\":\"BYTES\"}}",
        "{\"type\":\"input_audio\",\"audio_url\":\"data:audio/wav;base64,BYTES\"}",
        "{\"type\":\"input_audio\",\"input_audio\":{\"data\":\"BYTES\",\"format\":\"mp3\"}}",
        "{\"type\":\"video_url\",\"video_url\":{\"url\":\"data:video/mp4;base64,BYTES\"}}",
        "{\"type\":\"document\",\"source\":{\"type\":\"base64\",\"media_type\":\"application/pdf\",\"data\":\"BYTES\"}}",
        "{\"inline_data\":{\"mime_type\":\"video/webm\",\"data\":\"BYTES\"}}",
        "{\"inlineData\":{\"mimeType\":\"audio/mpeg\",\"data\":\"BYTES\"}}")) {
      String original = "{\"input\":[{\"type\":\"function_call_output\",\"output\":[" + part.replace("BYTES", payload)
          + ",{\"type\":\"input_text\",\"text\":\"still here\"}]}],\"metadata\":{\"data\":\"not media\"}}";
      String stored = service.externalize(original);
      assertTrue(stored.length() < 400);
      assertEquals(stored, service.externalize(stored));
      assertTrue(stored.contains("not media"));
      RequestRecord record = new RequestRecord();
      record.requestBody = stored;
      String prompt = new ProtocolFormatService().format(record).getPrompt();
      assertTrue(prompt, prompt.contains("4400000 base64 chars]"));
      assertTrue(prompt, prompt.contains("still here"));
    }
  }

  @Test public void imageWriteFailureDoesNotRestoreMediaBytes() throws Exception {
    Path root = temporary.getRoot().toPath();
    Files.writeString(root.resolve("request-images"), "not a directory");
    String captured = new RequestImageService(root).externalize("""
        {"image_url":"data:image/png;base64,QUJD","audio_url":"data:audio/wav;base64,YWJj"}
        """);
    assertFalse(captured.contains("YWJj"));
    assertTrue(captured.contains("audio/wav, 4 base64 chars"));
  }

  @Test public void storesCommonProtocolsOnceAndFormatsRelativeImages() throws Exception {
    Path root = temporary.getRoot().toPath();
    RequestImageService service = new RequestImageService(root);
    String[] blocks = {
        "{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,aGVsbG8=\"}}",
        "{\"type\":\"input_image\",\"image_url\":\"data:image/png;base64,aGVsbG8=\"}",
        "{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\"aGVsbG8=\"}}",
        "{\"inlineData\":{\"mimeType\":\"image/png\",\"data\":\"aGVsbG8=\"}}",
        "{\"inline_data\":{\"mime_type\":\"image/png\",\"data\":\"aGVsbG8=\"}}"
    };
    String expected = "request-images/2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824.png";
    for (String block : blocks) {
      String original = "{\"input\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"keep me\"}," + block + "]}]}";
      String stored = service.externalize(original);
      assertTrue(stored.contains(expected));
      assertFalse(stored.contains("aGVsbG8="));
      assertTrue(original.contains("aGVsbG8="));
      assertEquals(stored, service.externalize(stored));
      RequestRecord record = new RequestRecord();
      record.requestBody = stored; record.path = "/v1/responses"; record.protocol = "responses";
      String prompt = new ProtocolFormatService().format(record).getPrompt();
      assertTrue(prompt.contains("keep me"));
      assertTrue(prompt.contains("![Image](<" + expected + ">)"));
    }
    assertArrayEquals("hello".getBytes(), service.read(expected));
    try (var files = Files.list(root.resolve("request-images"))) { assertEquals(1L, files.count()); }
  }

  @Test public void extractsBeforeCaptureLimitAndPreservesOtherFields() {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    byte[] image = new byte[5 * 1024 * 1024];
    Arrays.fill(image, (byte) 42);
    String original = JSON.toJSONString(Map.of("image_url", "data:image/png;base64," + Base64.getEncoder().encodeToString(image), "tail", "still here"));
    String stored = service.externalize(original);
    assertTrue(stored.length() < 200);
    assertTrue(stored.contains("still here"));
    assertEquals(stored, Utf8Capture.prefix(stored, 4194304));
  }

  @Test public void imageDecodingPreservesWhitespacePaddingAndBlockBoundaries() throws Exception {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    for (int size = 49150; size <= 49155; size++) {
      byte[] bytes = new byte[size];
      new Random(size).nextBytes(bytes);
      String encoded = Base64.getEncoder().encodeToString(bytes);
      String spaced = encoded.substring(0, 65535) + " \t\r\n\f\u000b" + encoded.substring(65535) + "\n";
      String path = null;
      for (String data : List.of(spaced, encoded.replace("=", ""), encoded)) {
        String body = JSON.toJSONString(Map.of("url", "data:image/jpeg;base64," + data));
        String stored = JSON.parseObject(service.externalize(body)).getString("url");
        assertArrayEquals(bytes, service.read(stored));
        if (path != null) assertEquals(path, stored);
        path = stored;
      }
    }
    try (var files = Files.list(temporary.getRoot().toPath().resolve("request-images"))) { assertEquals(6, files.count()); }
  }

  @Test public void rejectsMalformedImageEvenAfterACompleteBlock() {
    Path root = temporary.getRoot().toPath();
    RequestImageService service = new RequestImageService(root);
    String block = "QUJD".repeat(16383);
    for (String data : List.of("", " \t", block + "QQ== \nQUJD", block + "QUI=Q", block + "QUJDQ",
        block + "QUJD==", block + "QQ=", block + "QUJ\u0144", block + "QUJ\u00a0D")) {
      String body = JSON.toJSONString(Map.of("url", "data:image/png;base64," + data));
      assertEquals(body, service.externalize(body));
    }
    assertFalse(Files.exists(root.resolve("request-images")));
  }

  @Test public void invalidOrUnsupportedInputsRemainUnchanged() throws Exception {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    for (String body : List.of("{broken", "{\"url\":\"https://example.com/image.png\"}",
        "{\"url\":\"data:image/png;base64,???\"}", "{\"url\":\"data:image/svg+xml;base64,aGVsbG8=\"}")) {
      assertEquals(body, service.externalize(body));
    }
    assertFalse(RequestImageService.isImagePath("request-images/../../config.yaml"));
    assertFalse(RequestImageService.isImagePath("/etc/passwd"));
    assertFalse(RequestImageService.isImagePath("request-images/" + "a".repeat(64) + ".svg"));
    try { service.read("../config.yaml"); fail("Traversal accepted"); }
    catch (IllegalArgumentException expected) { }
    try { service.read("request-images/" + "a".repeat(64) + ".png"); fail("Missing image accepted"); }
    catch (NoSuchFileException expected) { }
  }

  @Test public void diskFailurePreservesOriginalBody() throws Exception {
    Path root = temporary.getRoot().toPath();
    Files.writeString(root.resolve("request-images"), "not a directory");
    String body = "{\"url\":\"data:image/png;base64,aGVsbG8=\"}";
    assertEquals(body, new RequestImageService(root).externalize(body));
  }

  @Test public void persistsRelativePathsInSqliteAndKeepsUsageSummarySmall() throws Exception {
    String previous = nexus.io.tio.utils.environment.EnvUtils.get("proxy.data-dir");
    Path root = temporary.getRoot().toPath();
    try {
      nexus.io.tio.utils.environment.EnvUtils.set("proxy.data-dir", root.toString());
      StorageService storage = new StorageService();
      RequestRecord record = new RequestRecord();
      record.id = "image-persistence"; record.path = "/v1/responses";
      record.requestBody = "{\"image_url\":\"data:image/png;base64,aGVsbG8=\"}";
      record.upstreamRequestBody = record.requestBody;
      storage.record(record);
      RequestRecord loaded = storage.detail(record.id);
      assertTrue(loaded.requestBody.contains("request-images/"));
      assertFalse(loaded.requestBody.contains("base64"));
      assertEquals(loaded.requestBody, loaded.upstreamRequestBody);
      var json = new java.io.StringWriter();
      storage.detail(record.id, () -> json);
      var original = JSON.parseObject(json.toString()).getJSONObject("data");
      assertEquals(record.requestBody, original.getString("requestBody"));
      assertEquals(record.upstreamRequestBody, original.getString("upstreamRequestBody"));
      assertNull(storage.queuedUsage(1).get(0).requestBody);
      try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + root.resolve("proxy.db"));
          var statement = connection.createStatement();
          var rows = statement.executeQuery("SELECT body FROM requests")) {
        assertTrue(rows.next());
        assertFalse(rows.getString(1).contains("aGVsbG8="));
      }
      try (var files = Files.list(root.resolve("request-images"))) { assertEquals(1L, files.count()); }
    } finally { nexus.io.tio.utils.environment.EnvUtils.set("proxy.data-dir", previous); }
  }
}
