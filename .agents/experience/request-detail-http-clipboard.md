---
name: request-detail-http-clipboard
description: 局域网 HTTP 下 OAuth 的 Copy Link 报 Failed to copy the sign-in link，或请求详情复制时报 writeText 未定义、长正文只复制到预览长度。
---

## Symptom
通过局域网 IP 的 HTTP 地址打开 Usage → Request Detail，点击 Copy 提示无法读取 `writeText`；在 localhost 上不一定能复现。

OAuth → Antigravity OAuth → Sign In 可以显示授权地址，但 Copy Link 提示 `Failed to copy the sign-in link`。这个阶段授权地址已生成，不是 OAuth 客户端配置错误。

## Cause
局域网 HTTP 不是安全上下文，浏览器通常不提供 `navigator.clipboard`。OAuth 管理页和简易模式之前都直接调用其 `writeText`。此外，长正文的 DOM 预览只有前 10,000 个字符，不能用作复制来源。

## Fix
请求详情始终传入当前区段的完整文本。优先用 `clipboard.writeText`；不可用时，在点击期间调用 `execCommand('copy')`，由临时 `copy` 监听器写入纯文本，并在调用后移除监听器。如果浏览器也拒绝这种方式，则选中只读文本框中的全文供手动复制。

两个登录页使用 `OAuthSignInLink`，把完整链接交给 `frontend/src/services/clipboard.ts` 中的 `copyText`。若两种方式均不可用，选中当前卡片的链接文本并提示手动复制，不能误报成功。等待剪贴板权限时若授权链接发生变化，不再选中或提示旧链接。

## Verification
用局域网 HTTP 打开 `frontend/tests/fixtures/request-detail.html`，运行 `dsb batch frontend/tests/request-detail-copy-http.json`。Chrome 中已验证：无 Clipboard API 时，剪贴板读回的 270,205 个字符与合成请求全文一致；模拟兼容复制失败时，文本框选中了全文且没有显示“已复制”。另在 localhost 验证了会话 ID 的复制。

运行 `frontend/tests/oauth-copy-link-ui.cjs` 对生产前端检查 API 缺失、权限拒绝、手动复制和正常写入。Chromium 在局域网 HTTP 下复现旧提示；修复后在同一地址验证 `isSecureContext` 为 false、`navigator.clipboard` 不存在，复制后粘贴的 670 个字符与本机服务生成的 Antigravity 授权地址完全一致。已取消测试会话，未打开 Google 授权页。另在 localhost 的简易模式验证原生复制和打开链接。
