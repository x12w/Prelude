# Prelude 安卓端反馈请求（App 侧，2026-12-13）

App 位置：设置页最底部"使用反馈"（android/src/com/shurufa/ime/Feedback.java）。现在提交后先存本机待发队列（files/feedback_outbox/*.json），接口定下来后再接上发送和失败重试。

## 请求体（UTF-8 JSON，一条反馈一个请求）
```json
{"text": "反馈正文，≤2000 字",
 "contact": "联系方式，选填，≤100 字，可能为空串",
 "version": "0.1.33-test（34）",
 "device": "厂商 型号 · Android 14（API 34）",   // 用户勾选时才有
 "time": 1765598400000}
```
不包含输入记录、学习数据、词库、剪贴板。

## App 侧建议（服务端线程来定）
- HTTPS POST 到固定路径，如 `/api/feedback`，`Content-Type: application/json`，成功返回 2xx。
- APK 里藏不住密钥：建议用公开的 app 标识头（如 `X-Prelude-App: android`）加服务端限流（按 IP、按设备随机 ID），请求体上限 16KB，字段长度校验。
- 需要服务端给回：完整 URL、请求头/鉴权方式、成功/限流/错误的状态码、证书是否公网 CA。
