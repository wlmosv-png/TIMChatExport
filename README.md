<p align="center">
  <img src="docs/banner.png" alt="TIMChatExport" width="100%">
</p>

<p align="center">
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-4C9AFF?style=flat-square"></a>
  <img alt="Platform" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="LSPosed" src="https://img.shields.io/badge/LSPosed-LibXposed%20API%20102-7B61FF?style=flat-square">
  <a href="https://github.com/wlmosv-png/TIMChatExport/releases"><img alt="Release" src="https://img.shields.io/github/v/release/wlmosv-png/TIMChatExport?style=flat-square&color=4C9AFF"></a>
  <img alt="Downloads" src="https://img.shields.io/github/downloads/wlmosv-png/TIMChatExport/total?style=flat-square&color=2EA043">
  <img alt="Network" src="https://img.shields.io/badge/network-none-2EA043?style=flat-square">
</p>

<p align="center">
  <b>TIM（com.tencent.tim）聊天记录导出 · LSPosed 模块</b><br>
  解密 TIM 本地数据库，在 App 里直接看、全文搜索，按会话 / 时间 / 内容 / 格式选择性导出（含图片·语音·视频·文件）。
</p>

---

## 特性

| | |
|---|---|
| **应用内直接看** | 会话列表（首字头像、群标记、最后消息预览、时间、条数）→ 聊天气泡详情（我右强调色、对方左卡片色、日期分隔、群聊显示发言人、长按复制、长会话分页） |
| **全文搜索** | 同时搜会话名与**全部消息内容**；命中会话按条数排前，显示命中片段与「N 处」；点进去直接**跳到那条消息** |
| **模块内查看器** | 导出的 `TXT` `Markdown` `HTML` `JSON` `JSONL` `CSV` 直接在 App 内打开：TXT 气泡排版（「我」靠右）、MD 块级渲染、JSON 卡片刻、CSV 等宽表格化；HTML 用内置 WebView 加载；都带页内搜索与字号调节 |
| **选择性导出** | 全部会话 / 多选指定会话（会话页「选择」或详情页「导出此会话」）；时间：全部 / 近 7 天 / 近 30 天 / 今年；内容：全部 / 仅文字 / 仅图片·视频·语音 / 仅文件 |
| **6 种格式 + ZIP** | `TXT` `Markdown` `HTML` `JSON` `JSONL` `CSV`，可多选；可打包为一个 `ZIP` |
| **媒体导出** | 可选「同时导出媒体」：图片 / 语音 / 视频 / 文件复制到 `media/`，HTML 里直接看图、播放视频与语音；语音转 WAV 可播；视频带封面与播放按钮；同文件按 MD5 去重；TIM 本地缺失的走 TIM 内核在线补全 |
| **增量导出** | 只导出上次之后的新消息并追加到已有文件，不再全量重写 |
| **TIM 内入口** | 主界面「导出」悬浮胶囊（可拖动、记住位置、长按隐藏）；导出时显示进度卡（进度条 + 滚动日志，可拖动/调行数/收起） |
| **深浅主题** | 跟随系统，可手动固定浅色 / 深色；系统字号放大不裁字 |
| **纯本机** | App 自身不申请网络权限（只有读导出的媒体文件用了存储/媒体权限）；不上传、不做统计 |

## 界面

底部导航栏 4 个页签（记住上次停留的页签）：

- **会话** — 会话卡片列表（首字头像 · 群标 · 最后消息预览 · 时间 · 条数）+ 搜索框；多选模式（「选择」→ 页头「取消 / 完成」）；点入看气泡详情（长按复制）
- **导出** — 范围 / 格式 / 时间 / 内容 / 其他 分组卡 + 主按钮 + 上次导出结果
- **文件** — 导出产物列表（类型徽标 · 名称 · 大小），按文件名与内容搜索；点开即在模块内查看
- **关于** — 版本、外观（跟随系统 / 浅色 / 深色）、TIM 内悬浮入口开关、导出位置说明、同步聊天列表、清空本地缓存、更多项目

## 安装

1. 从 [Releases](https://github.com/wlmosv-png/TIMChatExport/releases) 下载最新 `TIMChatExport-module-<版本>.apk` 并安装。
2. 打开 **LSPosed 管理器** → 模块 → 启用「TIM 聊天记录导出」→ 作用域勾选 **TIM**（`com.tencent.tim`，模块已声明静态作用域，一般会自动勾上）。
3. 重新打开 **TIM**（主进程存活即可）。
4. 打开「TIM 聊天记录导出」App。

要求：Android 8.0+（minSdk 26）· LSPosed（LibXposed API 102）· 适配 TIM 4.1.0（NTQQ 架构）。

## 使用

### 看 / 搜

- 「会话」页列出全部会话；顶部搜索框输入关键字，**会话名与消息内容一起搜**。
- 命中会话排前面：右侧显示「N 处」，下方显示命中片段；点进去会直接跳到那条消息。
- 点会话看聊天气泡详情；长按气泡复制；群聊显示发言人。
- 右上「选择」进入多选（全选 / 清空 / 导出所选）；「选择」模式下页头有「取消」与「完成」，返回键同样有效。
- 会话页右上「同步」只刷新会话/消息的查看数据（不写导出文件），TIM 没在跑会自动拉起。

> 应用内浏览与搜索用的是「查看缓存」：第一次安装后需要去「导出」页点一次「开始导出」，回来就能看 / 搜了。

### 看导出文件（模块内查看器）

「文件」页列出导出的产物（类型徽标 · 名称 · 大小）并可搜索；点开即进入模块内查看器：

- **TXT**：按聊天结构渲染（时间 / 发送者 / 正文分色，日期条，续行缩进，「我」靠右），带页内搜索与 A- / A+ 字号
- **Markdown**：标题 / 引用 / 列表 / 代码块 / 分隔线 / 行内格式；消息行按气泡排布
- **JSON / JSONL**：每条记录一张卡片，字段按类型着色
- **CSV**：等宽表格化视图（行号、字段分色、表头框线）
- **HTML**：内置 WebView 加载，`media/` 下的图片 / 视频 / 语音直接显示
- 查看器里的搜索、时间筛选、字号只影响模块内显示，不改动导出文件本身

### 导出

「导出」页：

1. **范围**：全部会话，或已选 N 个会话（「选择会话 ›」回到会话页多选）
2. **格式**（可多选）：TXT 文本 / Markdown / HTML 网页 / JSON / JSONL / CSV 表格 —— 严格按所选输出
3. **时间范围**：全部 / 近 7 天 / 近 30 天 / 今年
4. **内容**：全部内容 / 仅文字 / 仅图片·视频·语音 / 仅文件
5. **其他**：打包为 ZIP / 同时导出媒体 / 增量导出 / 在线补全缺失媒体
6. 点 **开始导出**

导出时会把 TIM 拉到前台（ColorOS 等系统会冻结后台进程），TIM 界面显示进度卡（进度条 + 阶段日志），完成后 Toast 提示，回到 App 会显示「✓ 上次导出：…」。导出结束会清掉上次遗留的旧文件。

「文件」页列出导出产物；点开即可在模块内查看：TXT / Markdown / JSON / JSONL / CSV 走内置文本查看器，HTML 走内置 WebView（页面里的图片 / 视频 / 语音从 MediaStore 取，需要媒体权限时按提示授予）。

### 输出位置

```
内部存储/Download/TIMChatExport/
├── TIMChatExport.txt / .md / .html / .json / .jsonl / .csv   按所选格式生成
├── chats/
│   └── 01_会话名.txt …                                       每个会话一份（勾 TXT 时）
├── media/
│   ├── image/ video/ voice/ file/                            同时导出媒体时生成
│   ├── voice/*.wav                                           … 语音已转为可播放 WAV
│   └── video/*.mp4 · *.thumb.jpg                             视频及其封面缩略图
├── TIMChatExport-media.zip                                   媒体过多时合并为一个压缩包
└── TIMChatExport-YYYYMMDD-HHmmss.zip                        勾打包时生成
```

- **HTML**：单文件，先显示会话卡片列表、点入看消息（hash 路由），带深色气泡样式，浏览器直接打开
- **JSON / JSONL**：每条 `chat, chatId, group, id, time, sender, category, text`（媒体带 `media` 字段）
- **CSV**：`chat, chat_id, time, sender, type, text`（带 BOM，Excel 直接打开；标准 CSV 不做模块内美化）
- **增量导出**：只导出上次之后的新消息并追加进已有文件（TXT / MD / HTML / JSON / JSONL / CSV）
- 下次导出会清掉上次遗留、本次未产出的旧文件（只清 `Download/TIMChatExport/` 自己的）

## 导出格式

| 格式 | 文件 | 说明 |
|---|---|---|
| TXT | `TIMChatExport.txt`（可选 `chats/NN_名称.txt`） | 纯文本，`HH:mm:ss  发言人：内容`，按天分隔；媒体行带 `[kind: path]` 标注 |
| Markdown | `TIMChatExport.md` | `## 会话` / `### 日期` / 列表行 |
| HTML | `TIMChatExport.html` | 单文件，会话卡片列表 + 气泡样式；导出媒体时内嵌图片 / 视频封面 / 音频 |
| JSON | `TIMChatExport.json` | 对象数组 |
| JSONL | `TIMChatExport.jsonl` | 每行一个 JSON 对象 |
| CSV | `TIMChatExport.csv` | UTF-8 BOM，Excel 可直接打开 |

媒体导出时 `media/voice/` 里的语音为 16-bit PCM WAV；视频带封面缩略图（`*.thumb.jpg`）；同一媒体按 MD5 去重只存一份。

`category` 取值：`text` / `media` / `file` / `sticker` / `card` / `call` / `other`。

## 工作原理

- TIM 4.x 的 `databases/nt_db/nt_qq_<hash>/nt_msg.db` 是 SQLCipher 4 加密变体：
  - `files/uid/<uin>###<uid>` → `uid_hash = md5(uid)`，目录名 = `md5(uid_hash + "nt_kernel")`
  - 文件头 1024 字节：`QQ_NT DB` + 4 字节小端长度 + protobuf（field 2 = 8 字符 `rand`）
  - 口令 = `md5(uid_hash + rand)`；`PBKDF2-HMAC-SHA512(口令, 盐=偏移 1024 起 16B, 4000 轮)` → AES-256
  - 每页 4096：密文 + `[IV16][HMAC-SHA1 20 + 12 填充]`；第 1 页跳过 16 字节盐
- 纯 Java 解密（`DbCrypto`，168 MB 约 1.5 s），写临时明文 SQLite 只读查询；解密后先 `PRAGMA quick_check`，若恰好读到 TIM 写库中途的撕裂页会自动重试
- 消息体（`[40800]` 列的 protobuf 树）由 `Pb` + `MsgCodec` 转成文本：文本 / 图片 / 文件 / 语音 / 视频 / QQ 表情 / 引用 / 分享 / 超表情 / markdown / 卡片 / 通话
- 名字：`profile_info.db` 的 `profile_info_v6`；群名：`group_info.db` 的 `group_list`
- 查看缓存：导出时 TIM 进程通过 `content://io.github.wlmosv_png.timchat.view/...`（`ViewSinkProvider`）把 `chats.tsv`、`chat_<id>.tsv`、`media.tsv`、`export_info.tsv` 与导出文本副本（`exp/`）写进本 App 的 `files/view/`
- 媒体：`MediaResolver` 在 TIM 的缩略图 / 语音 / 视频 / 文件缓存里按 MD5 或路径匹配（图片 45406、语音 45403、视频 45004、文件 45403）；找不到时由 `NtMedia` 走 TIM 内核（QQNT 的 `getRichMediaElement`）下载补齐
- 语音：`VoiceDec` 把 TIM 的 `.silk` / `.slk` 用同进程的 `SilkCodecWrapper` 解码、`.amr` 用系统 MediaCodec 解码，输出 16-bit PCM WAV
- 导出的 HTML 中视频带封面缩略图（`<video>` 首帧）与自绘播放按钮，按真实宽高比显示

更细的字段对照见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 兼容 / 稳健性

- 深 / 浅色跟随系统（targetSdk 35 边到边：按 systemBars + cutout 留白；状态栏 / 导航栏随主题切换图标明暗）
- 字号随系统缩放（`Theme.boxPx()` 可伸缩容器）
- 导出时 TIM 正在写库 → 解密副本偶尔读到撕裂页（`SQLITE_CORRUPT`）→ `quick_check` + 最多 3 次自动重试
- 导出时自动把 TIM 拉到前台（避免 ColorOS 冻结后台进程导致导出卡住）
- 同一时间只跑一个导出任务；导出进度与日志实时显示在 TIM 的进度卡上
- 媒体数量很大时（>1500）自动打成 `TIMChatExport-media.zip`，避免几千次 MediaStore 写入；媒体按 MD5 去重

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
# 3) 打包 + 4 字节对齐 + 签名
APKSIGNER_JAR=... sh pack.sh
```

版本号唯一来源：`src/app/src/main/resources/META-INF/xposed/module.prop`。

命令行触发导出（调试用）：

```sh
am broadcast -a io.github.wlmosv_png.timchat.action.EXPORT -p com.tencent.tim \
  --es cfg '{"formats":["txt"],"types":"all","chats":["87709706"]}'
```

## 项目结构

```
src/app/src/main/
├── AndroidManifest.xml
├── res/                     图标（adaptive icon：PNG 前景 + 矢量背景 + 各密度 legacy PNG）、字符串
├── resources/META-INF/xposed/   module.prop · scope.list · java_init.list
├── assets/xposed_init
└── java/io/github/wlmosv_png/timchat/
    ├── TimChatModule.java   LibXposed API 102 入口：hook Application.attach，注册广播
    ├── TimEntry.java        TIM 内悬浮入口（拖动 / 点击 / 长按隐藏）
    ├── ExportUi.java        导出时 TIM 内的进度卡
    ├── DbCrypto.java        NTQQ DB 密钥推导 + 页解密
    ├── Pb.java              极简 protobuf 读取
    ├── MsgCodec.java        消息体 → 文本 / 分类
    ├── Exporter.java        解密 → 查库 → 写查看缓存 + 导出各格式 → 传到 Download
    ├── ExportConfig.java    导出配置 JSON
    ├── MediaResolver.java   媒体附件解析（缓存查找 + MD5 去重）
    ├── NtMedia.java         媒体缺失时走 TIM 内核在线下载补齐
    ├── VoiceDec.java        语音解码（silk / amr → WAV）
    ├── ViewSinkProvider.java  App 端 ContentProvider（接收查看缓存与导出副本）
    ├── MainActivity.java    界面：会话 / 导出 / 文件 / 关于 + 模块内查看器（TXT/MD/JSON/CSV/HTML）
    ├── Theme.java           外观单一出处（深浅色板、字号阶梯、圆角、ripple）
    └── FlowLayout.java      自动换行标签布局
build_dex.sh    (Linux)    javac + d8            → build/dex/classes.dex
build_res.sh    (Android)  aapt2 compile + link  → build/res.apk
pack.sh         (Linux)    合包 + 对齐 + 签名     → build/timchat.apk
scripts/        调试用脚本（直接写 LSPosed 配置）
docs/           图标、banner、架构说明
```

## 隐私

App 自身不申请网络权限（`AndroidManifest.xml` 里没有任何 `INTERNET`）；不做任何上传 / 统计 / 登录。只读取 TIM 的本地数据库与 TIM 自己的媒体缓存，结果写到 `Download/TIMChatExport/` 与应用内 `files/view/` 缓存。「同时导出媒体」开启「在线补全」时，缺失的媒体是借 TIM 内核自身向腾讯下载的（与 TIM 自己打开聊天时同一链路），模块本身不联网。详见 [PRIVACY.md](PRIVACY.md)。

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

[GPL-3.0](LICENSE) © wlmosv-png
