# 隐私说明

TIM 聊天记录导出（`io.github.wlmosv_png.timchat`）只在本机工作：

- **App 自身不申请网络权限**，不做任何上传、统计、遥测或账号登录。
- 只读取 TIM 自己的本地数据库（`databases/nt_db/.../nt_msg.db`、`profile_info.db`、`group_info.db`）与 TIM 的媒体缓存，以及自己应用目录里的文件。
- 申请了读取媒体文件的权限（`READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` / `READ_MEDIA_AUDIO`，Android 12 及以下为 `READ_EXTERNAL_STORAGE`），仅用于在模块内查看导出到 `Download/TIMChatExport/media/` 的图片、视频与语音。
- 导出结果只写到本机 `Download/TIMChatExport/`；应用内浏览用的查看缓存只放在本应用私有目录 `files/view/`。
- 勾选「同时导出媒体」且未关闭「在线补全」时，TIM 本地缺失的媒体会借 **TIM 内核自身的下载链路**（与 TIM 打开聊天时相同）从腾讯下载——模块本身不发起任何网络请求。关闭该选项即只导出本地已有媒体。
- 查看缓存会在下次导出时更新；「关于」页的「清空本地缓存」可随时删除。
- 没有第三方 SDK。

如需验证：`AndroidManifest.xml` 中没有任何 `INTERNET` 权限。
