package nexus.io.llm.proxy.service;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import nexus.io.tio.http.common.sse.SseFrameReader;

/**
 * Applies stream hooks to complete SSE frames, preserving wire bytes and UTF-8
 * boundaries.
 */
public class SseFrameInputStream extends InputStream {
  @FunctionalInterface
  public interface Transform {
    byte[] apply(byte[] frame) throws Exception;
  }

  private final SseFrameReader frames;
  private final Transform transform;
  private byte[] output;
  private int position;

  public SseFrameInputStream(InputStream source, int maximum, Transform transform) {
    this.frames = new SseFrameReader(source, maximum);
    this.transform = transform;
  }

  public byte[] nextFrame() throws IOException {
    byte[] frame;
    while ((frame = frames.nextFrame()) != null) {
      try {
        byte[] result = transform.apply(frame);
        if (result != null && result.length > 0) {
          return result;
        }
      } catch (IOException error) {
        throw error;
      } catch (Exception error) {
        throw new IOException("SSE plugin transformation failed", error);
      }
    }
    return null;
  }

  private boolean ensureOutput() throws IOException {
    if (output == null || position == output.length) {
      output = nextFrame();
      position = 0;
    }
    return output != null;
  }

  @Override
  public int read() throws IOException {
    return ensureOutput() ? output[position++] & 255 : -1;
  }

  @Override
  public int read(byte[] bytes, int offset, int length) throws IOException {
    Objects.checkFromIndexSize(offset, length, bytes.length);
    if (length == 0) {
      return 0;
    }
    if (!ensureOutput()) return -1;
    int count = Math.min(length, output.length - position);
    System.arraycopy(output, position, bytes, offset, count);
    position += count;
    return count;
  }

  @Override
  public void close() throws IOException {
    frames.close();
  }
}
