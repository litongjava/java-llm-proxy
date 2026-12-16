package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;

/** The threshold controls memory, not the number of bytes retained. */
final class BodyCapture extends OutputStream {
  static final int INLINE = 768 * 1024;
  private static final int SHARED_RESPONSE = 64 * 1024;
  private final int limit;
  private FastByteArrayOutputStream memory = new FastByteArrayOutputStream();
  private FileChannel file;
  private OutputStream sink = memory;
  private boolean failed;

  BodyCapture() { this(EnvUtils.getInt("proxy.capture.max-bytes", INLINE)); }
  BodyCapture(int limit) { this.limit = Math.min(INLINE, Math.max(0, limit)); }

  private void prepare(int length) throws IOException {
    if (memory == null || length <= limit - memory.size()) return;
    Path path = Files.createTempFile("proxy-body-", ".tmp");
    try {
      file = FileChannel.open(path, READ, WRITE, DELETE_ON_CLOSE);
    } finally {
      if (file == null) Files.deleteIfExists(path);
    }
    sink = Channels.newOutputStream(file);
    memory.writeTo(sink);
    memory = null;
  }

  // Only for immutable, non-pooled SSE frames and WebSocket payloads.
  void writeFrame(byte[] frame) {
    if (failed) return;
    try {
      prepare(frame.length);
      appendFrame(frame);
    } catch (IOException e) { failed = true; }
  }

  private void appendFrame(byte[] payload) throws IOException {
    if (memory != null && payload.length >= SHARED_RESPONSE) memory.writeShared(payload);
    else sink.write(payload);
  }

  // Decide whether to spill before writing the prefix.
  void writeFrame(byte[] prefix, byte[] payload, byte[] suffix) {
    if (failed) return;
    try {
      prepare(prefix.length + payload.length + suffix.length);
      sink.write(prefix);
      appendFrame(payload);
      sink.write(suffix);
    } catch (IOException e) { failed = true; }
  }

  @Override public void write(int value) {
    if (failed) return;
    try {
      prepare(1);
      sink.write(value);
    } catch (IOException e) { failed = true; }
  }

  @Override public void write(byte[] bytes) { write(bytes, 0, bytes.length); }
  @Override public void write(byte[] bytes, int start, int count) {
    if (failed) return;
    try {
      prepare(count);
      sink.write(bytes, start, count);
    } catch (IOException e) {
      failed = true; // Recording failures must not interrupt delivery.
    }
  }

  BodyCapture fork() { return fork(Long.MAX_VALUE); }

  BodyCapture fork(long length) {
    BodyCapture copy = new BodyCapture(limit);
    copy.failed = failed;
    if (length == 0 || failed) return copy;
    try {
      if (file == null) {
        if (length >= memory.size()) memory.writeTo(copy);
        else copy.write(memory.toByteArray(), 0, (int) length);
      } else {
        // Positional reads leave the original ready for subsequent WebSocket frames.
        var target = Channels.newChannel(copy);
        long end = Math.min(length, file.size());
        for (long offset = 0; offset < end && !copy.failed;) {
          long n = file.transferTo(offset, end - offset, target);
          if (n == 0) { copy.failed = true; break; }
          offset += n;
        }
      }
    } catch (IOException e) {
      copy.failed = true;
      failed = true;
    }
    return copy;
  }

  void finish(RequestRecord record, String... fields) {
    boolean defer = memory != null && record.stream && !failed && memory.size() >= SHARED_RESPONSE;
    String text = null;
    for (String field : fields) {
      boolean request = field.equals("requestBody") || field.equals("upstreamRequestBody");
      if (defer && !request) {
        record.attachResponse(field, memory);
        assign(record, field, null);
      } else {
        if (file != null) record.attach(field, file);
        if (memory != null && text == null) text = memory.toString(UTF_8);
        assign(record, field, text);
      }
      if (failed) {
        if (request) record.requestTruncated = true;
        else record.responseTruncated = true;
      }
    }
    file = null; // StorageService now owns the file, including on insert failure.
    memory = null;
    sink = null;
  }

  static void assign(RequestRecord record, String field, String text) {
    switch (field) {
      case "requestBody" -> record.requestBody = text;
      case "upstreamRequestBody" -> record.upstreamRequestBody = text;
      case "responseBody" -> record.responseBody = text;
      case "upstreamResponseBody" -> record.upstreamResponseBody = text;
      default -> throw new IllegalArgumentException(field);
    }
  }

  @Override public void close() {
    if (file != null) close(file);
  }

  static void close(FileChannel file) {
    try { file.close(); } catch (IOException ignored) { }
  }
}
