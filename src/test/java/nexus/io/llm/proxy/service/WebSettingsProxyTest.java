package nexus.io.llm.proxy.service;

import static org.junit.Assert.*;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import nexus.io.jfinal.aop.Aop;
import nexus.io.model.exception.BusinessException;
import nexus.io.tio.utils.environment.EnvUtils;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class WebSettingsProxyTest {
  private Path directory;
  private Path configFile;
  private String previousConfig;
  private String previousOutboundProxy;

  @Before public void setup() throws Exception {
    previousConfig = EnvUtils.get("proxy.config");
    previousOutboundProxy = EnvUtils.get("proxy.outbound-proxy");
    directory = Files.createTempDirectory("web-settings-proxy");
    configFile = directory.resolve("config.yaml");
    EnvUtils.set("proxy.config", configFile.toString());
    EnvUtils.set("proxy.outbound-proxy", "");
  }

  @After public void cleanup() throws Exception {
    EnvUtils.set("proxy.config", previousConfig);
    EnvUtils.set("proxy.outbound-proxy", previousOutboundProxy);
    try (var paths = Files.list(directory)) {
      for (Path path : paths.toList()) {
        Files.deleteIfExists(path);
      }
    }
    Files.deleteIfExists(directory);
  }

  @Test public void configuredProxyReadsRequestsProxyUrlFromDesktopConfig() {
    DesktopConfigService config = Aop.get(DesktopConfigService.class);
    config.mutate("requests/proxy-url", "PUT", "http://127.0.0.1:7890");
    ManagementHttpService http = Aop.get(ManagementHttpService.class);
    assertEquals("http://127.0.0.1:7890", http.configuredProxy());
  }

  @Test public void clientSupportsHttpHttpsSocks5AndSocks5hProxies() {
    ManagementHttpService http = new ManagementHttpService();

    OkHttpClient httpClient = http.client("http://127.0.0.1:7890", 30);
    assertEquals(Proxy.Type.HTTP, httpClient.proxy().type());
    assertEquals(7890, ((InetSocketAddress) httpClient.proxy().address()).getPort());

    OkHttpClient httpsClient = http.client("https://proxy.example.com:8443", 30);
    assertEquals(Proxy.Type.HTTP, httpsClient.proxy().type());
    assertEquals(8443, ((InetSocketAddress) httpsClient.proxy().address()).getPort());

    OkHttpClient socks5Client = http.client("socks5://127.0.0.1:1080", 30);
    assertEquals(Proxy.Type.SOCKS, socks5Client.proxy().type());
    assertEquals(1080, ((InetSocketAddress) socks5Client.proxy().address()).getPort());

    OkHttpClient socks5hClient = http.client("socks5h://proxy.internal:1081", 30);
    assertEquals(Proxy.Type.SOCKS, socks5hClient.proxy().type());
    InetSocketAddress socks5hAddr = (InetSocketAddress) socks5hClient.proxy().address();
    assertTrue(socks5hAddr.isUnresolved());
    assertEquals(1081, socks5hAddr.getPort());

    assertEquals(Proxy.NO_PROXY, http.client("direct", 30).proxy());
    assertEquals(Proxy.NO_PROXY, http.client("NONE", 30).proxy());
    assertEquals(Proxy.NO_PROXY, http.client("", 30).proxy());
  }

  @Test(expected = BusinessException.class)
  public void clientRejectsUnsupportedProxyScheme() {
    new ManagementHttpService().client("ftp://127.0.0.1:21", 30);
  }
}
