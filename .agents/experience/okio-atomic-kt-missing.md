---
name: okio-atomic-kt-missing
description: OkHttp TaskRunner 线程报 NoClassDefFoundError okio/internal/_AtomicKt 时，先确认运行的是依赖对齐后重新打包的 JAR，而不是仍在运行的旧进程或旧 okio。
---

## Symptom

OkHttp 的 `OkHttp TaskRunner` 线程在关闭 HTTP/2 连接时抛出：

```
java.lang.NoClassDefFoundError: okio/internal/_AtomicKt
Caused by: java.lang.ClassNotFoundException: okio/internal/_AtomicKt
```

异常通常出现在重启/退出应用时，请求本身可能已经成功。

## Cause

`_AtomicKt` 由 okio-jvm 3.17.0 提供，OkHttp 5.4.0 依赖它。该类只在 `DefaultSocket$SocketSource.close` 首次执行时加载，因此问题常在运行一段时间或退出时才暴露。本次报错发生在重启前的旧 JVM；当前依赖树和 fat JAR 都完整。常见来源是仍在运行的旧进程、旧 classpath，或在 JVM 运行期间覆盖/重建了它正在懒加载的 fat JAR。

## Fix

1. 先停止旧 Java 进程，不要在运行中的 JVM 上覆盖 `target/java-llm-proxy-1.0.0.jar`。
2. 重新执行 `mvn package -DskipTests -Dgpg.skip -Pproduction`，用新 JAR 启动。
3. 若仍出现，检查是否有旧 okio 进入运行时 classpath，并确认启动命令指向新 JAR。

## Verification

- `mvn dependency:tree -Dincludes=com.squareup.okio` 只有 okio/okio-jvm 3.17.0。
- `unzip -l target/java-llm-proxy-1.0.0.jar` 可见 `BOOT-INF/lib/okio-jvm-3.17.0.jar`；该嵌套 JAR 内存在 `okio/internal/_AtomicKt.class`。
- 用 Spring Boot 的 `LaunchedURLClassLoader` 从 fat JAR 直接加载 `okio.internal._AtomicKt` 成功。
- 重启后的进程日志不再出现该异常，`GET /` 返回 200。
