package nexus.io.llm.proxy;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import nexus.io.llm.proxy.config.LLMProxyConfig;
import nexus.io.tio.boot.TioApplication;
import nexus.io.tio.boot.server.TioBootServer;
import nexus.io.jfinal.aop.Aop;
import nexus.io.llm.proxy.service.CodexModelService;
import nexus.io.llm.proxy.service.LogService;
import nexus.io.llm.proxy.service.PluginCommandService;
import nexus.io.llm.proxy.service.StorageService;
import nexus.io.tio.utils.environment.EnvUtils;

public class LLMProxyApp {
  public static void main(String[] args) {
    long start = System.currentTimeMillis();
    // EnvUtils itself initializes SLF4J. Attach the rolling file only after its settings are loaded.
    EnvUtils.load(args);
    LogService.configureFileLogging();
    // Configure the business executor before the server copies its startup
    // settings.
    ExecutorService businessExecutor = Executors
        .newThreadPerTaskExecutor(Thread.ofVirtual().name("proxy-request-", 0).factory());
    TioBootServer.me().setBizExecutor(businessExecutor);

    Runtime.getRuntime().addShutdownHook(new Thread(businessExecutor::shutdownNow, "proxy-request-shutdown"));

    TioApplication.run(LLMProxyApp.class, new LLMProxyConfig(), args);
    Runtime.getRuntime().addShutdownHook(new Thread(Aop.get(StorageService.class)::close, "proxy-storage-shutdown"));
    try {
      Integer exitCode = Aop.get(PluginCommandService.class).execute(args);
      if (exitCode != null) {
        System.exit(exitCode);
      }
    } catch (Exception error) {
      System.err.println("Plugin command failed: " + error.getMessage());
      System.exit(1);
    }
    Thread.startVirtualThread(() -> Aop.get(CodexModelService.class).warmUp());
    long end = System.currentTimeMillis();
    System.out.println((end - start) + "ms");
  }
}
