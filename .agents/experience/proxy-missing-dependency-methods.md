---
name: proxy-missing-dependency-methods
description: Maven 已下载 JAR 但编译找不到 UniChatClient 网络方法或 JsonUtils.toJsonWithLongAsNumber 时的版本组合。
---

## Symptom

Production 打包阶段报告 cannot find symbol，涉及 UniChatClient.execute、newCall、newWebSocket 及 JsonUtils.toJsonWithLongAsNumber。

## Cause

项目指定的 java-openai 1.3.8 和编译时解析到的 tio-utils 未提供源码所用的 API。此错误发生在依赖下载成功之后。

## Fix

在 pom.xml 使用 java-openai 1.3.9，直接声明 tio-utils 为与 tio-boot 对齐的 2.1.8，不依赖传递解析的版本。

## Verification

用 javap 确认上述方法存在；JDK 21 下以 production profile 成功 package，启动 JAR 后首页和携带正确密钥的管理接口均返回 HTTP 200。
