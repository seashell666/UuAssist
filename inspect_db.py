import sqlite3, os, glob
d = os.path.join(os.environ["TEMP"], "lspddb", "modules_config.db")
c = sqlite3.connect(d)
print("tables:", [r[0] for r in c.execute("select name from sqlite_master where type='table'")])
for pkg in ("com.beike.daytally", "com.beike.uuassist"):
    print("== module", pkg)
    rows = c.execute("select mid,module_pkg_name,apk_path,enabled,auto_include from modules where module_pkg_name=?", (pkg,)).fetchall()
    print(rows)
    for (mid,) in c.execute("select mid from modules where module_pkg_name=?", (pkg,)).fetchall():
        print("scope:", c.execute("select app_pkg_name,user_id from scope where mid=?", (mid,)).fetchall())
print("== all enabled modules ==")
for r in c.execute("select mid,module_pkg_name,enabled from modules where enabled=1").fetchall():
    print(r)
