---
name: optional-provider-config-not-found
description: Web 首页和 API 接入页在未配置提供商 API Key 时触发成批 not_found 堆栈，与代理启动失败不同。
---

## Symptom

打开管理页后，Java 日志在请求线程连续记录 `resp500`；请求是读取 `/v8/management/config/api-keys` 及其提供商子节点。

## Cause

首页读取提供商密钥数量，API 接入页并行读取各提供商分组。顶层 `api-keys` 可省略；`DesktopConfigService.get` 查不到节点时抛出状态为 404 的 `BusinessException`，框架仍以 ERROR 记录堆栈。这里不是客户端访问密钥所在的 `access.api-keys`。

## Fix

`DesktopConfigService.get` 查不到节点时返回 `null`，由 `DesktopConfigGetHandler` 直接返回 HTTP 404 和原有的 `not_found` 响应体，不经过异常处理器。前端继续将这个响应视为数量 0 或空分组；无需填入密钥或调低全局日志级别。

## Verification

2026-12-09 对照请求日志和源码：服务初始化完成后，管理页触发 4 次根节点和 9 次不同子节点的 `not_found`，堆栈均指向配置节点查找。本地默认 YAML 不含顶层 `api-keys`。另有 5 次模型请求在选择提供商时失败，不属于该现象。

修复后，`DesktopConfigCacheTest` 通过。在独立的 Java 21 后端重放这 13 个 GET，均返回 HTTP 404 `not_found`，日志未出现 ERROR 或 `resp500`；已配置的空分组仍返回 200 和空列表，未认证请求返回 401，损坏的 YAML 返回 500。
