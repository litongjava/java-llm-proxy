package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static nexus.io.llm.proxy.service.BodyCapture.CHUNKS;
import java.io.*;
import java.nio.CharBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.InflaterInputStream;
import nexus.io.db.utils.JdbcZlibChunks;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.core.pool.ByteArrayPool;
import nexus.io.tio.utils.encoder.Utf8Utils;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;
import nexus.io.tio.utils.json.JsonUtils;

/** Large bodies are independent zlib streams. A row's fields name all identical copies in this request. */
final class RequestBodies implements AutoCloseable {
  // When the record already needs a chunk transaction, smaller requests also benefit from compression.
  private static final int CHUNK_MIN_CHARS = 64 * 1024;
  private static final int REQUEST_MIN_CHARS = 32 * 1024;
  private static final Semaphore STAGING = new Semaphore(2);
  // Deflate is CPU-bound. Keep it off the socket carriers, without queueing work when busy.
  private static final Executor PACKERS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
      new SynchronousQueue<>(), Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
          .name("body-pack-", 0).factory(), new ThreadPoolExecutor.CallerRunsPolicy());
  private final LinkedHashMap<Object, String> streams = new LinkedHashMap<>();
  private Map<String, Staged> staged;

  /** Pack a prepared WebSocket request without changing retry input or media previews. */
  static void stage(RequestRecord record, String[] outgoing) {
    stage(record, outgoing, null);
  }

  static void stage(RequestRecord record, String[] outgoing, byte[] utf8) {
    String original = record.requestBody;
    if (utf8 != null) {
      record.packRequest("requestBody", pack(utf8));
    } else if (original != null && original.length() > BodyCapture.INLINE && !RequestImageService.mayContainMedia(original)) {
      record.packRequest("requestBody", pack(original));
      record.requestBody = null;
    }
    if (outgoing == null) return;
    byte[][] packed = null;
    if (outgoing.length > 1 || outgoing[0].length() > BodyCapture.INLINE) {
      if (record.requestBody == null && (original != null || utf8 != null) && matches(original, utf8, outgoing)) {
        packed = record.packedRequests().get("requestBody");
      } else if (!RequestImageService.mayContainMedia(outgoing)) {
        packed = pack(outgoing);
      }
    }
    record.packRequest("upstreamRequestBody", packed);
    record.upstreamRequestBody = packed != null ? null : outgoing.length == 1 ? outgoing[0] : String.join("", outgoing);
  }

  private static boolean matches(String original, byte[] utf8, String[] parts) {
    int offset = 0;
    for (String part : parts) {
      if (utf8 != null) {
        if (part.length() > utf8.length - offset) return false;
        for (int i = 0; i < part.length(); i++) {
          if (utf8[offset] < 0) return matchesUtf8(utf8, parts);
          if (utf8[offset++] != part.charAt(i)) return false;
        }
      } else {
        if (!original.startsWith(part, offset)) return false;
        offset += part.length();
      }
    }
    return offset == (utf8 == null ? original.length() : utf8.length);
  }

  private static boolean matchesUtf8(byte[] utf8, String[] parts) {
    try (var reader = new InputStreamReader(new ByteArrayInputStream(utf8), UTF_8)) {
      char[] chars = new char[8192];
      for (String part : parts) {
        for (int offset = 0; offset < part.length();) {
          int n = reader.read(chars, 0, Math.min(chars.length, part.length() - offset));
          if (n < 0) return false;
          for (int i = 0; i < n; i++) if (chars[i] != part.charAt(offset + i)) return false;
          offset += n;
        }
      }
      return reader.read() == -1;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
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
    byte[] buffer = CHUNKS.acquire();
    try (var out = JdbcZlibChunks.deflate(chunks, buffer)) {
      write(value, out);
    } finally {
      CHUNKS.release(buffer);
    }
  }

  private static void write(Object value, OutputStream out) throws IOException {
    if (value instanceof FileChannel file) {
      var input = Channels.newInputStream(file.position(0));
      byte[] block = CHUNKS.acquire();
      try {
        for (int n; (n = input.read(block)) != -1;) out.write(block, 0, n);
      } finally {
        CHUNKS.release(block);
      }
    } else if (value instanceof byte[] bytes) {
      out.write(bytes);
    } else if (value instanceof FastByteArrayOutputStream memory) {
      memory.writeTo(out);
    } else if (value instanceof String[] parts) {
      // A surrogate pair can span two separately queued parts.
      try (var writer = new OutputStreamWriter(out, UTF_8)) {
        for (String part : parts) writer.append(CharBuffer.wrap(part));
      }
    } else {
      byte[] scratch = ByteArrayPool.BLOCKS.acquire();
      try {
        Utf8Utils.write((String) value, out, scratch);
      } finally {
        ByteArrayPool.BLOCKS.release(scratch);
      }
    }
  }

  private static void unpack(byte[][] chunks, Writer out) throws IOException {
    var inputs = Arrays.stream(chunks).map(ByteArrayInputStream::new).toList();
    var input = new SequenceInputStream(Collections.enumeration(inputs));
    try (var reader = new InputStreamReader(new InflaterInputStream(input), UTF_8)) {
      reader.transferTo(out);
    }
  }

  RequestBodies(RequestRecord source, RequestRecord stored, RequestImageService images) {
    var responses = source.bufferedResponses();
    var delivered = responses.get("responseBody");
    boolean identical = delivered != null && delivered.contentEquals(responses.get("upstreamResponseBody"));
    if (source.status >= 400) {
      // The error log still needs both versions, including a late cancellation.
      if (identical) source.responseBody = source.upstreamResponseBody = delivered.toString(UTF_8);
      else responses.forEach((field, bytes) -> BodyCapture.assign(source, field, bytes.toString(UTF_8)));
    } else if (identical) {
      add("responseBody,upstreamResponseBody", delivered);
    } else {
      responses.forEach(this::add);
    }
    // Already materialized, different response strings keep their existing inline representation.
    int responseLimit = Objects.equals(source.responseBody, source.upstreamResponseBody) ? CHUNK_MIN_CHARS : BodyCapture.INLINE + 1;
    stored.responseBody = include("responseBody", source.responseBody, source.responseBody, responseLimit);
    stored.upstreamResponseBody = include("upstreamResponseBody", source.upstreamResponseBody, source.upstreamResponseBody, responseLimit);
    var files = source.captures();
    if (files.size() == 2 && sameContent(files.get("responseBody"), files.get("upstreamResponseBody"))) {
      add("responseBody,upstreamResponseBody", files.get("responseBody"));
    } else {
      files.forEach(this::add);
    }
    source.packedRequests().forEach(this::add);
    String preview = images.inlinePreview(source.requestBody);
    boolean sameRequest = Objects.equals(source.requestBody, source.upstreamRequestBody);
    int threshold = streams.isEmpty() ? CHUNK_MIN_CHARS : REQUEST_MIN_CHARS;
    stored.requestBody = include("requestBody", source.requestBody, preview, threshold);
    stored.upstreamRequestBody = include("upstreamRequestBody", source.upstreamRequestBody,
        sameRequest ? preview : images.inlinePreview(source.upstreamRequestBody), threshold);
  }

  private static final class Staged {
    final byte[] buffer = CHUNKS.acquire();
    CompletableFuture<JdbcZlibChunks.Writer> chunks;

    void prepare(Object value, boolean parallel) {
      chunks = CompletableFuture.supplyAsync(() -> {
        try { return JdbcZlibChunks.stage(buffer, out -> write(value, out)); }
        catch (IOException e) { throw new UncheckedIOException(e); }
      }, parallel ? PACKERS : Runnable::run);
    }
  }

  private static boolean fits(Object value, boolean websocket) {
    if (value instanceof String text) {
      return text.length() <= BodyCapture.INLINE / 3
          || (text.length() <= BodyCapture.INLINE && Utf8Utils.length(text) <= BodyCapture.INLINE);
    }
    return websocket && value instanceof FastByteArrayOutputStream memory && memory.size() <= BodyCapture.INLINE;
  }

  // At most two records, four streams each, INLINE bytes per stream. Files always stream directly.
  void prepare(boolean websocket) {
    if (streams.isEmpty()) return;
    Object first = streams.sequencedKeySet().getFirst();
    boolean overlap = streams.size() > 1 && (first instanceof FastByteArrayOutputStream || first instanceof FileChannel);
    if (!websocket && !overlap) return;
    // Requests were added last. Start them first, while the caller compresses the response.
    for (var entry : streams.reversed().entrySet()) {
      Object value = entry.getKey();
      if (!fits(value, websocket)) continue;
      if (staged == null) {
        if (!STAGING.tryAcquire()) return;
        staged = new HashMap<>();
      }
      Staged data = new Staged();
      staged.put(entry.getValue(), data);
      data.prepare(value, overlap && value instanceof String);
    }
    // WebSocket turns finish staging before taking the writer lock. HTTP streams the response directly.
    if (websocket && staged != null) staged.values().forEach(data -> data.chunks.join());
  }

  @Override public void close() {
    if (staged == null) return;
    for (Staged data : staged.values()) {
      // An early SQL failure may have skipped save(). Wait before returning the borrowed tail.
      if (data.chunks != null && !data.chunks.isDone()) data.chunks.exceptionally(error -> null).join();
      CHUNKS.release(data.buffer);
    }
    staged = null;
    STAGING.release();
  }

  // HTTP captures can spill independently. Compare before opening the write transaction;
  // compression and error logging rewind their own channels, and StorageService closes both.
  private static boolean sameContent(FileChannel left, FileChannel right) {
    if (left == null || right == null) return false;
    if (left == right) return true;
    try {
      if (left.size() != right.size()) return false;
      var a = Channels.newInputStream(left.position(0));
      var b = Channels.newInputStream(right.position(0));
      byte[] block = CHUNKS.acquire();
      try {
        int half = block.length / 2;
        int n;
        while ((n = a.readNBytes(block, 0, half)) > 0) {
          if (b.readNBytes(block, half, n) != n || !Arrays.equals(block, 0, n, block, half, half + n)) return false;
        }
        return true;
      } finally {
        CHUNKS.release(block);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static boolean largePreview(String text) { return text != null && text.length() >= CHUNK_MIN_CHARS; }

  // Avoid joining a large JSON string and then encoding that string again in the JDBC driver.
  static byte[] utf8Json(RequestRecord stored) {
    var bytes = new FastByteArrayOutputStream(65536);
    try { JsonUtils.writeJson(stored, bytes); }
    catch (IOException e) { throw new UncheckedIOException(e); }
    return bytes.toByteArray();
  }

  private String include(String field, String text, String preview, int threshold) {
    if (text == null) return null;
    boolean changed = !text.equals(preview);
    if (!changed && text.length() < threshold) return text;
    add(field, text);
    return changed && preview.length() <= BodyCapture.INLINE ? preview : null;
  }

  private void add(String field, Object value) {
    streams.merge(value, field, (a, b) -> a + "," + b);
  }

  boolean empty() { return streams.isEmpty(); }

  void save(Connection db, String id) throws Exception {
    // SQLite slices a large partial block locally. Full blocks and exact arrays bypass substr.
    try (PreparedStatement insert = db.prepareStatement("INSERT INTO request_body_chunks(request_id,fields,seq,data) "
        + "VALUES(?1,?2,?3,CASE WHEN length(?4)=?5 THEN ?4 ELSE substr(?4,1,?5) END)")) {
      insert.setString(1, id);
      for (var entry : streams.entrySet()) {
        insert.setString(2, entry.getValue());
        OutputStream chunks = JdbcZlibChunks.inserts(insert, 3, 4, 5);
        Staged data = staged == null ? null : staged.get(entry.getValue());
        if (data != null) {
          data.chunks.join().writeTo(chunks);
        } else if (entry.getKey() instanceof byte[][] packed) {
          for (byte[] chunk : packed) chunks.write(chunk);
        } else {
          compress(chunks, entry.getKey());
        }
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
      JsonUtils.writeJson(record, out);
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
    try (PreparedStatement slots = db.prepareStatement("SELECT DISTINCT fields FROM request_body_chunks WHERE request_id=?")) {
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
      private char[] block;

      @Override public void write(char[] chars, int start, int length) throws IOException {
        int end = start + length;
        int i = start;
        while (i < end && chars[i] >= 32 && chars[i] != '"' && chars[i] != '\\') i++;
        if (i > start) out.write(chars, start, i - start);
        if (i == end) return;

        // Batch the escaped tail. One control character expands to at most six characters.
        if (block == null) block = new char[2048];
        int used = 0;
        for (; i < end; i++) {
          if (used > block.length - 6) {
            out.write(block, 0, used);
            used = 0;
          }
          char c = chars[i];
          if (c < 32) {
            block[used++] = '\\';
            block[used++] = 'u';
            block[used++] = '0';
            block[used++] = '0';
            block[used++] = Character.forDigit(c >> 4, 16);
            block[used++] = Character.forDigit(c & 15, 16);
          } else {
            if (c == '"' || c == '\\') block[used++] = '\\';
            block[used++] = c;
          }
        }
        out.write(block, 0, used);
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
    try (var query = db.prepareStatement("SELECT seq,data FROM request_body_chunks WHERE request_id=? AND fields=? ORDER BY seq")) {
      query.setString(1, id);
      query.setString(2, fields);
      try (ResultSet rows = query.executeQuery(); var reader = new InputStreamReader(JdbcZlibChunks.inflate(rows), UTF_8)) {
        reader.transferTo(out);
      }
    }
  }
}
