package nexus.io.llm.proxy.service;

import com.alibaba.fastjson2.JSON;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import nexus.io.tio.utils.environment.EnvUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Extract images and omit other inline media from captured copies only, before truncation. */
public class RequestImageService {
  static final String OMITTED = "[media omitted: ";
  private static final Logger log = LoggerFactory.getLogger(RequestImageService.class);
  private final Path directory;

  public RequestImageService() { this(Path.of(EnvUtils.get("proxy.data-dir", "data"))); }
  RequestImageService(Path dataDirectory) { directory = dataDirectory.toAbsolutePath().resolve("request-images"); }

  public static boolean isImagePath(String path) {
    return path != null && path.matches("request-images/[a-f0-9]{64}\\.(png|jpeg|jpg|gif|webp|avif)");
  }

  public byte[] read(String path) throws IOException {
    if (!isImagePath(path)) throw new IllegalArgumentException("Invalid request image path");
    Path file = directory.resolve(path.substring("request-images/".length()));
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException(path);
    return Files.readAllBytes(file);
  }

  private static final String[] MARKERS = {";base64,", "\"base64\"", "\"file_data\"", "\"input_audio\"",
      "\"input_video\"", "\"inlineData\"", "\"inline_data\""};

  static boolean mayContainMedia(String body) {
    if (body != null) for (String marker : MARKERS) if (body.contains(marker)) return true;
    return false;
  }

  // Only bypass the String decoder when byte and character offsets are identical and no preview is needed.
  static boolean plainAscii(byte[] body) {
    for (int i = 0; i < body.length; i++) {
      if (body[i] < 0) return false;
      if (body[i] != '"' && body[i] != ';') continue;
      for (String marker : MARKERS) {
        int j = 0;
        while (j < marker.length() && i + j < body.length && body[i + j] == marker.charAt(j)) j++;
        if (j == marker.length()) return false;
      }
    }
    return true;
  }

  static boolean mayContainMedia(String[] parts) {
    // An escaped data URL can straddle a JSON encoder boundary. Keep the longest marker's tail.
    String tail = "";
    for (String part : parts) {
      if (mayContainMedia(part)) return true;
      if (!tail.isEmpty() && mayContainMedia(tail + part.substring(0, Math.min(12, part.length())))) return true;
      tail = part.length() >= 12 ? part.substring(part.length() - 12) : tail + part;
      if (tail.length() > 12) tail = tail.substring(tail.length() - 12);
    }
    return false;
  }

  private record Payload(String text, int start, int end) {
    int length() { return end - start; }
  }

  private static final int LARGE_MEDIA = 65536;
  private static final Pattern MEDIA_VALUE = Pattern.compile(
      "\"(?:(?:image_|audio_|video_)?url|file_data)\"\\s*+:\\s*+\"(data:[a-zA-Z0-9.+/-]{1,80};base64,)"
          + "|\"(?:file_data|data)\"\\s*+:\\s*+\"");

  // Parse the surrounding JSON before doing any file I/O. Keep large, unescaped payloads
  // as ranges of the original capture instead of materializing them again in the JSON tree.
  private static String compact(String body, Map<String, Payload> payloads) {
    var matcher = MEDIA_VALUE.matcher(body);
    int removed = 0;
    // Only inspect the field name for a long run between quotes. Let Fastjson2 handle escapes.
    for (int quote = body.indexOf('"'), end; quote >= 0; quote = end) {
      end = body.indexOf('"', quote + 1);
      if (end < 0) break;
      if (end - quote <= LARGE_MEDIA) continue;
      int keyEnd = body.lastIndexOf('"', quote - 1);
      int key = body.lastIndexOf('"', keyEnd - 1);
      if (key < 0 || !matcher.region(key, end).lookingAt()) continue;
      int start = matcher.end();
      if (end - start < LARGE_MEDIA || body.indexOf('\\', start, end) >= 0) continue;
      String header = matcher.group(1);
      if (header == null && (body.startsWith("data:", start) || body.startsWith(OMITTED, start))) continue;
      String token = (header == null ? "" : header) + UUID.randomUUID();
      payloads.put(token, new Payload(body, quote + 1, end));
      removed += end - quote - 1 - token.length();
    }
    // Don't copy a large text prompt just to skip a small attachment.
    if (removed < body.length() / 2) {
      payloads.clear();
      return body;
    }
    StringBuilder out = new StringBuilder(body.length() - removed);
    int from = 0;
    for (var entry : payloads.entrySet()) {
      Payload payload = entry.getValue();
      out.append(body, from, payload.start).append(entry.getKey());
      from = payload.end;
    }
    return out.append(body, from, body.length()).toString();
  }

  private static final class Preview {
    final Map<String, Payload> payloads = new LinkedHashMap<>();
    boolean changed;

    Payload take(String text) {
      Payload payload = payloads.isEmpty() ? null : payloads.remove(text);
      return payload == null ? new Payload(text, 0, text.length()) : payload;
    }
  }

  public String externalize(String body) {
    if (!mayContainMedia(body)) return body;
    try {
      Preview preview = new Preview();
      String input = body.length() >= LARGE_MEDIA ? compact(body, preview.payloads) : body;
      Object result = visit(JSON.parse(input), preview);
      // A duplicate key or unrelated "data" field can leave a token unused. Never publish it.
      if (!preview.payloads.isEmpty()) {
        preview = new Preview();
        result = visit(JSON.parse(body), preview);
      }
      return preview.changed ? JSON.toJSONString(result) : body;
    } catch (RuntimeException error) {
      log.warn("Cannot parse captured request ({})", error.getClass().getSimpleName());
      if (body.length() > 8192) { return OMITTED + "unparseable capture]"; }
      return body;
    }
  }

  @SuppressWarnings("unchecked")
  private Object visit(Object value, Preview preview) {
    if (value instanceof String text && text.startsWith("data:")) {
      int separator = text.indexOf(";base64,");
      if (separator > 0) {
        Payload url = preview.take(text);
        int start = url.start + separator + 8;
        if (!text.startsWith("data:image/")) {
          preview.changed = true;
          return placeholder(text.substring(5, separator), url.end - start);
        }
        String path = save(text.substring(5, separator), new Payload(url.text, start, url.end));
        if (path != null) { preview.changed = true; return path; }
        return url.text.substring(url.start, url.end);
      }
    } else if (value instanceof Map<?, ?> raw) {
      Map<String, Object> map = (Map<String, Object>) raw;
      if (map.get("file_data") instanceof String file && !file.startsWith("data:") && !file.startsWith(OMITTED)) {
        map.put("file_data", placeholder("file", preview.take(file).length()));
        preview.changed = true;
      }
      for (String key : List.of("input_audio", "input_video")) {
        if (key.equals(map.get("type")) || map.get(key) instanceof Map<?, ?>) {
          Map<?, ?> block = map.get(key) instanceof Map<?, ?> nested ? nested : map;
          String format = block.get("format") instanceof String name ? name : "unknown";
          omitData(block, key.substring(6) + "/" + ("mp3".equals(format) ? "mpeg" : format), preview);
        }
      }
      if ("image".equals(map.get("type")) && map.get("source") instanceof Map<?, ?> source
          && "base64".equals(source.get("type"))) {
        String path = save(source.get("media_type"), source.get("data"), preview);
        if (path != null) { map.put("source", new LinkedHashMap<>(Map.of("type", "url", "url", path))); preview.changed = true; }
      } else if (map.get("source") instanceof Map<?, ?> source && "base64".equals(source.get("type"))) {
        omitData(source, source.get("media_type"), preview);
      }
      for (String key : List.of("inlineData", "inline_data")) {
        if (map.get(key) instanceof Map<?, ?> inline) {
          Object mime = inline.containsKey("mimeType") ? inline.get("mimeType") : inline.get("mime_type");
          String path = save(mime, inline.get("data"), preview);
          if (path != null) {
            boolean camel = key.equals("inlineData");
            map.remove(key);
            map.put(camel ? "fileData" : "file_data", new LinkedHashMap<>(Map.of(
                camel ? "mimeType" : "mime_type", mime, camel ? "fileUri" : "file_uri", path)));
            preview.changed = true;
          } else if (!(mime instanceof String type && type.startsWith("image/"))) {
            omitData(inline, mime, preview);
          }
        }
      }
      for (Map.Entry<String, Object> entry : map.entrySet()) entry.setValue(visit(entry.getValue(), preview));
    } else if (value instanceof List<?> raw) {
      List<Object> list = (List<Object>) raw;
      for (int i = 0; i < list.size(); i++) list.set(i, visit(list.get(i), preview));
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  private static void omitData(Map<?, ?> block, Object mime, Preview preview) {
    if (block.get("data") instanceof String data && !data.startsWith(OMITTED)) {
      ((Map<String, Object>) block).put("data", placeholder(mime, preview.take(data).length()));
      preview.changed = true;
    }
  }

  private static String placeholder(Object mime, int length) {
    String label = mime instanceof String type && type.matches("[a-zA-Z0-9.+/-]{1,80}") ? type : "file";
    return OMITTED + label + ", " + length + " base64 chars]";
  }

  private String save(Object mime, Object data, Preview preview) {
    if (!(data instanceof String text)) return null;
    Payload payload = preview.payloads.isEmpty() ? null : preview.payloads.get(text);
    String path = save(mime, payload == null ? new Payload(text, 0, text.length()) : payload);
    if (path != null && payload != null) preview.payloads.remove(text);
    return path;
  }

  private String save(Object mime, Payload payload) {
    if (!(mime instanceof String type) || !type.matches("image/(png|jpeg|jpg|gif|webp|avif)")) return null;
    try { return saveImage(type, payload); }
    catch (Exception error) {
      // A failed image write must not restore unrelated audio or video into the log.
      log.warn("Cannot externalize captured image ({})", error.getClass().getSimpleName());
      return null;
    }
  }

  private String saveImage(String type, Payload encoded) throws Exception {
    // Hash before touching disk: a repeated image should not rewrite a temporary file.
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try {
      if (!decode(encoded, new DigestOutputStream(OutputStream.nullOutputStream(), digest))) return null;
    } catch (IllegalArgumentException invalid) { return null; }
    String name = HexFormat.of().formatHex(digest.digest()) + "." + type.substring(6);
    Files.createDirectories(directory);
    Path target = directory.resolve(name);
    if (!Files.exists(target)) {
      Path temporary = Files.createTempFile(directory, ".image-", ".tmp");
      try {
        try (OutputStream out = Files.newOutputStream(temporary)) { decode(encoded, out); }
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target); }
        catch (FileAlreadyExistsException concurrent) { /* Identical content already persisted. */ }
      } finally { Files.deleteIfExists(temporary); }
    }
    return "request-images/" + name;
  }

  private static boolean decode(Payload payload, OutputStream out) throws IOException {
    int offset = payload.start;
    byte[] input = new byte[Math.min(65536, payload.end - offset)];
    byte[] output = new byte[(input.length + 3) / 4 * 3];
    boolean written = false, padded = false;
    while (offset < payload.end) {
      int n = 0;
      while (offset < payload.end && n < input.length) {
        char c = payload.text.charAt(offset++);
        if (c == ' ' || (c >= '\t' && c <= '\r')) continue; // Same ASCII whitespace as regex \s.
        if (c > 127) throw new IllegalArgumentException();
        input[n++] = (byte) c;
      }
      if (n == 0) break;
      // Full blocks end on a quartet. Only the last one may contain padding.
      if (padded) throw new IllegalArgumentException();
      int size = Base64.getDecoder().decode(n == input.length ? input : Arrays.copyOf(input, n), output);
      out.write(output, 0, size);
      written = true;
      padded = input[n - 1] == '=';
    }
    return written;
  }
}
