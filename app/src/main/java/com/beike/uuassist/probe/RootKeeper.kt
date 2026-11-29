package com.beike.uuassist.probe

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 有 root 时的保活补丁（这台小米 11 装了 Magisk）。没有 root 就静默跳过，不影响其它功能。
 *
 * 1. 告诉系统「这个 App 可以在后台跑」（appops），别被省电策略拦住前台服务。
 * 2. 加进系统休眠白名单（deviceidle whitelist），灭屏时定时器不被冻结得太死。
 * 3. 往 Magisk 的 service.d 放一个开机脚本：开机后以 root 身份直接拉起探测服务，
 *    绕开 MIUI「自启动」权限——用户不用去安全中心手动开。
 */
object RootKeeper {

    private const val TAG = "UuAssist"
    private const val BOOT_SCRIPT = "/data/adb/service.d/uuassist.sh"
    // 看门狗放 /data/local/tmp：App 的 su 能读写执行；/data/adb 在部分 Magisk/KernelSU
      // 环境下被 SELinux 挡住，会出现“脚本在、却起不来”的假保活。
    private const val WATCH_SCRIPT = "/data/local/tmp/uuassist_watch.sh"
    private const val WATCH_UP_SCRIPT = "/data/local/tmp/uuassist_watch_up.sh"
    private const val SCRIPT_MARK = "# uuassist-boot v7"
    private const val WATCH_MARK = "# uuassist-watch v5"
    private const val WATCH_UP_MARK = "# uuassist-watch-up v4"
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "uu-root").apply { isDaemon = true } }
    @Volatile private var applied = false

    fun applyAsync(ctx: Context) {
        if (applied) return
        applied = true
        val pkg = ctx.packageName
        pool.execute {
            runCatching {
                su("appops set $pkg RUN_ANY_IN_BACKGROUND allow")
                su("appops set $pkg RUN_IN_BACKGROUND allow")
                su("dumpsys deviceidle whitelist +$pkg")
                // 通知权限：有 root 直接给，省得弹窗打断绑定流程；没 root 前台服务照样跑，只是通知不显示
                su("pm grant $pkg android.permission.POST_NOTIFICATIONS")
                ensureBootScript()
                // 服务每次起来都顺手确认看门狗在跑（幂等，已在跑就直接退出）
                startWatchDetached()
            }.onFailure { Log.w(TAG, "root keeper err: ${it.message}") }
        }
    }

    /** 执行一条 su 命令，返回是否成功（exit 0） */
    fun su(cmd: String, timeoutSec: Long = 8): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val ok = p.waitFor(timeoutSec, TimeUnit.SECONDS) && p.exitValue() == 0
            p.destroy()
            ok
        } catch (e: Exception) {
            false
        }
    }

    /** 起看门狗：不等它退出，也不主动杀（它只是 setsid 一个后台循环，几秒就返回） */
    private fun startWatchDetached() {
        try {
            ProcessBuilder("su", "-c", "/system/bin/sh /data/local/tmp/uuassist_watch_up.sh").start()
        } catch (e: Exception) {
            Log.w(TAG, "watch spawn err: ${e.message}")
        }
    }

    private fun scriptBody(): String {
        val d = { "${'$'}" }
        return listOf(
            "#!/system/bin/sh",
            SCRIPT_MARK,
            "# UU远程助手：开机后自动拉起局域网探测服务（MIUI 不给自启动权限也能起）",
            "export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/magisk",
            "LOG=/data/local/tmp/uuassist_boot.log",
            "{",
            "  echo \"=== \"${d()}(date '+%F %T')\" start ===\"",
            "  n=0",
            "  while [ \"${d()}(getprop sys.boot_completed)\" != \"1\" ] && [ \"${d()}n\" -lt 120 ]; do sleep 2; n=${d()}((n+1)); done",
            "  echo \"boot_completed=\"${d()}(getprop sys.boot_completed)\" loops=\"${d()}n\" at \"${d()}(date '+%T')\"\"",
            "  sleep 6",
            "  echo \"pm: \"${d()}(/system/bin/pm path com.beike.uuassist 2>&1)\"\"",
            "  i=0",
            "  while [ \"${d()}i\" -lt 4 ]; do",
            "    i=${d()}((i+1))",
            "    out=${d()}(/system/bin/am start-foreground-service --user 0 -n com.beike.uuassist/.probe.ProbeService 2>&1)",
            "    echo \"try\"${d()}i\" at \"${d()}(date '+%T')\" ret=\"${d()}?\" out=\"${d()}out\"\"",
            "    sleep 5",
            "    if /system/bin/ps -A 2>/dev/null | grep -q '[c]om.beike.uuassist'; then echo \"process alive after try \"${d()}i; break; fi",
            "  done",
            "  # 看门狗：MIUI 杀后台后 60 秒内把服务拉回来",
            "  [ -f /data/local/tmp/uuassist_watch_up.sh ] && /system/bin/sh /data/local/tmp/uuassist_watch_up.sh",
            "  echo \"=== end \"${d()}(date '+%F %T')\" ===\"",
            "} >> \"${d()}LOG\" 2>&1"
        ).joinToString("\n") + "\n"
    }

    private fun watchUpBody(): String {
        val d = { "${'$'}" }
        return listOf(
            "#!/system/bin/sh",
            WATCH_UP_MARK,
            "# 幂等启动看门狗：已经在跑就什么都不做",
            "export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/magisk",
            "PIDF=/data/local/tmp/uuassist_watch.pid",
            "OLD=${d()}(cat ${d()}PIDF 2>/dev/null)",
            "if [ -n \"${d()}OLD\" ] && kill -0 \"${d()}OLD\" 2>/dev/null && grep -q 'uuassist_watch.sh' /proc/${d()}OLD/cmdline 2>/dev/null; then",
            "  exit 0",
            "fi",
            "rm -f ${d()}PIDF",
            "setsid /system/bin/sh /data/local/tmp/uuassist_watch.sh </dev/null >/dev/null 2>&1 &",
            "sleep 1"
        ).joinToString("\n") + "\n"
    }

    private fun watchBody(): String {
        val d = { "${'$'}" }
        return listOf(
            "#!/system/bin/sh",
            WATCH_MARK,
            "# 看门狗：每 60 秒看一次探测服务还在不在，不在就拉起来（MIUI 会杀后台）",
            "export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/magisk",
            "LOG=/data/local/tmp/uuassist_watch.log",
            "PIDF=/data/local/tmp/uuassist_watch.pid",
            "OLD=${d()}(cat ${d()}PIDF 2>/dev/null)",
            "if [ -n \"${d()}OLD\" ] && [ \"${d()}OLD\" != \"${d()}${d()}\" ] && kill -0 \"${d()}OLD\" 2>/dev/null && grep -q 'uuassist_watch.sh' /proc/${d()}OLD/cmdline 2>/dev/null; then exit 0; fi",
            "rm -f ${d()}PIDF",
            "echo ${d()}${d()} > ${d()}PIDF",
            "while true; do",
            "  sleep 60",
            "  if ! /system/bin/ps -A 2>/dev/null | grep -q '[c]om.beike.uuassist'; then",
            "    echo \"${d()}(date '+%F %T')\" dead -> start >> ${d()}LOG",
            "    /system/bin/am start-foreground-service --user 0 -n com.beike.uuassist/.probe.ProbeService >> ${d()}LOG 2>&1",
            "    sleep 5",
            "    echo \"${d()}(date '+%T')\" after start: \"${d()}(/system/bin/ps -A 2>/dev/null | grep -c '[c]om.beike.uuassist')\" >> ${d()}LOG",
            "  fi",
            "done"
        ).joinToString("\n") + "\n"
    }

    /** 一次 su 会话里把内容写到指定文件（cat 从 stdin 读，避免命令行引号问题） */
    private fun writeAsRoot(path: String, body: String): Boolean {
        return try {
            val dir = path.substringBeforeLast('/')
            val p = ProcessBuilder("su", "-c", "mkdir -p $dir && cat > $path && chmod 755 $path")
                .redirectErrorStream(true).start()
            p.outputStream.use { it.write(body.toByteArray()) }
            val r = p.waitFor(8, TimeUnit.SECONDS) && p.exitValue() == 0
            p.destroy()
            r
        } catch (e: Exception) {
            false
        }
    }

    private fun ensureBootScript(): Boolean {
        // 看门狗：被杀后自动拉回服务
        val watchOk = su("grep -q -F '$WATCH_MARK' $WATCH_SCRIPT 2>/dev/null", 4) ||
            writeAsRoot(WATCH_SCRIPT, watchBody())
        val upOk = su("grep -q -F '$WATCH_UP_MARK' $WATCH_UP_SCRIPT 2>/dev/null", 4) ||
            writeAsRoot(WATCH_UP_SCRIPT, watchUpBody())
        Log.i(TAG, "watch script ${if (watchOk) "ok" else "FAILED"}, up ${if (upOk) "ok" else "FAILED"}")

        val body = scriptBody()
        val exists = su("grep -q -F '$SCRIPT_MARK' $BOOT_SCRIPT 2>/dev/null", 4)
        val ok = exists || writeAsRoot(BOOT_SCRIPT, body)
        Log.i(TAG, "boot script ${if (ok) "installed" else "FAILED"}")
        return ok
    }
}
