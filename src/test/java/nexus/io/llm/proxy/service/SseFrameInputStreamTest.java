package nexus.io.llm.proxy.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import junit.framework.TestCase;

public class SseFrameInputStreamTest extends TestCase {
  public void testFramesPreserveUtf8AndCrLfAcrossSmallReads() throws Exception {
    String wire = "event: message\r\ndata: {\"text\":\"你好\"}\r\n\r\ndata: [DONE]\n\n";
    List<String> seen = new ArrayList<>();
    try (SseFrameInputStream input = new SseFrameInputStream(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)), 1024, frame -> {
      seen.add(new String(frame, StandardCharsets.UTF_8));
      return frame;
    })) {
      assertEquals(wire, new String(input.readAllBytes(), StandardCharsets.UTF_8));
      assertEquals(2, seen.size());
      assertTrue(seen.getFirst().contains("你好"));
      assertEquals(-1, input.read());
    }
  }

  public void testDropAndTrailingEvent() throws Exception {
    try (SseFrameInputStream input = new SseFrameInputStream(new ByteArrayInputStream("data: skip\n\ndata: keep".getBytes(StandardCharsets.UTF_8)), 100,
        frame -> new String(frame, StandardCharsets.UTF_8).contains("skip") ? new byte[0] : frame)) {
      assertEquals("data: keep", new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  public void testEventLimit() throws Exception {
    try (SseFrameInputStream input = new SseFrameInputStream(new ByteArrayInputStream(new byte[11]), 10, frame -> frame)) {
      try { input.read(); fail("Expected event limit"); }
      catch (IOException expected) { assertTrue(expected.getMessage().contains("limit")); }
    }
  }

  public void testTransformOnlyWhenRequestedAndStopOnClose() throws Exception {
    List<String> seen = new ArrayList<>();
    ByteArrayInputStream source = new ByteArrayInputStream(": skip\n\ndata: x\n\ndata: y\n\n".getBytes(StandardCharsets.UTF_8));
    SseFrameInputStream input = new SseFrameInputStream(source, 100, frame -> {
      seen.add(new String(frame, StandardCharsets.UTF_8));
      return frame[0] == ':' ? null : new byte[] { (byte) 255, 42 };
    });
    byte[] bytes = new byte[128];
    assertEquals(0, input.read(bytes, 0, 0));
    assertTrue(seen.isEmpty());
    assertEquals(255, input.read());
    assertEquals(1, input.read(bytes, 3, 100));
    assertEquals(42, bytes[3]);
    assertEquals(List.of(": skip\n\n", "data: x\n\n"), seen);
    input.close();
    assertNull(input.nextFrame());
  }

  public void testTransformFailureKeepsCause() throws Exception {
    Exception failure = new Exception("hook failure");
    try (SseFrameInputStream input = new SseFrameInputStream(new ByteArrayInputStream(new byte[] { '\n' }), 1, frame -> {
      throw failure;
    })) {
      try { input.read(); fail("Expected plugin failure"); }
      catch (IOException expected) { assertSame(failure, expected.getCause()); }
    }
  }
}
