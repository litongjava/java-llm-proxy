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

  @Test public void largeDataUrlsKeepTheirOwnRangesAndSurroundingJson() throws Exception {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    String a = "QUJD".repeat(32768), b = "ZGVm".repeat(16384) + "Zw==";
    String quoted = "嵌套 🙂 {\"url\":\"data:image/png;base64," + a + "\"}";
    String body = "{\"text\":" + JSON.toJSONString(quoted) + ",\"input\":[{\"image_url\" : \"data:image/png;base64," + a
        + "\"},{\"url\":\"data:image/png;base64," + b + "\"},{\"file_data\":\"data:application/pdf;base64," + b
        + "\"},{\"audio_url\":\"data:audio/wav;base64," + a + "\"}],\"tail\":\"保留\"}";
    String stored = service.externalize(body);
    var json = JSON.parseObject(stored);
    var input = json.getJSONArray("input");
    assertEquals(quoted, json.getString("text"));
    assertArrayEquals(Base64.getDecoder().decode(a), service.read(input.getJSONObject(0).getString("image_url")));
    assertArrayEquals(Base64.getDecoder().decode(b), service.read(input.getJSONObject(1).getString("url")));
    assertEquals("[media omitted: application/pdf, 65540 base64 chars]", input.getJSONObject(2).getString("file_data"));
    assertEquals("[media omitted: audio/wav, 131072 base64 chars]", input.getJSONObject(3).getString("audio_url"));
    assertEquals("保留", json.getString("tail"));
    assertEquals(stored, service.externalize(stored));
  }

  @Test public void longEscapedTextAndMediaPreserveCanonicalPreview() throws Exception {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    String text = "中文🙂\"\\\n\r\t\b\f\u0001 {\"file_data\":\"QUJD\"}".repeat(4000);
    for (char c = 0; c < 32; c++) text += c;
    String input = JSON.toJSONString(text), output = JSON.toJSONString("end\\".repeat(20000));
    String audio = "data:audio/wav;base64," + "QUJD".repeat(20000);
    String original = "{ \"input\" : " + input + ",\"items\":[{\"url\":\"" + audio
        + "\"},{\"text\":" + output + "}],\"file_data\":\"QUJD\",\"tail\":1}";
    var expected = JSON.parseObject(original);
    expected.getJSONArray("items").getJSONObject(0).put("url", "[media omitted: audio/wav, 80000 base64 chars]");
    expected.put("file_data", "[media omitted: file, 4 base64 chars]");
    String preview = service.externalize(original);
    assertEquals(JSON.toJSONString(expected), preview);
    assertEquals(preview, service.externalize(preview));
    assertEquals(text, JSON.parseObject(preview).getString("input"));
  }

  @Test public void longTextKeepsParserSemanticsForDuplicateKeysEscapesAndDataUrls() {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    String text = "abc".repeat(25000);
    String suffix = ",\"file_data\":\"QUJD\"}";
    for (String field : List.of("\"text\":\"" + text + "\",\"text\":\"later\"",
        "\"content\":\"" + text + "\\u4e2d\\/\\u000A\"", "\"input\":\"" + text + "\\\\\"",
        "\"prompt\":\"" + text + "\",\"copy\":{\"$ref\":\"$.prompt\"}")) {
      String original = "{" + field + suffix;
      var expected = JSON.parseObject(original);
      expected.put("file_data", "[media omitted: file, 4 base64 chars]");
      assertEquals(JSON.toJSONString(expected), service.externalize(original));
    }
    String url = "{\"text\":\"data:audio/wav;base64," + text + "\"}";
    assertEquals("{\"text\":\"[media omitted: audio/wav, 75000 base64 chars]\"}", service.externalize(url));
    String invalid = "{\"input\":\"" + text + "\\uZZZZ\"" + suffix;
    assertEquals("[media omitted: unparseable capture]", service.externalize(invalid));
  }

  @Test public void handlesRawMediaAfterSmallFieldsAndPreservesUnrelatedData() throws Exception {
    RequestImageService service = new RequestImageService(temporary.getRoot().toPath());
    String data = "QUJD".repeat(16384);
    String body = "{\"file_data\":\"QUJD\",\"inlineData\":{\"mimeType\":\"image/png\",\"data\":\"" + data
        + "\"},\"input_audio\":{\"data\":\"" + data + "\",\"format\":\"mp3\"},\"file\":{\"file_data\":\"" + data + "\"}}";
    var json = JSON.parseObject(service.externalize(body));
    assertEquals("[media omitted: file, 4 base64 chars]", json.getString("file_data"));
    assertArrayEquals(Base64.getDecoder().decode(data), service.read(json.getJSONObject("fileData").getString("fileUri")));
    assertEquals("[media omitted: audio/mpeg, 65536 base64 chars]", json.getJSONObject("input_audio").getString("data"));
    assertEquals("[media omitted: file, 65536 base64 chars]", json.getJSONObject("file").getString("file_data"));
    String mixed = "{\"metadata\":{\"data\":\"" + data + "\"},\"file_data\":\"" + data + "\"}";
    var result = JSON.parseObject(service.externalize(mixed));
    assertEquals(data, result.getJSONObject("metadata").getString("data"));
    assertEquals("[media omitted: file, 65536 base64 chars]", result.getString("file_data"));
  }

  @Test public void largeUrlsDoNotBypassJsonValidationOrLoseFailedImages() throws Exception {
    Path root = temporary.getRoot().toPath();
    RequestImageService service = new RequestImageService(root);
    String data = "QUJD".repeat(20000), image = "data:image/png;base64," + data;
    String first = "{\"url\":\"" + image + "\"";
    assertEquals("[media omitted: unparseable capture]", service.externalize(first + ",\"broken\":"));
    String duplicate = first + ",\"url\":\"keep\",\"file_data\":\"YQ==\"}";
    assertEquals("keep", JSON.parseObject(service.externalize(duplicate)).getString("url"));
    assertFalse(Files.exists(root.resolve("request-images")));
    Files.writeString(root.resolve("request-images"), "not a directory");
    String mixed = first + ",\"image_url\":\"" + image + "Q\",\"url2\":\"data:audio/wav;base64,YQ==\","
        + "\"audio_url\":\"data:audio/wav;base64," + data + "\\n\"}";
    var stored = JSON.parseObject(service.externalize(mixed));
    assertEquals(image, stored.getString("url"));
    assertEquals(image + "Q", stored.getString("image_url"));
    assertEquals("[media omitted: audio/wav, 4 base64 chars]", stored.getString("url2"));
    assertEquals("[media omitted: audio/wav, 80001 base64 chars]", stored.getString("audio_url"));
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
