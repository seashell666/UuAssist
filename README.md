# UU远程助手（UuAssist）

把「UU远程」里的受控电脑，变成手机桌面上的一个 1×1 开关。

已 root 的小米 11（Android 13 + Magisk + Vector/LSPosed）实测可用。

## 它解决什么问题

平时关一台家里的电脑，要在 UU远程里找到设备 → 进详情 → 点「更多」→ 点「关机」，四五步，还得等远程页面加载。
这个模块把这些动作搬到桌面：一个 1×1 小方块显示电脑开关机，点一下就能开机 / 关机 / 重启。

## 能做什么

- **桌面 1×1 方块**：黄圈白勾＝电脑开着，灰圈叉＝电脑关着，省略号＝正在执行；亮屏时每 5 秒探一次（局域网 TCP，不依赖 UU 在线状态）
- **点方块**：开机（网络唤醒 WOL）/ 关机 / 重启 / 去 UU 里控制；关机、重启后 5 秒内可在底部条上取消
- **长按 UU 里的设备卡片**：只按手指落点认出那台电脑，登记或编辑它的档案（显示名、局域网 IP），不会再自动往桌面钉方块
- **新拖出来的方块是「未绑定」**，点一下从名单里选一台电脑，从此这个方块就管它；菜单里可「换一台」或「解绑」
- **关机 / 重启** 由电脑端一个零依赖的 PowerShell 小服务执行；**开机** 由手机直接发 WOL 魔术包
- **长按按落点认卡片** 依赖一个只读 UU 窗口的无障碍服务（`UuA11yService`），安装后需在系统设置里开启一次；没开启时退化为「你按的是哪台电脑？」候选列表，不会默认抓第一台

## 结构

```
app/                         Android 模块（Kotlin）
  src/main/java/com/beike/uuassist/
    BindStore.kt             绑定 / 电脑档案 / 状态持久化（SharedPreferences + JSON）
    BindConfigActivity.kt    登记电脑 / 给方块选电脑
    UuA11yService.kt         只读 UU 窗口的无障碍服务：长按按落点认卡片
    PowerMenuActivity.kt     点方块弹出的四项菜单 + 5 秒取消条
    widget/UuAssistWidget.kt 1×1 桌面组件
    probe/                   局域网探测（3389/135/445/22）+ 前台服务 + 看门狗
    xposed/UuAssistXposed.kt 长按 UU 设备卡片 → 拉起登记窗
电脑端/
  server.ps1                 电脑上的电源小服务（HTTP 8765，带口令）
  安装-电源服务.bat           管理员双击安装（复制、防火墙、urlacl、计划任务、自检）
  卸载-电源服务.bat           卸载
  i.ps1                      在线一键安装
```

## 构建

```powershell
$env:JAVA_HOME='C:\windows软件编译\jdk17'
C:\Users\Administrator\.gradle\wrapper\dists\gradle-8.7-bin\bhs2wmbdwecv87pi65oeuq5iu\gradle-8.7\bin\gradle.bat -p . assembleDebug --no-daemon
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 安装

1. `adb install -r app-debug.apk`
2. Vector / LSPosed 里启用模块，作用域勾选「UU远程」
3. 给模块 root 权限（用于开机自启、桌面组件授权）
4. 系统设置 → 无障碍 → 开启「UU远程助手」（只读 UU 窗口，用于长按按落点认卡片；升级装新版后可能被系统关掉，需要再开一次）
5. 在受控电脑上以管理员运行 `电脑端\安装-电源服务.bat`（关机/重启需要）

## 电脑端服务接口

| 接口 | 作用 |
|---|---|
| `POST /ping` | 探活 |
| `POST /mac` | 返回本机网卡 MAC（用于 WOL） |
| `POST /off` | 5 秒后关机 |
| `POST /reboot` | 5 秒后重启 |
| `POST /abort` | 取消上面两个 |

都需要请求头 `X-Token`（默认口令在 `server.ps1` 顶部可改）。

## 已知限制

- 只在同一局域网内有效；手机不在家里 Wi-Fi 时，方块变暗显示最后一次状态，电源动作也发不出去
- 电脑要支持 WOL（BIOS 开 Wake-on-LAN、网卡属性勾「允许此设备唤醒计算机」），否则只能用物理电源键开机
- 判定开关机靠端口探测；如果电脑把 3389/135/445/22 全关了，会误判成关机
- MIUI 升级安装可能清掉桌面组件，重新从组件列表拖一个即可（绑定记录会保留）

## 版本

v0.3.5 — 方块成为唯一入口（未绑定点选电脑）、长按只登记档案并按落点认卡片、底部菜单替代大白框、电源请求全程后台、关机/重启 5 秒可取消、进行中省略号、换一台/解绑

v0.3.4 — 四项电源菜单、关机提示修复、关机状态识别修复
