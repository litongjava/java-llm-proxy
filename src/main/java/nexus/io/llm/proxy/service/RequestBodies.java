package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.sql.*;
import java.util.*;
import java.util.zip.*;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;
import nexus.io.tio.utils.json.JsonUtils;

/** Large bodies are independent zlib streams. A row's fields name all identical copies in this request. */
final class RequestBodies {
  // Below one chunk the extra transaction, compressor and buffers cost more than a second short string.
  private static final int SHARED_MIN_CHARS = 64 * 1024;
  private static final int CHUNK = 65536;
  private final Map<Object, String> streams = new LinkedHashMap<>();

  /** Called after queuing a WebSocket send. Leave retry input and media preview processing intact. */
  static void stage(RequestRecord record, String[] outgoing) {
    stage(record, outgoing, null);
  }

  static void stage(RequestRecord record, String[] outgoing, byte[] ascii) {
    String original = record.requestBody;
    if (ascii != null) {
      record.packRequest("requestBody", pack(ascii));
    } else if (original != null && original.length() > BodyCapture.INLINE && !RequestImageService.mayContainMedia(original)) {
      record.packRequest("requestBody", pack(original));
      record.requestBody = null;
    }
    if (outgoing == null) return;
    byte[][] packed = null;
    if (outgoing.length > 1 || outgoing[0].length() > BodyCapture.INLINE) {
      if (record.requestBody == null && (original != null || ascii != null) && matches(original, ascii, outgoing)) {
        packed = record.packedRequests().get("requestBody");
      } else if (!RequestImageService.mayContainMedia(outgoing)) {
        packed = pack(outgoing);
      }
    }
    record.packRequest("upstreamRequestBody", packed);
    record.upstreamRequestBody = packed != null ? null : outgoing.length == 1 ? outgoing[0] : String.join("", outgoing);
  }

  private static boolean matches(String original, byte[] ascii, String[] parts) {
    int offset = 0;
    for (String part : parts) {
      if (ascii != null) {
        if (part.length() > ascii.length - offset) return false;
        for (int i = 0; i < part.length(); i++) if (ascii[offset++] != part.charAt(i)) return false;
      } else {
        if (!original.startsWith(part, offset)) return false;
        offset += part.length();
      }
    }
    return offset == (ascii == null ? original.length() : ascii.length);
  }

  private static byte[][] pack(Object parts) {
    List<byte[]> chunks = new ArrayList<>();
    OutputStream sink = new OutputStream() {
      @Override public void write(int b) { throw new UnsupportedOperationException(); }
      @Override public void write(byte[] bytes, int offset, int length) {
        chunks.add(Arrays.copyOfRange(bytes, offset, offset + length));
      }
    };
    try { compress(sink, parts); }
    catch (IOException e) { throw new UncheckedIOException(e); }
    return chunks.toArray(byte[][]::new);
  }

  private static void compress(OutputStream chunks, Object value) throws IOException {
    Deflater compressor = new Deflater(Deflater.BEST_SPEED);
    try (var out = new DeflaterOutputStream(new BufferedOutputStream(chunks, CHUNK), compressor, 8192)) {
      if (value instanceof FileChannel file) {
        Channels.newInputStream(file.position(0)).transferTo(out);
      } else if (value instanceof byte[] bytes) {
        out.write(bytes);
      } else if (value instanceof FastByteArrayOutputStream memory) {
        memory.writeTo(out);
      } else {
        // Writer.write(String) may allocate a body-sized char[]. Share one window across all parts.
        String[] parts = value instanceof String[] texts ? texts : new String[]{(String) value};
        try (var writer = new OutputStreamWriter(out, UTF_8)) {
          char[] window = new char[8192];
          for (String part : parts) {
            for (int i = 0; i < part.length();) {
              int n = Math.min(window.length, part.length() - i);
              part.getChars(i, i + n, window, 0);
              writer.write(window, 0, n);
              i += n;
            }
          }
        }
      }
    } finally { compressor.end(); }
  }

  private static void unpack(byte[][] chunks, Writer out) throws IOException {
    var inputs = Arrays.stream(chunks).map(ByteArrayInputStream::new).toList();
    var input = new SequenceInputStream(Collections.enumeration(inputs));
    try (var reader = new InputStreamReader(new InflaterInputStream(input), UTF_8)) {
      reader.transferTo(out);
    }
  }

  RequestBodies(RequestRecord source, RequestRecord stored, RequestImageService images) {
    String preview = images.externalize(source.requestBody);
    boolean sameRequest = Objects.equals(source.requestBody, source.upstreamRequestBody);
    stored.requestBody = include("requestBody", source.requestBody, preview, sameRequest);
    stored.upstreamRequestBody = include("upstreamRequestBody", source.upstreamRequestBody,
        sameRequest ? preview : images.externalize(source.upstreamRequestBody), sameRequest);
    var responses = source.bufferedResponses();
    var delivered = responses.get("responseBody");
    if (source.status < 400 && delivered != null && delivered.contentEquals(responses.get("upstreamResponseBody"))) {
      add("responseBody,upstreamResponseBody", delivered);
    } else {
      // Rewritten and interrupted responses need their own text, including in the error log.
      responses.forEach((field, bytes) -> BodyCapture.assign(source, field, bytes.toString(UTF_8)));
      boolean sameResponse = Objects.equals(source.responseBody, source.upstreamResponseBody);
      stored.responseBody = include("responseBody", source.responseBody, source.responseBody, sameResponse);
      stored.upstreamResponseBody = include("upstreamResponseBody", source.upstreamResponseBody, source.upstreamResponseBody, sameResponse);
    }
    source.captures().forEach(this::add);
    source.packedRequests().forEach(this::add);
  }

  private String include(String field, String text, String preview, boolean shared) {
    if (text == null) return null;
    boolean changed = !text.equals(preview);
    if (!changed && text.length() <= BodyCapture.INLINE && (!shared || text.length() < SHARED_MIN_CHARS)) return text;
    add(field, text);
    return changed && preview.length() <= BodyCapture.INLINE ? preview : null;
  }

  private void add(String field, Object value) {
    streams.merge(value, field, (a, b) -> a + "," + b);
  }

  boolean empty() { return streams.isEmpty(); }

  void save(Connection db, String id) throws Exception {
    try (PreparedStatement insert = db.prepareStatement("INSERT INTO request_body_chunks(request_id,fields,seq,data) VALUES(?,?,?,?)")) {
      insert.setString(1, id);
      for (var entry : streams.entrySet()) {
        insert.setString(2, entry.getValue());
        OutputStream chunks = new OutputStream() {
          int seq;
          @Override public void write(int b) { throw new UnsupportedOperationException(); }
          @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            try {
              insert.setInt(3, seq++);
              insert.setBytes(4, length == bytes.length ? bytes : Arrays.copyOfRange(bytes, offset, offset + length));
              insert.executeUpdate();
            } catch (SQLException e) { throw new IOException(e); }
          }
        };
        if (entry.getKey() instanceof byte[][] packed) {
          for (byte[] chunk : packed) chunks.write(chunk);
          continue;
        }
        compress(chunks, entry.getKey());
      }
    }
  }

  @FunctionalInterface private interface BodyWriter { void write(Writer out) throws Exception; }

  private static void slot(RequestRecord record, Map<String, BodyWriter> markers, String field, BodyWriter writer) {
    String marker = UUID.randomUUID().toString();
    BodyCapture.assign(record, field, marker);
    markers.put(marker, writer);
  }

  static void writeError(RequestRecord record, Writer out) throws Exception {
    if (record.packedRequests().isEmpty() && record.captures().isEmpty()) {
      out.write(JsonUtils.toJson(record));
      return;
    }
    RequestRecord copy = record.copy();
    Map<String, BodyWriter> markers = new HashMap<>();
    record.packedRequests().forEach((field, chunks) -> slot(copy, markers, field, target -> unpack(chunks, target)));
    // A shared response uses the same channel twice. StorageService owns and closes it.
    record.captures().forEach((field, file) -> slot(copy, markers, field, target ->
        new InputStreamReader(Channels.newInputStream(file.position(0)), UTF_8).transferTo(target)));
    writeSlots(JsonUtils.toJson(copy), markers, () -> out);
  }

  static void restore(Connection db, RequestRecord record, java.util.function.Supplier<Writer> stream) throws Exception {
    Map<String, BodyWriter> markers = new HashMap<>();
    try (PreparedStatement slots = db.prepareStatement("SELECT fields FROM request_body_chunks WHERE request_id=? AND seq=0")) {
      slots.setString(1, record.id);
      try (ResultSet rows = slots.executeQuery()) {
        while (rows.next()) {
          String fields = rows.getString(1);
          String text = null;
          for (String field : fields.split(",")) {
            if (stream != null) {
              slot(record, markers, field, out -> transfer(db, record.id, fields, out));
            } else {
              if ((field.equals("requestBody") && record.requestBody != null)
                  || (field.equals("upstreamRequestBody") && record.upstreamRequestBody != null)) continue;
              if (text == null) {
                StringWriter value = new StringWriter();
                transfer(db, record.id, fields, value);
                text = value.toString();
              }
              BodyCapture.assign(record, field, text);
            }
          }
        }
      }
    }
    if (!markers.isEmpty()) writeSlots(JsonUtils.toJson(RespBodyVo.ok(record)), markers, stream);
  }

  private static void writeSlots(String json, Map<String, BodyWriter> markers, java.util.function.Supplier<Writer> stream) throws Exception {
    // Let the normal serializer choose field order, null handling and envelope. Replace only the
    // generated string contents, never matching on user-supplied field names or body text.
    var positions = new TreeMap<Integer, String>();
    for (String marker : markers.keySet()) {
      int pos = json.indexOf(marker);
      if (pos < 0) throw new IOException("Missing body slot");
      positions.put(pos, marker);
    }
    Writer out = stream.get();
    Writer escaped = new FilterWriter(out) {
      @Override public void write(char[] chars, int start, int length) throws IOException {
        int end = start + length;
        for (int i = start; i < end; i++) {
          char c = chars[i];
          if (c != '"' && c != '\\' && c >= 32) continue;
          out.write(chars, start, i - start);
          if (c < 32) {
            out.write("\\u00");
            out.write(Character.forDigit(c >> 4, 16));
            out.write(Character.forDigit(c & 15, 16));
          } else {
            out.write('\\');
            out.write(c);
          }
          start = i + 1;
        }
        out.write(chars, start, end - start);
      }
    };
    int cursor = 0;
    for (var slot : positions.entrySet()) {
      out.write(json, cursor, slot.getKey() - cursor);
      markers.get(slot.getValue()).write(escaped);
      cursor = slot.getKey() + slot.getValue().length();
    }
    out.write(json, cursor, json.length() - cursor);
    out.flush();
  }

  private static void transfer(Connection db, String id, String fields, Writer out) throws Exception {
    try (var query = db.prepareStatement("SELECT data FROM request_body_chunks WHERE request_id=? AND fields=? ORDER BY seq")) {
      query.setString(1, id);
      query.setString(2, fields);
      try (ResultSet rows = query.executeQuery()) {
        InputStream chunks = new InputStream() {
          ByteArrayInputStream part;
          private boolean availablePart() throws IOException {
            if (part != null && part.available() > 0) return true;
            try {
              if (!rows.next()) return false;
              part = new ByteArrayInputStream(rows.getBytes(1));
              return true;
            } catch (SQLException e) { throw new IOException(e); }
          }
          @Override public int read() throws IOException { return availablePart() ? part.read() : -1; }
          @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            return availablePart() ? part.read(bytes, offset, length) : -1;
          }
        };
        try (var reader = new InputStreamReader(new InflaterInputStream(chunks), UTF_8)) {
          reader.transferTo(out);
        }
      }
    }
  }
}
