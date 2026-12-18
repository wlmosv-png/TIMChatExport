# -*- coding: utf-8 -*-
"""把模块写进 LSPosed 的 modules_config.db（启用 + scope=com.tencent.tim）。
由 Termux python3 在 Android 宿主命名空间里运行：nsenter -t 1 -m -- python3 lspd_enable_module.py <pkg> <apk_path>"""
import sqlite3, sys

pkg = sys.argv[1]
apk = sys.argv[2]
db = '/data/adb/lspd/config/modules_config.db'
con = sqlite3.connect(db, timeout=10)
cur = con.cursor()

cur.execute("SELECT module_pkg_name, apk_path FROM modules WHERE module_pkg_name=?", (pkg,))
print('before:', cur.fetchall())

cur.execute("INSERT OR REPLACE INTO modules(module_pkg_name, apk_path) VALUES(?,?)", (pkg, apk))
cur.execute("INSERT OR REPLACE INTO modules_state(module_pkg_name, user_id, enabled, scope_request_blocked) VALUES(?,?,?,?)",
            (pkg, 0, 1, 0))
cur.execute("INSERT OR IGNORE INTO scope(module_pkg_name, app_pkg_name, user_id) VALUES(?,?,?)",
            (pkg, 'com.tencent.tim', 0))
con.commit()

print('after:',
      cur.execute("SELECT * FROM modules WHERE module_pkg_name=?", (pkg,)).fetchall(),
      cur.execute("SELECT * FROM modules_state WHERE module_pkg_name=?", (pkg,)).fetchall(),
      cur.execute("SELECT * FROM scope WHERE module_pkg_name=?", (pkg,)).fetchall())
con.close()
print('OK')
