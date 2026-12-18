# 隐私说明

TIM 聊天记录导出（`io.github.wlmosv_png.timchat`）只在本机工作：

- **不申请网络权限**，不做任何上传、统计、遥测或账号登录。
- 只读取 TIM 自己的本地数据库（`databases/nt_db/.../nt_msg.db`、`profile_info.db`、`group_info.db`）与自己应用目录里的文件。
- 导出结果只写到本机 `Download/TIMChatExport/`；应用内浏览用的查看缓存只放在本应用私有目录 `files/view/`。
- 查看缓存会在下次导出时更新；「关于」页的「清空本地缓存」可随时删除。
- 没有第三方 SDK。

如需验证：`AndroidManifest.xml` 中没有任何 `uses-permission`（含 INTERNET）。
