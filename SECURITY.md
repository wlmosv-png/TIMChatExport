# 安全策略

## 报告漏洞

发现安全问题请通过 GitHub Security Advisory（仓库 → Security → Report a vulnerability）私信报告，不要在公开 Issue 里贴敏感信息（账号、聊天记录、密钥）。

## 设计上的安全边界

- 模块**不申请网络权限**，不做任何上传、统计或外联。
- 只读取 TIM 自己的本地数据库；导出结果只写本机 `Download/TIMChatExport/`，应用内缓存只写本应用私有目录 `files/view/`。
- `ViewSinkProvider` 是 exported ContentProvider，仅用于 TIM 进程写入查看缓存；它只接受 `/chats.tsv` 与 `/chat/<id>` 两个路径，写入本应用私有目录，不暴露读取接口。
- 不做任何解密密钥的持久化：每次导出即时从 TIM 的本地文件推导（`md5(uid_hash + rand)` → PBKDF2 → AES）。
- 仅用于导出**自己的** TIM 账号聊天记录；请勿用于他人设备或未经授权的数据。
