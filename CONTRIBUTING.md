# 贡献指南

欢迎提 Issue / PR。

## 报告问题

开 Issue 时请写清：

- 设备型号、Android 版本、ROM（如 ColorOS 15 / HyperOS）
- TIM 版本号
- 本模块版本号（「关于」页可见）
- 复现步骤、期望与实际结果
- 如涉及导出失败：描述 + 相关日志（`logcat -d -s TimChat`）

## 提交代码

1. Fork 后从 `main` 建分支。
2. 只改 `src/app/src/main` 下相关文件；保持代码风格一致（纯 Java，不引入第三方依赖，不新增权限）。
3. 构建验证：
   ```sh
   ANDROID_JAR=... LIBXPOSED_JAR=... D8_JAR=... sh build_dex.sh
   ```
4. 提交信息用中文或英文，说明「改了什么 / 为什么」。
5. 不要提交 `keystore*`、`build/`、`tools/`（已在 `.gitignore`）。

## 设计约定

- **不申请网络权限**、不做上传 / 统计。
- 颜色 / 字号 / 圆角 / ripple 一律走 `Theme.java`，不在界面代码里写裸色值。
- 改消息解析（`MsgCodec`）或加密（`DbCrypto`）时，在 `docs/ARCHITECTURE.md` 里同步更新字段表。
