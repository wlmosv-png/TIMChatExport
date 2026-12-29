# 架构与数据格式

## 总体流程

```
TIM 主进程 (com.tencent.tim)
  TimChatModule.hook(Application.attach)
    ├─ 注册广播：EXPORT（带 cfg JSON）/ ENTRY（悬浮入口开关）
    ├─ TimEntry：主界面右侧悬浮「导出」胶囊
    └─ 收到 EXPORT → ExportUi 显示进度卡 → Exporter.run(后台线程)
          ├─ DbCrypto.decrypt  nt_msg.db        → cache/timchat/msg.db
          ├─ DbCrypto.decrypt  profile_info.db  → 名字表
          ├─ DbCrypto.decrypt  group_info.db    → 群名表
          ├─ 查询 c2c_msg_table / group_msg_table（SQLiteDatabase 只读）
          ├─ 写查看缓存 → content://io.github.wlmosv_png.timchat.view/...
          ├─ 写各格式文件到 cache/timchat/out/
          └─ MediaStore.Downloads → Download/TIMChatExport/
                └─ 广播 DONE → App 刷新「上次导出」结果

App 进程 (io.github.wlmosv_png.timchat)
  MainActivity：会话 / 导出 / 文件 / 关于 四页（底部导航）
    ├─ 读 files/view/chats.tsv 与 chat_<id>.tsv（应用内浏览 / 搜索）
    ├─ 读 files/view/media.tsv、export_info.tsv、exp/*（导出文件页与模块内查看器）
    ├─ 发 EXPORT / REFRESH 广播（先把 TIM 拉回前台）
    └─ 收 DONE 广播
  ViewSinkProvider（exported ContentProvider，authority io.github.wlmosv_png.timchat.view）
    └─ openFile 支持写：/chats.tsv、/chat/<id>、/media.tsv、/export_info.tsv、/exp/<name>、/media/<kind>/<name>
```

## nt_db 加密格式（TIM 4.1.0 实测）

| 项 | 值 |
|---|---|
| 账号 uid 来源 | `files/uid/<uin>###<uid>`（目录下唯一文件名） |
| `uid_hash` | `md5(uid)` |
| 数据库目录 | `databases/nt_db/nt_qq_<md5(uid_hash + "nt_kernel")>` |
| 文件头 | 1024 字节：偏移 0x20 起 `QQ_NT DB` + 4B 小端长度 + protobuf |
| `rand` | 文件头 protobuf 的 field 2（8 字符 ASCII） |
| 口令 | `md5(uid_hash + rand)`（32 位十六进制字符串） |
| 盐 | 文件偏移 1024 起 16 字节 |
| KDF | PBKDF2-HMAC-SHA512，4000 轮，32 字节 → AES-256 |
| 页大小 | 4096 |
| 页布局 | `密文(4096-48)` + `IV(16)` + `HMAC-SHA1(20)` + 填充(12) |
| 第 1 页 | 前 16 字节是盐（明文）；密文从页内偏移 16 开始；明文头为 `SQLite format 3\0` |
| 算法 | AES-256-CBC / NoPadding |

解密实现：`DbCrypto.java`（纯 Java，168 MB 约 1.5 s）。解密后写 `cache/timchat/msg.db` 临时明文库，并用 `PRAGMA quick_check` 检查一致性；若 TIM 正在写库导致读到撕裂页则自动重试（最多 3 次，间隔 0.7 s）。

## 表与列（nt_msg.db）

SQLite 表名 / 列名都是数字列号（NTQQ 的约定）。

**c2c_msg_table / group_msg_table** 常用列：

| 列 | 含义 |
|---|---|
| `[40001]` | 消息 ID（主键） |
| `[40020]` | 发送者 uid |
| `[40021]` | 会话 ID（私聊 = 对端 uid；群聊 = 群号） |
| `[40050]` | 时间戳（秒，UTC） |
| `[40011]` | 消息类型（见下表） |
| `[40012]` | 子类型 |
| `[40040]` | 发送方向（1 = 自己发的） |
| `[40093]` | 发送时昵称快照 |
| `[40800]` | 消息体 protobuf（BLOB） |
| `[40030]` / `[40033]` | 群内发送者 / 接收者（群聊） |

**profile_info_v6**（名字表）：`[1000]` uid、`[1002]` uin、`[20002]` 昵称、`[20009]` 备注。

**group_list**（群名）：`[60001]` 群号、`[60007]` 群名。

## 消息体 protobuf（`[40800]`）

外层 wrapper 里可以有多个 `40800` 子消息（例如引用 + 正文）。每个子消息 `45002` = 元素类型：

| 45002 | 含义 | 用到的字段 |
|---|---|---|
| 1 | 文本 | `45101` |
| 2 | 图片 | `45402` 文件名、`45405` 大小 |
| 3 | 文件 | `45402` 文件名 |
| 4 | 语音 | `45405` 时长(ms)、`45402` 文件名 |
| 5 | 视频 | `45402` 文件名 |
| 6 | QQ 经典表情 | `47602` 名字（如 `/呲牙`） |
| 7 | 引用回复 | `47423` 被引用的消息体 |
| 8 | 文件 或 引用 | `45402` 文件名为文件；否则 `47710` 为被引用的消息体 |
| 10 | 分享卡片 | `47901` JSON（`prompt` / `title` / `desc`） |
| 11 | 超级表情 | `80900` 文字 |
| 14 | markdown 文本 | `48701`（`[@某人](mqqapi://…)` 形式） |
| 16 | XML 卡片 | `48602`（取 `brief="…"`） |
| 17 | 卡片 / 按钮 | `48751 → 48753 → 48755` |
| 21 | 音视频通话 | `48157` 文本 |

`MsgCodec.category()` 归成 7 类：`text` / `media` / `file` / `sticker` / `card` / `call` / `other`，用于导出时的「内容」筛选。

## 查看缓存（App 内浏览 / 搜索）

TIM 进程通过 ContentProvider 写到 App 私有目录 `files/view/`：

- `chats.tsv`：每行
  ```
  <chatId>\t<group 0|1>\t<name>\t<count>\t<minTs>\t<maxTs>\t<preview>
  ```
- `chat_<id>.tsv`：每行
  ```
  <ts>\t<sender>\t<text>
  ```
  TSV 转义：`\` → `\\`，TAB → `\t`，LF → `\n`，CR → `\r`。

App 搜索时后台线程扫描全部 `chat_*.tsv`，命中按会话聚合（条数 + 第一条命中），点击会话时用命中的 `ts` 定位到消息列表中的那一行。

## 导出格式

- **TXT**：`HH:mm:ss  发言人：内容`，按天分隔（`——— 2026.12.19 ———`），末尾附 `—— 本次导出 N 条 ——`
- **Markdown**：`## 会话` / `### 日期` / `- \`时间\` **发言人**：内容`
- **HTML**：单文件，会话卡片列表 → 会话详情（hash 路由），`.row` / `.bubble` 气泡样式；媒体内嵌 `<img>` / `.vbox`（封面 + 播放按钮 + `<video>`）/ `<audio>`
- **JSON / JSONL**：`{chat, chatId, group, id, time, sender, category, text}`（媒体带 `media` 字段）
- **CSV**：`chat,chat_id,time,sender,type,text`（UTF-8 BOM）
- 媒体目录 `media/{image,video,voice,file}/`：语音 `.silk`/`.slk`/`.amr` → `.wav`（16-bit PCM），视频配 `*.thumb.jpg` 封面；MD5 去重；超过 1500 个打为 `TIMChatExport-media.zip`

### 查看缓存与导出索引（`files/view/`）

- `media.tsv`：`ts\tchat\tchatId\tsender\tkind\trel\tmissing\tsize\tdur\tw\th\tname\tmine`
- `export_info.tsv`：最近一次导出的时间 / 会话数 / 消息数 / 媒体数等
- `exp/`：导出文本副本（文件名索引在 `exp_files.tsv`），供模块内查看器打开；`/exp_clear` DELETE 清空

## 广播契约

| Action | 方向 | 额外字段 |
|---|---|---|
| `io.github.wlmosv_png.timchat.action.EXPORT` | App → TIM | `cfg`：`{"chats":[...|null],"from":0,"to":0,"types":"all|text|media|file","formats":["txt",...],"zip":false,"incremental":false,"media":false,"offline":false}` |
| `io.github.wlmosv_png.timchat.action.REFRESH` | App → TIM | 无（只刷新查看缓存 chats.tsv / chat_*.tsv，不写导出文件） |
| `io.github.wlmosv_png.timchat.action.ENTRY` | App → TIM | `visible`: true / false |
| `io.github.wlmosv_png.timchat.action.DONE` | TIM → App | `ok`, `msg`, `ms`, `type`（`refresh` 时为同步结果） |

## 兼容性注意

- 导出时 TIM 必须在前台（ColorOS 冻结后台进程 → 导出线程被挂起）。App 点「开始导出」时先用显式 `ComponentName(com.tencent.tim, com.tencent.mobileqq.activity.SplashActivity)` 拉 TIM 到前台，600ms 后再发 EXPORT。
- LSPosed 2.x 重装模块后需要到管理器把模块开关拨一次（或等十几秒到几十秒）才会对新进程生效。
- 全新安装后首次打开 App 前，`ViewSinkProvider` 可能处于 stopped 状态（`No content provider`）→ 导出仍正常，只是查看缓存写不进去（cached=0）；打开一次 App 后恢复正常。
- 若 TIM 数据库结构升级（字段号变化），需要对照本文件重新校准。
