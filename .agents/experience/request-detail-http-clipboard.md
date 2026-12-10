---
name: request-detail-http-clipboard
description: 请求详情在局域网 HTTP 下复制时报 writeText 未定义，或长正文只复制到预览长度。
---

## Symptom
通过局域网 IP 的 HTTP 地址打开 Usage → Request Detail，点击 Copy 提示无法读取 `writeText`；在 localhost 上不一定能复现。

## Cause
局域网 HTTP 不是安全上下文，浏览器通常不提供 `navigator.clipboard`。此外，长正文的 DOM 预览只有前 10,000 个字符，不能用作复制来源。

## Fix
请求详情始终传入当前区段的完整文本。优先用 `clipboard.writeText`；不可用时，在点击期间调用 `execCommand('copy')`，由临时 `copy` 监听器写入纯文本，并在调用后移除监听器。如果浏览器也拒绝这种方式，则选中只读文本框中的全文供手动复制。

## Verification
用局域网 HTTP 打开 `frontend/tests/fixtures/request-detail.html`，运行 `dsb batch frontend/tests/request-detail-copy-http.json`。Chrome 中已验证：无 Clipboard API 时，剪贴板读回的 270,205 个字符与合成请求全文一致；模拟兼容复制失败时，文本框选中了全文且没有显示“已复制”。另在 localhost 验证了会话 ID 的复制。
