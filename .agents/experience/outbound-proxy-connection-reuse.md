---
name: outbound-proxy-connection-reuse
description: 同一上游经同一出站代理连续请求时不断新建 TCP 连接，检查 OkHttp 连接池和代理认证器是否能跨请求匹配。
---

## Symptom

同一出站 HTTP 代理收到两个连续请求，前一个响应已经关闭，代理看到的 TCP 源端口却不同。

## Cause

`ManagementHttpService.client` 每次从空的 `OkHttpClient.Builder` 创建连接池。即使共享了池，带凭据的代理若每次新建捕获凭据的 lambda，OkHttp 比较代理认证器时也不会匹配旧连接。

## Fix

从服务持有的基础客户端调用 `newBuilder()`，共享连接池，而在派生客户端上设置超时、代理和请求拦截器。让 Basic 代理认证器按认证值比较，凭据变化时不复用旧连接。

## Verification

`mvn test -Dtest=ProxyConnectionReuseTest` 使用本机 HTTP 代理返回它看到的 TCP 源端口。修复前两条复用断言均失败；修复后，相同配置的连续请求端口相同，即使请求超时不同也能复用；更换代理密码时端口不同。
