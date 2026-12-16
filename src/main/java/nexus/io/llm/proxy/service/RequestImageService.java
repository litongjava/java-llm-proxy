package nexus.io.llm.proxy.service;

import com.alibaba.fastjson2.JSON;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.*;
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

  public String externalize(String body) {
    if (!mayContainMedia(body)) return body;
    try {
      Object value = JSON.parse(body);
      boolean[] changed = { false };
      Object result = visit(value, changed);
      return changed[0] ? JSON.toJSONString(result) : body;
    } catch (RuntimeException error) {
      log.warn("Cannot parse captured request ({})", error.getClass().getSimpleName());
      if (body.length() > 8192) { return OMITTED + "unparseable capture]"; }
      return body;
    }
  }

  @SuppressWarnings("unchecked")
  private Object visit(Object value, boolean[] changed) {
    if (value instanceof String text && text.startsWith("data:")) {
      int separator = text.indexOf(";base64,");
      if (separator > 0) {
        if (!text.startsWith("data:image/")) {
          changed[0] = true;
          return placeholder(text.substring(5, separator), text.length() - separator - 8);
        }
        String path = save(text.substring(5, separator), text, separator + 8);
        if (path != null) { changed[0] = true; return path; }
      }
    } else if (value instanceof Map<?, ?> raw) {
      Map<String, Object> map = (Map<String, Object>) raw;
      if (map.get("file_data") instanceof String file && !file.startsWith("data:") && !file.startsWith(OMITTED)) {
        map.put("file_data", placeholder("file", file.length()));
        changed[0] = true;
      }
      for (String key : List.of("input_audio", "input_video")) {
        if (key.equals(map.get("type")) || map.get(key) instanceof Map<?, ?>) {
          Map<?, ?> block = map.get(key) instanceof Map<?, ?> nested ? nested : map;
          String format = block.get("format") instanceof String name ? name : "unknown";
          omitData(block, key.substring(6) + "/" + ("mp3".equals(format) ? "mpeg" : format), changed);
        }
      }
      if ("image".equals(map.get("type")) && map.get("source") instanceof Map<?, ?> source
          && "base64".equals(source.get("type"))) {
        String path = save(source.get("media_type"), source.get("data"), 0);
        if (path != null) { map.put("source", new LinkedHashMap<>(Map.of("type", "url", "url", path))); changed[0] = true; }
      } else if (map.get("source") instanceof Map<?, ?> source && "base64".equals(source.get("type"))) {
        omitData(source, source.get("media_type"), changed);
      }
      for (String key : List.of("inlineData", "inline_data")) {
        if (map.get(key) instanceof Map<?, ?> inline) {
          Object mime = inline.containsKey("mimeType") ? inline.get("mimeType") : inline.get("mime_type");
          String path = save(mime, inline.get("data"), 0);
          if (path != null) {
            boolean camel = key.equals("inlineData");
            map.remove(key);
            map.put(camel ? "fileData" : "file_data", new LinkedHashMap<>(Map.of(
                camel ? "mimeType" : "mime_type", mime, camel ? "fileUri" : "file_uri", path)));
            changed[0] = true;
          } else if (!(mime instanceof String type && type.startsWith("image/"))) {
            omitData(inline, mime, changed);
          }
        }
      }
      for (Map.Entry<String, Object> entry : map.entrySet()) entry.setValue(visit(entry.getValue(), changed));
    } else if (value instanceof List<?> raw) {
      List<Object> list = (List<Object>) raw;
      for (int i = 0; i < list.size(); i++) list.set(i, visit(list.get(i), changed));
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  private static void omitData(Map<?, ?> block, Object mime, boolean[] changed) {
    if (block.get("data") instanceof String data && !data.startsWith(OMITTED)) {
      ((Map<String, Object>) block).put("data", placeholder(mime, data.length()));
      changed[0] = true;
    }
  }

  private static String placeholder(Object mime, int length) {
    String label = mime instanceof String type && type.matches("[a-zA-Z0-9.+/-]{1,80}") ? type : "file";
    return OMITTED + label + ", " + length + " base64 chars]";
  }

  private String save(Object mime, Object data, int offset) {
    try { return saveImage(mime, data, offset); }
    catch (Exception error) {
      // A failed image write must not restore unrelated audio or video into the log.
      log.warn("Cannot externalize captured image ({})", error.getClass().getSimpleName());
      return null;
    }
  }

  private String saveImage(Object mime, Object data, int offset) throws Exception {
    if (!(mime instanceof String type) || !type.matches("image/(png|jpeg|jpg|gif|webp|avif)")
        || !(data instanceof String encoded)) return null;
    // Hash before touching disk: a repeated image should not rewrite a temporary file.
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try {
      if (!decode(encoded, offset, new DigestOutputStream(OutputStream.nullOutputStream(), digest))) return null;
    } catch (IllegalArgumentException invalid) { return null; }
    String name = HexFormat.of().formatHex(digest.digest()) + "." + type.substring(6);
    Files.createDirectories(directory);
    Path target = directory.resolve(name);
    if (!Files.exists(target)) {
      Path temporary = Files.createTempFile(directory, ".image-", ".tmp");
      try {
        try (OutputStream out = Files.newOutputStream(temporary)) { decode(encoded, offset, out); }
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target); }
        catch (FileAlreadyExistsException concurrent) { /* Identical content already persisted. */ }
      } finally { Files.deleteIfExists(temporary); }
    }
    return "request-images/" + name;
  }

  private static boolean decode(String text, int offset, OutputStream out) throws IOException {
    byte[] input = new byte[Math.min(65536, text.length() - offset)];
    byte[] output = new byte[(input.length + 3) / 4 * 3];
    boolean written = false, padded = false;
    while (offset < text.length()) {
      int n = 0;
      while (offset < text.length() && n < input.length) {
        char c = text.charAt(offset++);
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
