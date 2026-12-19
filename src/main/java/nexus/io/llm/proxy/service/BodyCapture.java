package nexus.io.llm.proxy.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import nexus.io.llm.proxy.model.RequestRecord;
import nexus.io.tio.core.pool.ByteArrayPool;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.hutool.FastByteArrayOutputStream;
import nexus.io.tio.utils.hutool.FastByteBuffer;

/** The threshold controls memory, not the number of bytes retained. */
final class BodyCapture extends OutputStream {
  static final int INLINE = 768 * 1024;
  static final ByteArrayPool CHUNKS = new ByteArrayPool(65536, 8);
  private static final int SHARED_RESPONSE = 64 * 1024;
  private int limit;
  private CaptureBuffer memory = new CaptureBuffer();
  private FileChannel file;
  private OutputStream sink = memory;
  private boolean failed;

  BodyCapture() { this(EnvUtils.getInt("proxy.capture.max-bytes", INLINE)); }
  BodyCapture(int limit) { this.limit = Math.min(INLINE, Math.max(0, limit)); }

  // The advertised length is only a hint. Do not reserve space or assume these bytes arrive.
  void expectLength(long expected) {
    if (expected > limit) limit = Math.min(limit, SHARED_RESPONSE);
  }

  private static final class CaptureBuffer extends FastByteArrayOutputStream {
    CaptureBuffer() { super(new CaptureBlocks()); }
  }

  // Okio reuses its input segments. Only recycle our own copies, never shared frames.
  private static final class CaptureBlocks extends FastByteBuffer {
    private ArrayList<byte[]> owned;

    @Override protected byte[] allocateChunk(int minimum) {
      int capacity = ByteArrayPool.BLOCKS.size();
      // Keep short replies and separators around large immutable frames small.
      if (minimum > capacity || (minimum < capacity && (isEmpty() || array(index()).length >= SHARED_RESPONSE)))
        return super.allocateChunk(minimum);
      byte[] block = ByteArrayPool.BLOCKS.acquire();
      if (owned == null) owned = new ArrayList<>();
      owned.add(block);
      return block;
    }

    @Override public void reset() {
      super.reset();
      if (owned == null) return;
      owned.forEach(ByteArrayPool.BLOCKS::release);
      owned = null;
    }
  }

  static void release(RequestRecord record) {
    for (var bytes : record.replacedResponses()) {
      if (bytes instanceof CaptureBuffer buffer) buffer.reset();
    }
    var responses = record.bufferedResponses();
    if (responses.isEmpty()) return;
    for (var bytes : responses.values()) {
      if (bytes instanceof CaptureBuffer buffer) buffer.reset();
    }
    responses.clear();
  }

  private void prepare(int length) throws IOException {
    if (memory == null || length <= limit - memory.size()) return;
    Path path = Files.createTempFile("proxy-body-", ".tmp");
    try {
      file = FileChannel.open(path, READ, WRITE, DELETE_ON_CLOSE);
    } finally {
      if (file == null) Files.deleteIfExists(path);
    }
    sink = new SpillOutput();
    memory.writeTo(sink);
    memory.reset();
    memory = null;
  }

  // FileChannel stages heap writes in a temporary direct buffer as large as the write.
  // Bound that allocation even for a whole WS frame, and combine small SSE writes.
  private final class SpillOutput extends OutputStream {
    private static final int MAX_WRITE = 512 * 1024;
    private final ByteBuffer block = ByteBuffer.wrap(CHUNKS.acquire());

    @Override public void write(int value) throws IOException {
      if (!block.hasRemaining()) flush();
      block.put((byte) value);
    }

    @Override public void write(byte[] bytes, int offset, int length) throws IOException {
      if (length > block.remaining() && block.position() != 0) flush();
      if (length < block.capacity()) {
        block.put(bytes, offset, length);
        return;
      }
      // Already contiguous: write bounded views instead of copying through the small-write buffer.
      ByteBuffer input = ByteBuffer.wrap(bytes, offset, length);
      int end = input.limit();
      while (input.position() < end) {
        input.limit(input.position() + Math.min(end - input.position(), MAX_WRITE));
        writeFully(input);
      }
    }

    private void writeFully(ByteBuffer input) throws IOException {
      while (input.hasRemaining()) {
        if (file.write(input) == 0) throw new IOException("No progress writing capture");
      }
    }

    @Override public void flush() throws IOException {
      block.flip();
      writeFully(block);
      block.clear();
    }
  }

  private void releaseBlock() {
    if (sink instanceof SpillOutput spill) {
      CHUNKS.release(spill.block.array());
      sink = null;
    }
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
        memory.writeTo(copy, (int) Math.min(length, memory.size()));
      } else {
        // Positional reads leave the original ready for subsequent WebSocket frames.
        sink.flush();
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
    if (file != null && !failed) {
      try { sink.flush(); } catch (IOException e) { failed = true; }
    }
    releaseBlock();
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
    if (!defer && memory != null) memory.reset();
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
    releaseBlock();
    if (file != null) close(file);
    if (memory != null) memory.reset();
  }

  static void close(FileChannel file) {
    try { file.close(); } catch (IOException ignored) { }
  }
}
