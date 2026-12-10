package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import nexus.io.chat.UniChatClient;
import okhttp3.Request;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ProxyConnectionReuseTest {
  private final ManagementHttpService transport = new ManagementHttpService();
  private HttpServer proxy;

  @Before public void startProxy() throws Exception {
    proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    proxy.createContext("/", exchange -> {
      if (exchange.getRequestURI().getPath().equals("/auth") && exchange.getRequestHeaders().getFirst("Proxy-Authorization") == null) {
        exchange.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"test\"");
        exchange.sendResponseHeaders(407, -1);
      } else {
        exchange.getResponseHeaders().set("X-Peer-Port", String.valueOf(exchange.getRemoteAddress().getPort()));
        exchange.sendResponseHeaders(200, -1);
      }
      exchange.close();
    });
    proxy.start();
  }

  @After public void stopProxy() { proxy.stop(0); }

  private int peerPort(String userInfo, int timeout) throws Exception {
    String proxyUrl = "http://" + userInfo + "127.0.0.1:" + proxy.getAddress().getPort();
    var client = UpstreamLifecycle.client(transport.client(proxyUrl, timeout), null, "test-reuse");
    Request request = new Request.Builder().url("http://upstream.invalid/" + (userInfo.isEmpty() ? "" : "auth")).build();
    try (var response = UniChatClient.execute(client, request)) {
      assertEquals(200, response.code());
      return Integer.parseInt(response.header("X-Peer-Port"));
    }
  }

  @Test public void reusesProxyConnectionAcrossRequestsWithDifferentTimeouts() throws Exception {
    assertEquals(peerPort("", 0), peerPort("", 5));
  }

  @Test public void reusesAuthenticatedConnectionOnlyForMatchingCredentials() throws Exception {
    int first = peerPort("user:first@", 5);
    assertEquals(first, peerPort("user:first@", 5));
    assertNotEquals(first, peerPort("user:second@", 5));
  }
}
