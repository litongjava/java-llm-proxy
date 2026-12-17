package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import nexus.io.llm.proxy.service.ResponsesWebSocketSupport.Endpoint;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.RequestLine;

public class ResponsesWebSocketSupportTest {
  private static HttpRequest request(String owner, String session, String id) {
    HttpRequest request = new HttpRequest();
    RequestLine line = new RequestLine();
    line.setPath("/v1/responses");
    request.setRequestLine(line);
    request.setLocalAttribute("proxy.owner", owner);
    var headers = new java.util.HashMap<String, String>();
    headers.put("x-dcl-session-id", session);
    if (id != null) { headers.put(ResponsesWebSocketSupport.FALLBACK_HEADER, id); }
    request.setHeaders(headers);
    return request;
  }

  @Test public void coldProbeNeedsLargeFrameAndMatchingDclSession() {
    var request = request("owner", "sid", null);
    int large = 2 * 1024 * 1024;
    assertNull(ResponsesWebSocketSupport.coldTurn(request, "sid", "m", "p", "a", large - 1));
    assertNull(ResponsesWebSocketSupport.coldTurn(request, "other", "m", "p", "a", large));
    assertNull(ResponsesWebSocketSupport.coldTurn(request, null, "m", "p", "a", large));
    assertNotNull(ResponsesWebSocketSupport.coldTurn(request, "sid", "m", "p", "a", large));
  }

  @Test public void onlyExplicitResendArmsOneProbeForTheSameRoute() {
    AtomicLong time = new AtomicLong();
    ResponsesWebSocketSupport hints = new ResponsesWebSocketSupport(time::get);
    var ws = request("owner", "sid", null);
    var http = request("owner", "sid", "id");
    int large = 2 * 1024 * 1024;
    var turn = ResponsesWebSocketSupport.coldTurn(ws, "sid", "m", "p", "a", large);
    hints.declined(ws, "m", "sid", "id", "first_event_timeout", turn);
    assertFalse(hints.skipProbe(turn));
    assertNull(hints.consume(request("other", "sid", "id"), "m", "sid"));
    assertNull(hints.consume(request("owner", "sid", "wrong"), "m", "sid"));
    assertFalse(hints.skipProbe(turn));
    assertEquals("first_event_timeout", hints.consume(http, "m", "sid"));
    assertNull(hints.consume(http, "m", "sid"));
    assertFalse(hints.skipProbe(ResponsesWebSocketSupport.coldTurn(ws, "sid", "m", "other", "a", large)));
    assertFalse(hints.skipProbe(ResponsesWebSocketSupport.coldTurn(ws, "sid", "m", "p", "b", large)));
    time.addAndGet(TimeUnit.SECONDS.toNanos(60));
    assertTrue(hints.skipProbe(turn));
    assertFalse(hints.skipProbe(turn));
    hints.declined(ws, "m", "sid", "id", "first_event_timeout", turn);
    assertEquals("first_event_timeout", hints.consume(http, "m", "sid"));
    time.addAndGet(TimeUnit.SECONDS.toNanos(90));
    assertFalse(hints.skipProbe(turn));
  }

  @Test public void bestEffortMatchAndDifferentSessionAreDiagnosticOnly() {
    ResponsesWebSocketSupport hints = new ResponsesWebSocketSupport(System::nanoTime);
    var ws = request("owner", "sid", null);
    var turn = ResponsesWebSocketSupport.coldTurn(ws, "sid", "m", "p", "a", 2 * 1024 * 1024);
    hints.declined(ws, "m", "sid", "id", "first_event_timeout", turn);
    assertEquals("first_event_timeout", hints.consume(ws, "m", "sid"));
    assertFalse(hints.skipProbe(turn));
    hints.declined(ws, "m", "sid", "id", "first_event_timeout", turn);
    assertEquals("first_event_timeout", hints.consume(request("owner", "other", "id"), "m", "other"));
    assertFalse(hints.skipProbe(turn));
  }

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
