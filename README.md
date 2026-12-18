# TIMChatExport — TIM 聊天记录导出

<img src="docs/icon.png" width="96" alt="icon">

把 **TIM**（`com.tencent.tim`，NTQQ 架构 4.x）本地数据库里的聊天记录解密，**在 App 里直接看**，也能按会话 / 时间 / 内容 / 格式选择性导出成文件。

全程在 TIM 进程内、本机完成：**不联网、不上传、只读数据库**。

> LSPosed 模块 · LibXposed API 102 · Android 8.0+（minSdk 26）· 适配 TIM 4.1.0

---

## 功能

- **应用内直接浏览**
  - 会话列表：首字头像、群标记、最后一条消息预览、时间、条数，支持搜索
  - 聊天气泡详情：我右（强调色）/ 对方左（卡片色），按天分隔，群聊显示发言人，长按复制，长会话自动分页
- **全文搜索**
  - 同时搜会话名 / 预览 / 全部消息内容（后台扫描查看缓存）
  - 命中会话排前面，显示命中条数与命中片段；点进去直接**跳到那条消息**
- **选择性导出**
  - 范围：全部会话 / 多选指定会话（会话页「选择」或详情页「导出此会话」）
  - 格式（可多选）：`TXT` `Markdown` `HTML` `JSON` `JSONL` `CSV`
  - 时间：全部 / 近 7 天 / 近 30 天 / 今年
  - 内容：全部 / 仅文字 / 仅图片·视频·语音 / 仅文件
  - 打包：可选 6 种格式打成一个 `ZIP`
- **TIM 内的入口**：TIM 主界面右侧可拖动的「导出」胶囊，点一下直接打开本 App（长按隐藏，可在 App 里恢复）
- **外观**：深 / 浅两套主题（跟随系统，可手动固定）

## 输出

```
Download/TIMChatExport/
    TIMChatExport.txt / .md / .html / .json / .jsonl / .csv   （按所选格式）
    chats/NN_会话名.txt        每个会话一份（勾 TXT 时）
    TIMChatExport-时间.zip      （勾打包时，只留这一个压缩包）
```

- HTML 是单文件，带会话导航、深色气泡样式，浏览器直接打开
- 下次导出会先清掉上次导出的文件（只清 `Download/TIMChatExport/` 自己的）
- `messages.jsonl` / `.json` 每条：`chat, chatId, group, id, time, sender, category, text`

## 使用

1. LSPosed 里启用本模块，作用域勾选 **TIM**（`com.tencent.tim`，模块已声明静态作用域）
2. 打开 TIM（主进程存活即可）
3. 打开「TIM 聊天记录导出」App：
   - 「会话」页可以直接看 / 搜历史记录（需要先导出过一次生成查看缓存）
   - 「导出」页选范围与格式 → 「开始导出」。会把 TIM 拉到前台（ColorOS 会冻结后台进程），TIM 界面显示进度卡片，完成后 Toast 提示
4. 文件在系统「下载」：`Download/TIMChatExport/`

首次安装后 TIM 里还没有查看缓存：去「导出」页点一次「开始导出」，回来后「会话」页就能浏览和搜索了。

## 工作原理（简述）

- TIM 4.x 的 `databases/nt_db/nt_qq_<hash>/nt_msg.db` 是 SQLCipher 4 加密的
  - `files/uid/<uin>###<uid>` → `uid_hash = md5(uid)`，目录名 = `md5(uid_hash + "nt_kernel")`
  - 文件头 1024 字节：`QQ_NT DB` + 4 字节小端长度 + protobuf（field 2 = 8 字符 `rand`）
  - 口令 = `md5(uid_hash + rand)`；`PBKDF2-HMAC-SHA512(口令, 盐=偏移1024起16B, 4000)` → AES-256
  - 每页 4096：密文 + `[IV16][HMAC-SHA1 20 + 12 填充]`，第 1 页跳过 16 字节盐
  - `DbCrypto.java` 纯 Java 解密（168 MB 约 1.5 s），写临时明文 SQLite 只读查询；解密后先 `PRAGMA quick_check`，若恰好读到 TIM 写库中途的撕裂页会自动重试
- 消息体（`[40800]` 列的 protobuf 树）由 `Pb.java` + `MsgCodec.java` 转成文本：
  - `45002` = 1 文本 / 2 图片 / 3、8 文件或引用 / 4 语音 / 5 视频 / 6 QQ 表情 / 7 引用 / 10 分享 / 11 超表情 / 14 markdown / 16 XML 卡片 / 17 卡片 / 21 通话
- 名字：`profile_info.db` 的 `profile_info_v6`；群名：`group_info.db` 的 `group_list`
- 应用内浏览 / 搜索的数据来自「查看缓存」：导出时 TIM 进程通过 `content://io.github.wlmosv_png.timchat.view/...`（`ViewSinkProvider`）把 `chats.tsv` 与 `chat_<id>.tsv` 写进本 App 的 `files/view/`

## 兼容 / 稳健性

- 深 / 浅色跟随系统（targetSdk 35 边到边：按 systemBars + cutout 留白；状态栏 / 导航栏随主题切换图标明暗）
- 字号随系统缩放（`Theme.boxPx()` 可伸缩容器，系统字体调大不裁字）
- 导出时 TIM 正在写库 → 解密副本偶尔读到撕裂页（`SQLITE_CORRUPT`）→ `quick_check` + 最多 3 次自动重试
- 导出时自动把 TIM 拉到前台（避免 ColorOS 冻结后台进程导致导出卡住）
- 防重复触发：同一时间只跑一个导出任务

## 项目结构

```
src/app/src/main/
    AndroidManifest.xml
    res/                     图标（adaptive icon，矢量渐变）、字符串
    resources/META-INF/xposed/   module.prop · scope.list · java_init.list
    assets/xposed_init
    java/io/github/wlmosv_png/timchat/
        TimChatModule.java   LibXposed API 102 入口：hook Application.attach，注册导出 / 入口广播
        TimEntry.java        TIM 内悬浮入口（拖动 / 点击 / 长按隐藏）
        ExportUi.java        导出时 TIM 内的进度卡
        DbCrypto.java        NTQQ DB 密钥推导 + 页解密
        Pb.java / MsgCodec.java   消息体解析 → 文本 / 分类
        Exporter.java        解密 → 查库 → 写查看缓存 + 导出各格式 → 传到 Download
        ExportConfig.java    导出配置 JSON
        ViewSinkProvider.java  App 端 ContentProvider（接收 TIM 进程写来的查看缓存）
        MainActivity.java    界面：会话 / 导出 / 关于
        Theme.java           外观单一出处（深浅色板、字号阶梯、圆角、ripple）
        FlowLayout.java      自动换行标签布局
build_dex.sh    (Linux)    javac + d8        → build/dex/classes.dex
build_res.sh    (Android)  aapt2 compile+link → build/res.apk
pack.sh         (Linux)    合包 + 4 字节对齐 + 签名 → build/timchat.apk
```

## 构建

依赖（用环境变量指定路径）：

| 变量 | 说明 |
|---|---|
| `ANDROID_JAR` | 任意 Android SDK 的 `android.jar`（API 35+） |
| `LIBXPOSED_JAR` | `libxposed-api-102.jar` |
| `D8_JAR` | Android build-tools 的 `d8.jar` |
| `APKSIGNER_JAR` | `apksigner.jar` |
| `AAPT2` / `AAPT2_LIB` | aarch64 版 aapt2 及其依赖库（在 Android 设备上跑 `build_res.sh` 用） |
| `KEYSTORE` / `KEYSTORE_PASS` / `KEY_ALIAS` | 自己的签名；默认读仓库外的 `keystore.jks` / `keystore.pass` |

```sh
# 1) dex（Linux / macOS）
ANDROID_JAR=... LIBXPOSED_JAR=... D8_JAR=... sh build_dex.sh
# 2) 资源（Android 设备，adb shell 里跑）
sh build_res.sh
# 3) 打包 + 签名
APKSIGNER_JAR=... sh pack.sh
```

版本号唯一来源：`src/app/src/main/resources/META-INF/xposed/module.prop`。
命令行触发导出（调试用）：

```sh
am broadcast -a io.github.wlmosv_png.timchat.action.EXPORT -p com.tencent.tim \
  --es cfg '{"formats":["txt"],"types":"all","chats":["87709706"]}'
```

## 隐私

不申请网络权限；不做任何上传 / 统计；只在「导出」时读取 TIM 的本地数据库，结果写到 `Download/TIMChatExport/` 与应用内 `files/view/` 缓存。详见 [PRIVACY.md](PRIVACY.md)。

## 声明

仅用于导出**你自己的** TIM 账号聊天记录。请勿用于他人设备或未经授权的数据。

## 更多项目（wlmosv-png）

| 项目 | 简介 |
|---|---|
| [WPAForge](https://github.com/wlmosv-png/wpaforge) | WPA / WPA2 密码审计与破解（需 Root）· 观测 / 审计 / 破解 / WPS / 局域网侦察 |
| [TGAutoSign](https://github.com/wlmosv-png/TGAutoSign) | Telegram 每日自动签到 · Xposed 模块 |
| [ScreenBox](https://github.com/wlmosv-png/ScreenBox) | Android 截图整理：本地 OCR 搜索、按内容归档 |
| [apk-index](https://github.com/wlmosv-png/apk-index) | 本地 APK / AAR / DEX 结构索引 + MCP Server |

## License

[GPL-3.0](LICENSE)
