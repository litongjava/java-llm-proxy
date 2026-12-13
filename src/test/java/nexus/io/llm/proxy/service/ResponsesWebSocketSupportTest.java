package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import nexus.io.llm.proxy.service.ResponsesWebSocketSupport.Endpoint;

public class ResponsesWebSocketSupportTest {
  @Test public void rotateBeforeSixtyMinuteLimit() {
    long rotation = TimeUnit.MINUTES.toNanos(55);
    assertTrue(WebSocketUpstream.withinLifetime(rotation - 1));
    assertFalse(WebSocketUpstream.withinLifetime(rotation));
    assertFalse(WebSocketUpstream.withinLifetime(TimeUnit.HOURS.toNanos(1)));
  }

  @Test public void modelRejectionsAreNotUpgradeRefusals() {
    for (String response : new String[] {"Unknown model", "{\"error\":\"Model denied\"}",
        "{\"error\":{\"type\":\"model_not_found\"}}", "{\"message\":\"The model test does not exist\"}"}) {
      assertTrue(response, ResponsesWebSocketSupport.modelError(ResponsesWebSocketSupport.handshakeError(response)));
    }
    assertFalse(ResponsesWebSocketSupport.modelError(ResponsesWebSocketSupport.handshakeError("<html>404</html>")));
  }

  @Test public void boundedByEndpointModelAndTime() {
    AtomicLong time = new AtomicLong();
    ResponsesWebSocketSupport hints = new ResponsesWebSocketSupport(time::get);
    Endpoint first = new Endpoint("https://one/v1", "a");
    hints.observed(first, "upgrade_426");
    assertEquals("upgrade_426", hints.unsupported(first));
    assertNull(hints.unsupported(new Endpoint(first.url(), "b")));
    assertNull(hints.unsupported(new Endpoint("https://two/v1", "a")));
    time.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertNull(hints.unsupported(first));
    hints.observed(first, null);
    hints.observed(first, "first_event_timeout");
    hints.observed(first, "closed_before_event");
    assertEquals("first_event_timeout", hints.unsupported(first));
    time.addAndGet(TimeUnit.SECONDS.toNanos(3));
    assertNull(hints.unsupported(first));
    hints.observed(first, "closed_before_event");
    for (int i = 0; i < 256; i++) { hints.observed(new Endpoint(first.url(), "model-" + i), "upgrade_404"); }
    assertNull(hints.unsupported(first));
  }
}
