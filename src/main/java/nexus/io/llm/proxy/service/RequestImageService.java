package nexus.io.llm.proxy.service;

import com.alibaba.fastjson2.JSON;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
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

  // Keep the String path for previews and for its replacement of malformed UTF-8.
  static boolean plainUtf8(byte[] body) {
    boolean ascii = true;
    for (int i = 0; i < body.length; i++) {
      if (body[i] < 0) ascii = false;
      if (body[i] != '"' && body[i] != ';') continue;
      for (String marker : MARKERS) {
        int j = 0;
        while (j < marker.length() && i + j < body.length && body[i + j] == marker.charAt(j)) j++;
        if (j == marker.length()) return false;
      }
    }
    if (ascii) return true;
    if (!ProxyJson.fastJsonReader()) return false;
    var decoder = StandardCharsets.UTF_8.newDecoder();
    var bytes = ByteBuffer.wrap(body);
    var chars = CharBuffer.allocate(8192);
    while (decoder.decode(bytes, chars, true).isOverflow()) chars.clear();
    return !bytes.hasRemaining();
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

  private static final int LARGE_VALUE = 65536;
  private static final Pattern PREVIEW_VALUE = Pattern.compile(
      "\"(?:(?:image_|audio_|video_)?url|file_data)\"\\s*+:\\s*+\"(data:[a-zA-Z0-9.+/-]{1,80};base64,)"
          + "|\"(?:file_data|data)\"\\s*+:\\s*+\""
          + "|\"(input|text|content|output|instructions|prompt)\"\\s*+:\\s*+\"");

  // Only reuse a string literal if Fastjson2 would emit exactly these escapes. Let the
  // parser handle noncanonical escapes (including escaped data URL prefixes) and errors.
  private static int textEnd(String body, int start) {
    for (int i = start; i < body.length(); i++) {
      char c = body.charAt(i);
      if (c == '"') return i;
      if (c < ' ') return -1;
      if (c != '\\') continue;
      if (++i >= body.length()) return -1;
      char escape = body.charAt(i);
      if ("\"\\bfnrt".indexOf(escape) >= 0) continue;
      if (escape != 'u' || body.length() - i < 5 || !body.startsWith("00", i + 1)) return -1;
      char high = body.charAt(i + 3), low = body.charAt(i + 4);
      // Other control characters use the short escapes above, e.g. \n, not a Unicode escape.
      if ((high == '0' && "01234567bef".indexOf(low) >= 0) || (high == '1' && "0123456789abcdef".indexOf(low) >= 0)) {
        i += 4;
        continue;
      }
      return -1;
    }
    return -1;
  }

  // Parse the surrounding JSON before doing any file I/O. Keep large values as ranges
  // of the original capture instead of materializing them again in the JSON tree.
  private static String compact(String body, Preview preview) {
    if (body.contains("\"$ref\"")) return body;
    var matcher = PREVIEW_VALUE.matcher(body);
    int removed = 0;
    // A long prompt can contain escaped quotes before the end of the value.
    for (int quote = body.indexOf('"'), end; quote >= 0; quote = end) {
      end = body.indexOf('"', quote + 1);
      if (end < 0) break;
      if (end - quote <= LARGE_VALUE && body.charAt(end - 1) != '\\') continue;
      if (quote > 0 && body.charAt(quote - 1) == '\\') continue;
      int keyEnd = body.lastIndexOf('"', quote - 1);
      int key = body.lastIndexOf('"', keyEnd - 1);
      if (key < 0 || !matcher.region(key, end).lookingAt()) continue;
      int start = matcher.end();
      String header = matcher.group(1);
      boolean text = matcher.start(2) >= 0;
      if (header == null && (body.startsWith("data:", start) || body.startsWith(OMITTED, start))) continue;
      if (text) {
        int close = textEnd(body, start);
        if (close < 0) continue;
        end = close;
      } else if (body.indexOf('\\', start, end) >= 0) continue;
      if (end - start < LARGE_VALUE) continue;
      Payload range = new Payload(body, quote + 1, end);
      String token = text ? preview.literal(range) : (header == null ? "" : header) + UUID.randomUUID();
      preview.payloads.put(token, range);
      removed += end - quote - 1 - token.length();
    }
    // Avoid copying most of the request to skip only a small fraction of it.
    if (removed < body.length() / 2) {
      preview.payloads.clear();
      preview.literals.clear();
      return body;
    }
    StringBuilder out = new StringBuilder(body.length() - removed);
    int from = 0;
    for (var entry : preview.payloads.entrySet()) {
      Payload payload = entry.getValue();
      out.append(body, from, payload.start).append(entry.getKey());
      from = payload.end;
    }
    if (!preview.literals.isEmpty()) preview.payloads.keySet().removeIf(key -> key.startsWith(preview.prefix));
    return out.append(body, from, body.length()).toString();
  }

  private static final class Preview {
    final Map<String, Payload> payloads = new LinkedHashMap<>();
    final List<Payload> literals = new ArrayList<>();
    String prefix;
    int literalCharsSaved;
    boolean changed;

    String literal(Payload range) {
      if (literals.isEmpty()) prefix = UUID.randomUUID() + ":";
      String token = prefix + literals.size();
      literals.add(range);
      literalCharsSaved += range.length() - token.length();
      return token;
    }

    Payload take(String text) {
      Payload payload = payloads.isEmpty() ? null : payloads.remove(text);
      return payload == null ? new Payload(text, 0, text.length()) : payload;
    }

    String restore(String json, String body, int limit) {
      if (literals.isEmpty()) return json;
      // RequestBodies stores only the original chunks if the preview would not fit.
      boolean inline = (long) json.length() + literalCharsSaved <= limit;
      List<String> parts = new ArrayList<>();
      int from = 0;
      for (int i = 0; i < literals.size(); i++) {
        int pos = json.indexOf(prefix, from);
        String token = prefix + i;
        if (pos < 1 || json.charAt(pos - 1) != '"' || !json.startsWith(token + '"', pos)) return null;
        if (inline) {
          Payload range = literals.get(i);
          parts.add(json.substring(from, pos));
          parts.add(body.substring(range.start, range.end));
        }
        from = pos + token.length();
      }
      if (json.indexOf(prefix, from) >= 0) return null;
      if (!inline) return body;
      parts.add(json.substring(from));
      return String.join("", parts);
    }
  }

  public String externalize(String body) {
    return mayContainMedia(body) ? mediaPreview(body, Integer.MAX_VALUE) : body;
  }

  // When the preview cannot fit inline, the original is already large enough to require chunks.
  String inlinePreview(String body) {
    return mayContainMedia(body) ? mediaPreview(body, BodyCapture.INLINE) : body;
  }

  private String mediaPreview(String body, int inlineLimit) {
    try {
      Preview preview = new Preview();
      String input = body.length() >= LARGE_VALUE ? compact(body, preview) : body;
      Object result = visit(JSON.parse(input), preview);
      if (preview.payloads.isEmpty()) {
        if (!preview.changed) return body;
        String json = preview.restore(JSON.toJSONString(result), body, inlineLimit);
        if (json != null) return json;
      }
      // Duplicate keys, references or unrelated "data" fields can leave ambiguous slots.
      preview = new Preview();
      result = visit(JSON.parse(body), preview);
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
