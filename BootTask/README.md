# 开机任务（BootTask）—— 开机事件触发动作的独立 App

从 CarLife 车机端「开机自启」功能反向分析而来，做成一个**独立、通用**的开机事件自动化工具。

- 包名：`com.boottask`
- 最低版本：Android 2.2（API 8，实际按 4.4 编写）—— 兼容一切 4.x，**包括 4.4.2 车机**
- 构建方式：v1.6 起全部 Java/D8 + apktool 合并进单 dex（`build.sh` Linux / `build_win.sh` Windows，v1.6.26 起类清单已改 glob）
- 成品：`dist/BootTask_v1.6.80.apk`（**纯 v1 签名**，SHA-1 摘要，无 v2/v3 签名块）——**唯一交付包**；
  历史 `-system.apk` 变体（平台 testkey + `sharedUserId=android.uid.system`）**已废弃**：车机固件平台签名与 AOSP testkey 不同，实测装不上（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`），别再折腾；历史版本同目录留档
- **v1.6.28 起文件功能已整体拆出**：文件管理 / 扫码传 APK / 卸载软件 → 独立 App
  「车机文件管家」（`FileMgr/`，包名 `com.carfiles`），本 App 不再含文件功能

### v1.6.80（下载日志自动带上亿连 native ECSDK.log）

- `YilianLogCollector` 新增 `/sdcard/logger/ECSDK.log` 尾部采集，输出到
  `files/log/yilian_ecsdk_tail.txt`，随「下载日志」与 `/all.zip` 一起带回。
- 每次最多取末尾 **8MB**；源文件不足 8MB 时收全文。诊断快照会记录源文件是否截断、
  实际采集大小与失败原因，旧文件不会被半截写入覆盖。
- 读取顺序为 **App 直读 → `su -c tail` 兜底**。该文件在车机上实测为
  `-rw-rw---- root sdcard_r`（0640），并非所有人可读；BootTask 已能读取同权限的
  `logs_*.csv`，因此正常走 Android 4.4 外部存储/FUSE 权限路径，root 仅作兜底。
- Manifest 显式补充 `READ_EXTERNAL_STORAGE`；versionCode 96。

### v1.6.75（热点就绪门 + 轮询日志随日志下载带回）

- **`boot_hotspot.sh` 的 `settle()` 改为就绪门 gate**：不再死等到 `up>=90`，改为每 2 秒
  采样 `wifi_on` / `wlan.driver.status` / supplicant，连续 2 次就绪立即开工
  （快路径：wifi 关且无 supplicant；正常：drv=ok 且 supplicant 在；降级：ROM 无 drv
  属性但 supplicant 在）。90 秒只剩硬顶语义，180 秒绝对超时保留——监控永不判死热点。
- **gate 轮询样本落 `/data/local/hotspot/gate.log`**（一行一采样：up/wifi_on/drv/supp/ready），
  `LogHttpServer.refreshFiles` 新增枚举 `/data/local/hotspot`（仅 `com.boottask` 包生效，
  CarLife 侧不变），`boot.log`+`gate.log` 随「下载日志」和 `/all.zip` 一键带回。
  脚本侧 `umask 022` + `chmod 644`，保证 App 非 root 可读。
- 六场景干跑通过：fast / init-done / supp-only / hard-cap / abs-timeout / 抖动重置。

### v1.6.74（开机热点提速 + 覆盖安装保留全部规则设置）

- **去掉双重固定等待**：热点规则 `delay 90→0`，BOOT_COMPLETED 后立即连接本机 adbd；
  未监听时每 2 秒重试（原 8 秒），150 秒总兜底不变；`boot_hotspot.sh` 的
  `SETTLE_UP 150→90`。旧实测链路中固定等待约 106 秒，真正开 AP 约 24 秒，
  本版目标为 BOOT_COMPLETED 后约 40~70 秒可用，需车机冷启动复测确认。
- **旧规则原地迁移**：`BootReceiver` 启动规则引擎前调用 `HotspotAuto.prepareAtBoot`，
  只把热点规则的 `delay` 改为 0；`enabled`、命令、其他规则及其他 prefs 均不改。
- **部署不再清空规则**：`inject_rule.sh` 先读取旧 JSON 列表，只更新匹配的热点项，
  不再整份覆盖成单条规则；`install_apk.sh` 在安装前快照全部 `shared_prefs`，
  安装后逐文件 MD5 校验，异常时自动恢复并回读确认。正常同签名 `install -r` 本身即保留数据。

### v1.6.64（WiFi 闸门：息屏关 WiFi，亮屏 3s 后开）

**动机**：用户接着问「监听亮屏事件，亮屏了打开 WiFi，息屏了关闭 WiFi，不用 root 吧？」
——可以。`CHANGE_WIFI_STATE` 是普通权限，`WifiManager.setWifiEnabled` 在 4.4 上普通 App
直接可调，不用系统签名。

**实现**（与 v1.6.63 蓝牙闸门同一套路，代码合进一个 `BtGateService`）：
- 新增 `WifiGate`（开关+动作）；
- `BOOT_COMPLETED` → 关 WiFi；`SCREEN_OFF` → 立刻关 WiFi；`USER_PRESENT`（解锁）→ 忽略；
- `SCREEN_ON` → 延迟 3 秒开 WiFi（3 秒内又熄屏则跳过）；
- 主界面「设备」卡新增第二颗按钮「WiFi：息屏关、亮屏开（已开/已关）」+ 状态行，
  开关存 `SharedPreferences(wifigate)`，默认开；
- 诊断快照追加 `【WiFi 闸门】` 行，日志落 `files/log/wifigate.txt`。

**代价（如实说明）**：关 WiFi 会顺带拆掉 P2P 组（`p2p0`）和热点 AP——熄屏/解锁阶段
本来也用不了直连，亮屏后 WiFi 打开系统会重建组；开热点时 `setWifiEnabled(false)`
可能被忽略，日志里会如实记「热点开着时可能被忽略」。

**验证**：构建 0 error；dex 含 `WifiGate/WiFi 闸门/息屏关`；versionCode 80。**实机待验**：
熄屏后 WiFi 应关，亮屏 3s 后应开；下载日志里 `wifigate.txt` 有记录。

### v1.6.63（蓝牙闸门：解锁/熄屏不打开，点火亮屏 3s 后才开）

**动机**：用户要求「汽车解锁之后蓝牙就打开了，能把这个关一下吗？就是只有点火之后，
车机亮屏之后再打开蓝牙」——蓝牙在解锁阶段开着，白占 2.4GHz，也白连（车还没点火，
开着蓝牙没事干，还容易在直连时与 WLAN 抢射频）。

**实现**（普通 App 就能做，无需 root，`BLUETOOTH_ADMIN` 普通权限）：
- 新增 `BtGate`（开关+动作）+ `BtGateService`（常驻监听，`START_STICKY`，动态注册
  `SCREEN_ON`/`SCREEN_OFF`/`USER_PRESENT`，4.4 上 manifest 注册不稳定故走动态）；
- `BOOT_COMPLETED` → `BootAudioReceiver` 拉起 `BtGateService` + 立刻关蓝牙；
- `SCREEN_OFF` → 立刻关蓝牙；`USER_PRESENT`（解锁）→ 故意忽略，只记日志；
- `SCREEN_ON`（点火+亮屏）→ 延迟 3 秒后开蓝牙（等系统稳住），3 秒内又熄屏则跳过；
- 主界面「设备」卡新增按钮「蓝牙：只在点火亮屏后开（已开/已关）」+ 状态行，
  开关存 `SharedPreferences(btgate)`，默认开（用户这次点名要它）；
- 诊断快照「功能开关与运行状态」段追加 `【蓝牙闸门】` 行，日志落 `files/log/btgate.txt`。

**如实边界**：本闸门只控制 **Android 层 `BluetoothAdapter`**（`bluetooth_on` 开关）。
车机还有一层 **厂商蓝牙栈 svbt/svbtmanager**（`com.desay_svautomotive.svbt*`），手机直连车载
电话/音乐走那层，不走 `BluetoothAdapter`——普通 App 关不掉那层，需要 root/adb 禁 svbt 自启。
诊断里 `getDefaultAdapter()=null` / `disable() 返回 true 但 isEnabled 仍 true` 这两种就是
厂商桩顶住的指征，日志已如实记录。

**与其他闸门的关系**：`LowRateFix`/`P2pGuard` 的 btGuard（直连活跃时压蓝牙）是独立闸门，
两边一起开会打架（P2pGuard 每 8s 压回去）。本闸门默认开，P2pGuard 的 btGuard 按需再开。

**验证**：构建 0 error；dex 含 `BtGate/BtGateService/蓝牙闸门/点火亮屏`；manifest 含
`BtGateService`；versionCode 79。**实机待验**：普通装开主界面，设备卡应看到闸门按钮+状态行；
解锁（埋屏状态）后蓝牙应关，点火亮屏 3s 后蓝牙应开；下载日志里 `btgate.txt` 与「蓝牙闸门」段
应有解锁忽略/亮屏延迟开/熄屏关三条记录。

### v1.6.62（普通安装看不到的按钮直接藏起来）

**动机**：用户反馈——普通权限的 App 干不了的事，按钮不能留在那误导人。
车机普通安装既没 `WRITE_SECURE_SETTINGS` 也没 `CHANGE_COMPONENT_ENABLED_STATE`，
只有两个能露面的操作：开机规则（纯用户态）、热点检测（`setWifiApEnabled` 普通 App 就能反射）。
其余需要系统权限的按钮全部隐藏，不再弹“提示再点不做”的小黑框。

| 界面 | 普通权限 | 系统 App/`uid=1000` |
|---|---|---|
| **无线 ADB 状态横幅**（主界面顶部） | **隐藏**——装了普通版看只会是“检测中…→未授权”，没意义 | 显示 `无线 ADB：已开启（5555，永久生效）` |
| **禁用开机自启软件** 按钮（系统卡） | **隐藏**——没 `CHANGE_COMPONENT_ENABLED_STATE` 是空谈 | 显示，点进去能勾选禁用 |
| **检测车机能否开热点** 按钮 | 保留（普通 App 就能测驱动有没有装出来） | 保留 |
| **禁用开机自启软件** 页内 | 顶部改为一行人话+隐藏“选择要禁用/全部恢复启用”两个按钮 | 正常 |
| 下载日志 / 添加规则 / 声音 / 按键 / 重启亿连 | 全部保留 | 全部保留 |

实现细节：
- `MainActivity.refreshSystemUi` 开头直接读 `SystemTools.hasSecureSettings(this)`：
  无权限 → `adbBanner.setVisibility(GONE)` + 只调 `applySystemCardVisibility()`，不再跑后台线程；
  有权限才起 `adb-ensure` 线程、写 `adb_wifi_enabled=1`、显示“已自动开启（5555，永久生效）”。
- `applySystemCardVisibility()`：读 `hasChangeEnabledState()`，`false` → `pkgManageButton.GONE`；
  热点检测按钮无条件 `VISIBLE`，系统卡片一直留。
- 点 `pkgManageButton` 的逻辑额外加了守门：万一被残旧包引用到运行时都要再核一次权限，
  直接 Toast “需要系统 App 权限（CHANGE_COMPONENT_ENABLED_STATE）” 退出，不进禁用页。
- `PackageEnableActivity`：两个按钮 `pickBtn`/`restoreBtn` 在 `refreshUi()` 尾巴里按权限 GONE/VISIBLE；
  无权限时 `list` 改写成一句“普通安装拿不到 …”（不让残留的“已禁用 N 个”字样误导人）；
  顶部 hint 文案去掉“普通安装点了只会提示”那句（没按钮了就别再提了）。

构建 0 error；普通版 `BootTask_v1.6.62.apk`（vc 78，sha256 `4c798c69…6d84`）；**实机待验**：
普通装打开主界面不应看到“无线 ADB”横幅和“禁用开机自启软件”按钮；“检测车机能否开热点”仍在；
点入“禁用开机自启软件”页（外部 Intent 直达时）不应显示两个按钮。

### v1.6.61（MuMu 实测抓到并修掉的两个 P1）

**① 「添加规则」单选互斥失效**

**现象**：v1.6.54 起「添加规则」页点「静音」后，`uiautomator dump` 里
「打开应用」和「静音」**同时 `checked=true`**；「选择应用」行也不消失。

**根因**：`addRadioRows()` 把 RadioButton 放进「行 LinearLayout」再塞进 `RadioGroup`。
Android 的 `RadioGroup.PassThroughHierarchyChangeListener` **只给直接子 RadioButton**
挂互斥逻辑，嵌套的孙子一律不管。三个连锁后果：
① 多个选项同时亮；② `RadioGroup.setOnCheckedChangeListener` 永不触发 →
`applyActionVisibility()` 联动是死代码；③ `checkedIndexInternal()` 递归返回
**第一个**勾选项 → `saveRule()` 存进去的 event/action 恒为 `boot`/`open`，
用户选了别的动作等于白选。

**修复**：每个 RadioButton 自己挂 `CompoundButton.OnCheckedChangeListener`，
选中时调 `exclusiveCheck(group, rb)` 递归清掉同组其余选中态，并直接触发
`applyActionVisibility()`（触发事件组同理互斥）。清掉那个永不触发的
`rgAction.setOnCheckedChangeListener`。

**② 静音规则执行路径上的死调用（logcat VFY 实锤）**

`ExecService.smali` 的 `mute` / `unmute` 分支里还留着
`invoke-static Lcom/boottask/MuteGuard;->mute/unmute(Context)`，
但 `MuteGuard` 类在 v1.6.44 已随 `AudioMonitor` 一起删掉，dex 里不存在。
Dalvik 报 `VFY: unable to resolve static method ... MuteGuard.mute` 并把
opcode 替换成抛异常指令 —— 规则一执行到就 `NoSuchMethodError`。
后面其实**已经**跟了正确的 `MediaMute.muteAll/unmuteAll`，
只是旧调用没人删。修复：删两行死调用 + 更新注释，不重复调用。

**MuMu 4.4.4 验证（普通版 uid=10042，versionCode 77）**：点「静音」后仅静音
checked、「选择应用」行消失；点「屏幕亮屏」后仅亮屏 checked；保存规则落盘
`{"action":"mute","event":"screen_on","delay":0}` 与所选一致；
重打包后 logcat 里 `VFY: unable to resolve ... MuteGuard` 归零。

### v1.6.60（普通版审查修复汇总，本地分支）

- `SystemTools.hasChangeEnabledState()`：4.4 框架只有 `CHANGE_COMPONENT_ENABLED_STATE`
  （**无 `_USER` 后缀**），查不存在的权限名永远 DENIED，连 uid=1000 的 -system 包都被误拦；
  改「`myUid()==1000` 或真名已授予」双判定，Manifest / 界面文案同步。
- `setPackageDisabled()`：清单维护移到 pm 调用之外，包已卸载（`Unknown package`）、
  禁用失败、恢复三种情况一律清掉 prefs 记录，消除界面「已禁用 1 个」但系统里
  `enabled=0` 的幽灵清单。
- `PackageEnableActivity`：去掉 emoji `📋` —— 4.4 `KXmlSerializer` 遇代理项 `d83d`
  会抛异常，`uiautomator dump` 产出 0 字节，整条无障碍/自动化链全断。
- `listThirdPartyPackages()`：pm 无输出时改 `Log.w`，不再给
  `BootDiagnostics.log(null, ...)` 传空 ctx 触发 NPE。

> 普通版（未装成系统 App）拿不到 `WRITE_SECURE_SETTINGS` /
> `CHANGE_COMPONENT_ENABLED_STATE` 两个签名级权限：无线 ADB 自动开、
> 禁用开机自启会**优雅拦截并弹窗说明**，不会改动车机、不会崩。其余功能全部可用。

### v1.6.59（修「添加规则」里选应用没有「确定」按钮的问题）

**现象**（用户实机反馈）：v1.6.58 里「添加规则」页点「选择应用…」→ 跳进应用选择器，
**单选时底部没有「确定」按钮**（多选时有）。

**根因复盘（已更正）**：v1.6.58 源代码里按钮已无条件渲染（`6aa340dc` 明确删掉了 `if ("multi")`），
用户实机包极可能为旧构建产物未重打 / 不一致的 APK —— 源码与成品脱节才是真正问题。
v1.6.59 重新构建并提交成品，确保产物与源码一致。

**修复**：把 `Button done` 的构造移出 if 块，注释同步，永远渲染底部。

**验证**：构建 0 error；versionCode 75/76（普通版/system 版）；**实机待验**：
「选择应用」页单选和多选底部都出现「确定」按钮，点后均返回。

**铁律**：以后改源码后必须重跑 `build.sh` 并把 `dist/*.apk` 一并提交，产物 LFS 指针
随每次 commit 更新，严禁只改源码就当发版。

### v1.6.58（应用选择页走「确定」返回 + 添加规则按钮回显已选应用名）

**动机**：用户要求「选择应用之后，选择应用的按钮上显示现在选择的应用名称；选择应用页面增加个确定，点击确定再返回，不管是单选还是多选」——确实，禁用开机自启那个页面就是要从同一个选择器里选软件。

- `AppPickActivity`：单选/多选都走「确定」返回——点格只选/替换，不立即退；点底部大按钮才 finish；
  多选时按钮文案实时显示已选个数（确定（已选 N）），单选时只显示「确定」；
- 「添加规则」页的按钮回显：`btnPick` 选过后变文案为「已选：<应用名>」；`tvPkg` 下仍显示包名；
- 禁用开机自启（PackageEnableActivity，mode=multi）不受影响——同一套「确定」机制，只是删掉它的「搓」最后的「已选」x。

**验证**：构建 0 error；versionCode 73/74（普通版/system 版）；**实机待验**：
「选择应用」页点格只选不退、点确定返回、按钮文案显示「已选：亿连」等；多选「确定（已选 3）」。

### v1.6.57（应用选择：统一共享组件——「添加规则」与「禁用开机自启」都用它）

**动机**：两个地方都需要「在车机屏选应用」，已有两个实现——「添加规则」选应用（作为规则目标包）、
「禁用开机自启」勾选一批禁用。合并成一个 `AppPickActivity`，参数化。

**`AppPickActivity`（共享应用选择器）**：
- extras：`mode=pick_one|multi` × `filter=launcher|third_party` × `title` × `selected`（多选预勾选）
- 共用：GridView **3 列一行**、按 label 排序、按包名去重，一屏看全、尽量不滚动；
- `pick_one`：点格 → 返回 `pkg`（「添加规则」页点击「选择应用」进来时就这种模式）；
- `multi`：每格右侧 checkbox（整行可击），点「确定选择」→ 返回 `pkgs`（String[]）。

**`PackageEnableActivity`（禁用开机自启）**：
- 原列表页不再嵌内格，改成两个按钮：「📋 选择要禁用/停用的应用」→ 启动 mode=multi picker；
- 选完返回后按 diff：新选上的→DISABLED_USER，之前禁用里被取消的→DEFAULT 恢复；
- 「全部恢复启用」按钮保留；顶部展示「已授权（系统App）/ 未系统 App」、「已禁用 N 个包」与包名列表；
- 无系统权限时按钮内部也会拒绝（普通安装点提示生效，不会影响车机）。

**验证**：构建 0 error；versionCode 71/72（普通版/system 版）；**实机待验**：
「添加规则 → 选 open/close → 入口选项正常；禁用自启 → 勾选/取消勾选后正常 - 返回列表当前禁用清单刷新」。

### v1.6.56（无线 ADB：装上即自动开，不提供开关，首页常显状态）

**行为改动**：
- 移除「无线 ADB：点我开启/关闭」按钮——**没有关的选项**；
- MainActivity 顶部增加一行 **无线 ADB 状态横幅（常驻）**：白底 + 主题蓝字；
  每次回到 onResume 会在后台**自动尝试设置 adb_wifi_enabled=1**（有系统权限时）；
- BootAudioReceiver（开机 BOOT_COMPLETED）也走一遍 `ensureWirelessAdbOn`：车机重启后 App 没开它也生效；
- 普通安装（未装成系统 App）：横幅显示「无线 ADB：未授权（需装成系统 App 并重启）」，不抛异常不崩。

**验证**：构建 0 error；versionCode 69/70（普通/system）；**实机待验**：
「装上 system 包 → 开 App 顶部应出现『已自动开启』；重启车机看横幅仍是『已开启』；电脑 adb connect 车机IP:5555 应能连」。

### v1.6.55（「添加规则」/「选择应用」页面：一行展示多个选项）

**动机**：车机屏点选太费劲，RadioGroup 每项纵向堆叠，页面过长要来回滑。

- 「添加规则」：触发事件（4 项）每行 2 个（2 行），执行动作（6 项）每行 3 个（2 行）；
  两段选项各省一行半；RadioButton 触点仍 ≥ 44dp。
- 「选择应用」页：smali ListView（单列） → Java GridView（3 列/行，按 label 排序、按包去重），
  不再有长列表滑动。
- 内部：RadioButton 打 tag = 数组下标，递归解析被选中的（容器换成行后指 ID 映射失效）；
  `AppPickActivity` 新写 Java（删 smali）。page 现在是一屏能看全的尺寸。

**验证**：构建 0 error；versionCode 67/68（普通版/system 版）。**实机待验**：
「添加规则」两组单选各行都能点、可切到「USB 连接手机」等全集；「选择应用」页 3 列应用列表、
点选返回上页。

### v1.6.54（「添加规则」页重写：下拉 → RadioGroup 单选）

**动机**：车机多媒体套壳弹下拉框体验差（点不中/被套壳截获），用户要求把下拉改成
单选框。页面两个下拉（触发事件 / 执行动作）都改为 `RadioGroup` 单选，整页 `ScrollView`
包裹，触点 ≥ 48dp，动作与其联动显隐（broadcast/rootcmd 才显示参数行；open/close 才显示应用行）。

**实现**：smali → Java 重写（`src/com/boottask/EditActivity.java`），删 `EditActivity.smali`。
JSON 走反射 `newInstance`（stub 无 org.json），`RuleStore.add` 走反射（Java 对 smali 不可见）
——MainActivity 同套路。事件/动作选项值/文案在 Java 里硬编码为常量（不再经 Util 中转）。
ExecService 拉起、TvAGToast、未选应用校验、arg 校验全部沿用原逻辑；
「等待秒数」/「选择应用」/「保存规则」字段不变。

**构建验证**：versionCode 65 / 1.6.54；dist 双包（普通版 sha256 `76ecb8ab…` / 系统版 `06d584ac…`）；
`EditActivity` 已在 dex 确认、`添加规则`/`保存规则`/`usb_phone`/`打开应用` 字符串全命中；
**实机待验**：触发与动作各 4/6 项单选可切换、参数/应用行显隐正确、保存后 `rules.xml` 落盘正常。

### v1.6.53（MuMu 实测复查的四项修复：P1×1 / P3×2 / P2×1）

**P1**（MainActivity）：矮屏（1440x810 muMu / 1024x600 车机）「声音/按键/设备/系统」四卡右列装不下，
「系统」标题只剩 2px、按钮不可达。改成**只右列可滚动**（ScrollView + fillViewport，左列规则列表
满高不滚动）；注释里的「整页不滚动」旧设计判断一并去掉。

**P2**（RootSession）：`op 阶段`不在 finally 时，`opCommands` 之外的一切异常路径会漏走锁回 ro。
按复查意见，把 op 循环整体包 try/finally —— **无论成败都走 finally 锁回 ro + 落盘**（修掉
「注释承诺与实现不一致」的问题；原来只有 run / probe 两条显式分支锁）。

**P3**（SystemTools）：`listThirdPartyPackages()` 里 `BootDiagnostics.log(null, …)` 在
`logDir(null)` 处 NPE、只吞不进日志 —— 改为直接 `Log.w`（本场景自己不需要 ctx）。

**P3**（PackageEnableActivity）：CheckBox 复用时旧 listener 未先摘，程序化 `setChecked`
误写到旧条目的状态 —— `getView` 改成先 `setOnCheckedChangeListener(null)` 再 setChecked、
最后再挂新 listener。

**构建验证**：versionCode 63 / versionName 1.6.53；dist 双包 `BootTask_v1.6.53.apk`
（普通版 v1 签名，ecfc5fbe…）与 `BootTask_v1.6.53-system.apk`（平台 testkey 签名+
sharedUserId，指纹 c8a2e9bc…，3dc753af…）；**MuMu 实测待跑**：P1 在 wm size 增至 1600 之前
「系统」四按钮可见可点、诊断快照完整、热点检测全链。

### v1.6.52（热点能力检测按钮——到底能不能开热点）

**背景**：车机「便携式热点」菜单开了没反应，SoftAP 探测四时间点一致（零 softap 属性、零 AP 接口、
`/system/bin/hostapd` 存在但无配置）。用户问「到底能不能开热点」——被动软探测不够，要主动试一次。

**新增 `HotspotCheck` + 主界面「系统」卡片按钮「检测车机能否开热点（会短暂关 WiFi）」**：
1. `iw phy0 info`（找不到也会尝试 `iw list` / `iwconfig`）→ 抓 `Supported interface modes` 段，
   看驱动/芯片本身有没有 AP 能力（有些 Broadcom 2.4G 单发单收芯片驱动不带 AP，这是硬件级结论）；
2. `WifiManager.setWifiApEnabled(null, true)`（stub jar 没这个方法，全反射）→ 看框架返回什么：
   接受 / false / SecurityException / 方法不存在——每个都是不同的「不行」；
3. `netcfg` 前后对比有没有 AP 接口（`wl0.1`/`ap0`）/ `192.168.43.x`；
4. `Settings.Global.wifi_ap_on`（能拿读回拿）；
5. 结束后自动 `setWifiApEnabled(null, false)` 关回去（1.5s 窗口，不会一直挂 SSID）。
6. 全过程落 `files/log/hotspot_check.txt`（**会进 boottask-logs.zip**）。

普通版就能跑 1、2（2 大概率被 OEM 附加校验或权限拒；uid 1000 的 system 身份版能真正推一次）；
`v1.6.52-system.apk` 也同步重打了（versionCode 62，fingerprint c8a2e9bc… 已验证）。
按下后 toast 只给结论摘要，完整报告进 zip。**实机待验**。

### v1.6.51（修诊断快照中断在「CPU 频率/负载/温度」的 Bug）

**现象**（用户实机 2 次独立抓包复现）：诊断快照导出的 diagnostic.txt 在
`cpu0 min/max = ...` 行之后直接 EOF——后续 `top 快照` / 系统开关 / WiFi 省电状态 /
yilian recon / 修复历史 / boot audio recon / MCU recon / bt recon / logcat 全部丢失；
而 v1.6.15 / v1.6.21 抓的包是完整的。

**根因**：`AdvActions.run()` 在命令超时被 `process.destroy()` 之后，
还会无条件再 `process.waitFor()`——4.4 上被 SIGTERM 挂住的 native top 永远等不到退出，
后台线程永久卡死，诊断文件就停在这里（不是异常吞掉，是线程没跑完，所以
「诊断快照」页打开里面看还是一直停在 CPU 仪表后）。

**修复**：`destroy()` 之后不再裸 `waitFor()`——daemon 线程 `join` 最多 **1.5s**，
拿到退出值算成功，否则按 timeout 返回原样输出（诊断不会因一个外部命令卡死）。

**连带产物**：同源码重打 `dist/BootTask_v1.6.51-system.apk`（versionCode 60，
平台 testkey 签名 + sharedUserId=android.uid.system），45 验证步骤、退路都与
v1.6.50-system 完全一致；v1.6.51 普通版仍为首推（先用来确认车机指纹）。

**验证**：构建 0 error；dist 双包齐备；复查 diagnostic 时应能看到
`=== top 快照 ===` 起的全部后续段落；**实机待验**。

### v1.6.50-system（平台签名版，针对 test-keys 固件车机，「无损 root」）

**背景**：车机为 `ro.build.type=eng` / `ro.build.tags=test-keys` 的 4.4.2 TCC893X
（德赛 SV，TELECHIPS）。test-keys 意味着系统本身可能用的是 AOSP 公开 platform
testkey 编译的，签名固件 = 任何人都能算出平台签名指纹（public artifact）。

- 下载 `platform.x509.pem/platform.pk8`，验证其 SHA-256 DER 指纹 == `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`（AOSP 平台 testkey）；
- 变体包：manifest 加 `android:sharedUserId="android.uid.system"`（uid 1000 = system），
  versionCode 58 / versionName 1.6.50-system，纯 v1 签名，`dist/BootTask_v1.6.50-system.apk`；
- 指纹验证：`apksigner verify --print-certs` 显示 SHA-256 == `c8a2e9…ab8`；解包回读
  baked manifest 里 `sharedUserId="android.uid.system"` 确认无误。

**行为**：
- 装在该固件上 → PM 认可 sharedUserId=system（固件本身就是 testkey 签名，签名校验必通过）
  → BootTask 运行时就是 **uid 1000 (system)**，「无线 ADB 开关」「禁用开机自启」「下载日志」全都
  直接可用（全不用 /system 写、不用 su，安装器就是普通第三方安装路径 /data/app）。
- **不一致的情况**（车机是厂商私有 testkey/普通私有 test-keys）：PackageManager 会在**安装时**
  直接拒绝（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE` / signature mismatch），App 不会进系统、
  车机不会有任何改动；App 内本来就有「需要系统 App 权限」的降级提示。
  ——所以这条「如果不一致就不安装 + 提示」满足你说的不生效方式。

**安装步骤（U 盘 appsinstall 即可，仍无需 adb）**：
1. 先卸载原来的 `BootTask`（签名不同，覆盖装必被拒；/data/data/com.boottask 会删，备份/重建规则就是一条 `boot → open net.easyconn` 记录）；
2. U 盘根目录放 `BootTask_v1.6.50-system.apk`（ASCII 名）→ `#*95279527` 覆盖安装；
3. 重启车机（sharedUserId 在进程创建/升级时按次应用，普通安装无需重启，这一个建议重启）；
4. 打开 App：「无线 ADB」按钮应显示 `adb_wifi_enabled = 1`（点一下直接开），
   「系统开关/权限」段两个权限均为「已授权」。

**复原（你说的「再锁上」）**：`pm uninstall com.boottask`（或设置→应用里卸载）→
uid 1000 身份消失、规则清空——完全等价于从未装过。已被「全部恢复」复原的禁用包不受影响。

**注意**：这是针对该车机固件 test-keys 缺陷的变通做法，只用于**你自己这一台车**；
不要分享到任何群/论坛。U盘 appsinstall 不要求重启，但这一版建议重启（uid 按升级后的 manifest 应用）。
构建复现（一次性，不进发布树）：
`platform.x509.pem/pk8` 经 https://aosp-mirror（branch android-4.4.2_r2）curl 下载；
SHA-256 已与 `c8a2e9bc…ab8` 比对一致；manifest/apktool.yml / build.sh 的签名段修改
全部落在 `/tmp/opencode/bt-sys/` 临时副本，仓库 `BootTask/` 原件未改。

### v1.6.50（无 su 车机的系统开关：无线 ADB 默认开启 + 勾选禁用开机自启）

背景（用户反馈）：「车机上没有 su；我想禁用一些开机启动的软件，并默认打开无线adb」。
之前做的 RootSession 模板（v1.6.49）在这台车上没有 su，跑不起来；这版换成了
**不搞提权、只借系统 App 权限**的路线，全部只写 /data，可逆、无损：

**① 无线 ADB 默认开启（端口 5555）**：`settings put global adb_wifi_enabled 1` —— 4.2+ AOSP 的
SystemServer 监听这个键，1 = adbd 自动切到 TCP 5555 且**重启仍有效**（存 Settings 库，不碰 /system）。
新增 `SystemTools` 类：
- 主界面「系统」分区新增按钮「无线 ADB：点我默认开启」——已开显示「已开启——点我关闭」，
  一键切换；切换结果 Toast + 落 boottask.log。
- 需要 WRITE_SECURE_SETTINGS（signature|system）—— 4.4 只有**系统 App** 装在 `/system/app`
  （或 priv-app）才会被授予；普通安装时点按钮得到人话提示（不崩、不动车机）。

**② 禁用开机自启软件（车机上勾选）**：新增 `PackageEnableActivity`（主界面→系统分区→禁用开机自启）：
- 列表 `pm list packages -3`（第三方）+ 每个包当前启用状态；勾选 = `setApplicationEnabledSetting(
  DISABLED_USER)`，取消勾选恢复默认 —— **不删任何文件、不动 /system，随时恢复**。
- 底部有防误操作确认弹窗 + 应用/全部恢复/勾选即改态（点「应用」才落盘）。
- 禁用清单持久化到 prefs（`system_tools.xml:disabled_pkgs`）；`BootAudioReceiver` 开机后
  幂等重应用一遍（缺权限时只记日志，不动车机）。
- 只列第三方包 —— 系统框架包一个都不列，防手滑把车搞砖。

**③ 诊断快照新增段「系统开关/权限/禁用清单 (v1.6.50)」**：两个权限的授予状态、
`adb_wifi_enabled` 当前值、已禁用清单 —— 打开「下载日志」即可确认系统功能是否到位。

**装到车机上**（无电脑 adb 时）：U 盘根目录放 `BootTask_v1.6.50.apk`（ASCII 文件名）→
车机拨号 `#*95279527`（appsinstall）覆盖安装 → 重启车机。
普通安装 ≠ 系统 App，无线 ADB / 禁用功能都不生效（按钮会提示原因，诊断快照显示 PERMISSION_DENIED）。

**验收点**：
1. `adb connect 车机IP:5555` —— 装好并重启后，无线能直接连上（不插 USB）；
2. 勾选 2 个包 → 重启车机 → 两个包都停（`ls -d /data/app/...abc/lib` 无法替代，`dumpsys package <pkg> | grep enabled`）；「全部恢复」后重启一切照旧；
3. 诊断快照「系统开关/权限/禁用清单」段两个权限均为「已授权（系统 App）」。

**保底退路**（如果 U 盘 appsinstall 装出来的还是普通 App）：联系车机管理员/工程模式 USB adb 联上后，
一次性 `pm disable-user <包名>` / `settings put global adb_wifi_enabled 1`（shell uid 有权限，免 root）。

### v1.6.49（下载日志含亿连原生日志 + 通用 Root 会话模板「无损 root·用完锁回」）

用户需求原话：「下载日志包括亿连的运行日志」「我还想让他能把我的车机无损的root，执行某些操作之后，在锁上」。
> 注：root 现状未确认（用户选「不确定，需先确认」），故本版先做「通用 root 会话模板 +
> 诊断快照里的 root 探测段」，具体「某些操作」待用户定后按模板接。

**1. 下载日志（18081）现在带亿连原生运行日志**

- 新增 `YilianLogCollector.java`：打开「下载日志」页时（`BootDiagnostics.capture()` 里）自动把
  `/sdcard/logger/logs_*.csv`（亿连无条件开启、500KB 轮转的文件日志）**最新 3 份**复制到
  `files/log/yilian_*.txt`（改名过扩展名过 logxfer 的 .log/.txt/.zip 白名单；mtime 回填保日期序），
  随 `boottask-logs.zip` 一起下载。幂等（同名同大小跳过）；直读失败走 `su -c cat` 兜底。
- 诊断快照新增段落：`亿连文件日志收集 (v1.6.49)` —— 找到几份、复制几份、总多大、源目录。
- 顺带修：旧版 zip 里一份亿连原生日志都没有（目录不在收集名单、扩展名也不过白名单）。

**2. 通用 Root 会话模板（「无损 root，操作完再锁上」）**

- 新增 `RootSession.java`：任何「要动 /system 的操作」统一走这里：
  `su probe → 记录 /system 挂载 → remount rw /system（失败则整段放弃，不碰操作）→
   依次执行操作命令（每条带回显）→ 【无论成败 finally】remount,ro /system（失败回退 remount,ro /）→
   **再读 /proc/mounts 复核真的是 ro**`。
- 会话全过程落 `files/log/root_session.txt`（随日志 zip 走）+ boottask.log 一行；
  `probe()` 段进诊断快照（`root 会话探测 (v1.6.49)`）：su 可用性、/system 挂载选项、当前 ro/rw。
- **顺带修 P1**：`QuickRepair.writeYilianConf()`（亿连降码率等 5 个预设）原来 `remount,rw` 后写完
  **从不锁回 ro**，/system 就此一直可写——现在改走 RootSession，写完必锁回并复核。
- 具体「某些操作」尚未确定，模板已留好接入口（`RootSession.run(ctx, name, cmds)`），
  用户给出操作清单后一条条接即可。

**3. 顺手修了 YilianWatcher 的 RSS 字段错位**

- `/proc/<pid>/stat` 去 comm 后第 21 个 token 才是 RSS（页数×4KB），
  旧代码用了 `t[17]`（= num_threads），日志里 `rss=` 永远是几十 KB 的假值。已修正并把
  边界判断从 `>17` 改为 `>21`。
- RPM 编译不受影响的改动：Manifest/apktool.yml versionCode 56 / versionName 1.6.49。

**构建验证**：本机 Linux(aarch64) 首次直接构建 aapt2 报 `126/cannot execute binary file`（x86-64 prebuilt，
README v1.2 记载过同坑）。按文档口径 `sudo podman run --privileged --rm docker.io/tonistiigi/binfmt --install x86_64`
注册 qemu-x86_64 仿真后构建成功（**全局副作用：x86_64 ELF 经 qemu 运行，重启即清**）。产物
`dist/BootTask_v1.6.49.apk`，纯 v1 签名，10 条目，dex 含新类与新字符串；**实机待验**：

1. 装 1.6.49 → 「下载日志」扫码取 zip → 解压应有 `yilian_*.txt`（亿连原生日志）与 `root_session` 行；
2. 诊断快照里应看到「亿连文件日志收集」与「root 会话探测」两段（车机有 su 时探测出 uid=0；不能拿到 su 时照实写明）；
3. 亿连降码率按钮执行后，/system 应被 remount 回 ro（诊断里再探测一次确认）。

### v1.6.48（蓝牙侦查段补「平台签名指纹」+ bluetooth 服务归属）

换栈路线（把厂商私有 BT 栈换成 AOSP Bluedroid）的**第一道闸门**是平台签名：
`com.android.bluetooth` 必须 platform 签名 + `android.uid.bluetooth`（UID 1002），
否则配对时发 `BOND_STATE_CHANGED` 会被 AMS 拒绝。参考项目
[SP5FWX/geely-r621-carplay](https://github.com/SP5FWX/geely-r621-carplay) 实测过这个坑。

- 新增 `signatureTable()`：打印 `android` / `com.android.settings` / `com.android.bluetooth` /
  `com.desay_svautomotive.svbt` / `svbtmanager` 的签名证书 **SHA-256**，
  并与 AOSP 公开 testkey（`c8a2e9bc…92ab8`）比对，直接给「能/不能自己签」的结论。
- 新增 `service list 过滤 bluetooth`：看框架里 `bluetooth` 服务到底有没有注册、
  是不是厂商桩服务（这决定 `enable()` 返回 true 却什么都不做是框架层还是 HAL 层）。
- 构建复核：versionCode 55 / versionName 1.6.48，条目级 10=10，dex 212440→214160；
  字符串 `平台签名指纹` / testkey 指纹 / `service list 过滤 bluetooth` 均在 dex；**车机实机待验**。

### v1.6.47（诊断快照新增「蓝牙侦查」段：免 root 定位 BT 栈归属）

车机上报「电话/多媒体蓝牙正常，第三方 App 打不开」，而 adb 经常连不上（要工程模式
`#*32279` + 数据线 + 驱动三件齐备）。这一段让**普通 App 权限**就能把关键证据采齐。

- `BootDiagnostics.capture()` 在 MCU 段之后追加 `--- bt recon (v1.6.47) ---`，
  实现在 `btRecon(writer, context)`，全程 try/catch，采不到只写「无/异常」不崩。
- 采什么（全部免 root）：
  - `com.android.bluetooth` / SVBT / SVBTManager / svengineering / Broadcom map+pbap 的安装状态
  - `bluetooth.default.so`、`hciattach`、`brcm_patchram_plus`、`rtk_hciattach`、`bt_vendor.conf`
    等 30 个关键路径的「有/无 + 大小」
  - **`bt_vendor.conf` 全文**（厂商原本用哪个串口、哪份固件 —— 换栈唯一正确参数）
  - `/sys/class/bluetooth/hci0/{address,name,type,bus}`、`/sys/class/rfkill/*/{type,state,name}`
  - `/sys/module` 过滤 `bt/hci`、`/system/etc/firmware` 里 `.hcd/bcm/rtl`
  - `BluetoothAdapter` 的 `isEnabled/getState/getAddress/getName/isDiscovering`（与第三方 App 同视角）
  - `ps` 过滤 svbt、`getprop` 过滤 bt
- 末段「自动小结（蓝牙）」直接给判读：AOSP 栈缺失 + 厂商栈在跑 + `hci_uart` 在
  → **C8b（私有栈占用，换栈有原料但会丢电话）**；`hci_uart` 与 `/sys/class/bluetooth` 双无
  → **C7/C8（Android 侧无通路，软件层到此为止）**。
- 如实标注拿不到的：`dmesg`、系统 logcat、`/proc/<pid>/fd`、`/data/misc/bluetooth` 内容（需 root）。
- 构建复核：versionCode 54 / versionName 1.6.47，条目级 10=10，dex 204172→212440；
  字符串 `bt_vendor.conf` / `自动小结（蓝牙）` / `BluetoothAdapter（App 视角` / `hci_uart` 均在 dex；
  **车机实机待验**（U 盘 `appsinstall` + `#*95279527` 覆盖安装）。

### v1.6.46（USB 连接手机 → 规则触发）

「添加规则」的触发事件下拉新增 **USB 连接手机**（key `usb_phone`），动作照旧可选「打开应用 /
关闭应用 / 静音 / 取消静音 / 发送广播 / Root 命令」——即插手机上线自动拉起亿连。

- 检测走 Manifest 注册的 `UsbPhoneWatcher`（BroadcastReceiver，App 进程被杀也能收到）：
  `USB_STATE`（主机口电源态）、`USB_DEVICE_ATTACHED / DETACHED`（MTP/PTP/充电档）、
  `MEDIA_MOUNTED 路径含 usb`（大容量存储档的手机不冒 DEVICE_ATTACHED，只走这里）。
  **单独一个 receiver，别往 BootReceiver 加第二个 intent-filter** —— 那会重复触发 boot 规则。
- 一条线会冒 2~3 个广播 → 只认「无→有」状态跳变 + 60 秒冷却；首次事件只记基线不触发
  （冷启瞬间可能看到瞬时/内部 USB 设备）；OEM 裁掉 `EXTRA_DEVICE` 时再起 20 秒短轮询
  `UsbManager` 自证设备，读完自停（无常驻线程）。
- 新增 `USB_PERMISSION`。**若 OEM 连 `USB_STATE` 一起屏蔽则无法检测**（无 root 无解）。
- ponytail: 目前任何 USB 设备都触发（U 盘也会）；车机 USB 口日常只插手机。
  要收紧成「仅手机」，按 `looksLikePhone()` 的 MTP/PTP 判定（0xEF 复合类 / 协议号
  0x0500-0x0504）加一道闸门即可。
- 「开机时已插着手机」要拉起 App，请用「开机完成」事件（本事件不认已插状态）。
- 诊断锚点：日志（下载日志页）搜 `[UsbPhone]` —— `基线 present=` / `收到 USB_STATE state=` /
  `轮询 设备数=` / `触发被抑制` / `触发规则事件 usb_phone`。
- 构建复核：versionCode 53 / versionName 1.6.46，条目级 10=10，dex 198924→204172；
  字符串 `usb_phone` / `USB 连接手机` / `Lcom/boottask/UsbPhoneWatcher;` 均在 dex；
  Manifest receiver 4 个 action 齐全。**车机实机待验**。

### v1.6.10（开机静音一键化：不用手动配规则）

- 背景：静音**只在有规则时才执行**（`RuleStore.list` 默认 `[]`，开机 → ExecService 遍历规则执行；
  没规则 = 什么都不会做）。用户需确认「是不是要我自己加规则」→ 是，v1.6.10 把它一键化。
- 主界面新增「开机静音」分区三个按钮：
  1. **立即静音** —— 直接 `MediaMute.muteAll()`（铃声静 + 媒体流 vol=0 + 媒体流 mute），
     用来当场验证 FM 到底管不管得住，不用重启。
  2. **设置开机自动静音** —— 程序化建规则 `{enabled:true,event:"boot",delay:15,action:"mute"}`，
     先删掉已有 mute 规则再建（避免重复累积）。延迟 15 秒是为了排在多媒体自启之后。
  3. **取消开机自动静音** —— 倒序移除所有 `action=mute` 的规则。
- 实现：JSONObject 全部走反射构造（stub android.jar 无 org.json，老铁律）；
  RuleStore.add / remove / list 仍复用 smali 单一实现，逻辑不漂移。
- MuMu 实测：versionCode 17，0 崩溃；规则落盘 `[{"action":"mute","enabled":true,"event":"boot","delay":15}]`，
  列表计数 共 1 条；立即静音日志 `MediaMute: ringer SILENT + music vol=0 + music muted`；取消后 `[]` 共 0 条。

### v1.6.12（非亿连原因：CPU 降频 / 蓝牙抢频 / WiFi 扫描）

参考用户提供的《非硬件原因 8 类》分析后加入。原则不变：**一次只做一项，做完跑 15 分钟对比**。

- 诊断新增：
  1. CPU 段加 **governor / available_governors / min-max 频率**（ROM 若设 `powersave`，跑几分钟后压频 →
     整机卡 → ping 线程调度延迟 → RTT 虚高，正好撞亿连 200ms 阈值）；
  2. **系统开关段**（bluetooth_on / wifi_on / wifi_scan_* / airplane / screen_off_timeout / wifi_sleep_policy）；
  3. root 段加 **`dumpsys wifip2p`**（GO 组名/信道 freq）——与手机侧 WiFi 分析仪看到的信道对比，
     两端不一致 = 驱动 channel 跟随 bug。
- 新增 **「系统修复菜单」**（需 root，五项）：
  ① CPU 锁 performance（排查压频/热降频，重启还原）② CPU 恢复默认 governor
  ③ 关蓝牙（排除蓝牙与 WLAN 抢 2.4G）④ 开蓝牙 ⑤ 关 WiFi 后台常扫。
- **对参考手册的两处纠正（实测得出）**：
  1. ⚠ `wifi_scan_throttle_enabled=0` 是**反的**——该键=1 才是「开启节流=扫描更少」，
     设 0 会让后台扫描更频繁、更容易打断 P2P。菜单⑤按正确方向写 1。
  2. ⚠ 4.4 的 `settings` 命令**不支持 `settings list`**（只支持 get/put），且普通 App 直调会被
     `SecurityException` 拒 —— 必须走 `su -c settings get ...`。车机 eng 版有 root，快照会出真值；
     MuMu 无 root 时显示「(无权限读取，需 root)」。

### 亿连断连：非硬件原因分诊顺序（按性价比）

| 序 | 实验 | 成本 | 说明 |
|---|---|---|---|
| 1 | 手机只留亿连 + **保持亮屏** + 关后台同步 | 免费 | ⭐️ 最常被忽略；手机发热降频的曲线也是 5-10 分钟，和车机现象完全重叠 |
| 2 | 车机**关蓝牙**（系统修复菜单③） | 免费 | 蓝牙与 WLAN 同抢 2.4G；投屏不掉线即实锤 |
| 3 | 车机**锁 performance**（菜单①） | 1 min | 排除 ROM 压频 / 热降频 |
| 4 | 拔掉车机所有 USB 设备 | 免费 | USB 3.0 会干扰 2.4G（换 USB 2.0 口） |
| 5 | 重试 P2P 换信道 / 挪近到 30cm | 免费 | AOSP 的 GO 信道是 1/6/11 随机 |
| 6 | 关 WiFi 后台常扫（菜单⑤） | 1 min | 扫描期间射频切信道，P2P 被打断 |
| 7 | 插 USB 2.0 的 WiFi 网卡 | 买网卡 | **定案用**：好了=车机内置 WiFi 硬件/驱动问题 |

手机侧（车机改不了，只能靠观察/白名单）：息屏省电、发热降频、其他 App 抢带宽、
ROM 杀进程 → 手机电池优化与自启管理里放行 `net.easyconn.carman`。

### v1.6.11（MCU 直连 FM 的手段 + MCU 侦查 + 页面可滚动）

- 新增按钮 **「抢占音源：播 0.6 秒静音」**（`MediaMute.claimAudioSource`）：FM 若走 MCU 独立通路，
  Android 侧静音管不到它，但 MCU 音源仲裁多按「后来者抢占」——播一段听不见的静音 PCM 把音源抢回
  Android，FM 自然停，随后自动 `muteAll()` 收尾。后台线程执行（play + sleep）。
- 诊断新增 **mcu / audio-source recon** 段：串口节点（ttyS*/ttyUSB*/ttyMT* 逐个列，Runtime.exec
  不走 shell 所以不用通配符）、`/proc/tty/drivers`、getprop/ps 按 MCU 关键词过滤、**MCU/音源候选包**
  （可反编译找串口协议帧）、root 时加 3 秒串口嗅探（`od -tx1` 看心跳帧）与 `/sys/class/gpio`
  （功放 mute 引脚线索）。
- UI 修正：按钮变多后车机屏（常见 1024x600 / 800x480）装不下 → 整页改 `ScrollView` 包裹，
  规则列表从 `weight=1` 改为固定 150dp（weight + ScrollView 会互相抢高度）。
- MuMu 实测：versionCode 18，0 崩溃；抢占音源日志 `MediaMute: silent track played` + 随后的
  muteAll；MCU 段正常输出（MuMu 有 ttyS0/ttyS1、无 MCU 包，属预期）。

---

## FM 走「MCU / 收音芯片直连功放」怎么办：分层方案

车机音频常见架构：**MCU（面板单片机）负责音源仲裁**（Android / FM / AUX / 蓝牙）和功放 mute，
FM 调谐器的声音可以不经 Android、直达功放。这种情况下 Android 的 `AudioManager` 再怎么静都管不到它。

### 判定（诊断快照里三条中两条即确诊）

1. 点「立即静音」后 FM **照响**（媒体流已 vol=0，Android 侧能做的都做了）
2. 快照 `dumpsys audio` 的播放者列表里**没有 FM / 收音机**，但喇叭在响
3. **开机瞬间 Android 还没起来就在响**（MCU 上电自播，与 Android 无关）
4. 车机屏上音源显示「FM / 收音机」而不是 Android

### L0 —— 免 root、零风险（先做这几步）

| # | 做法 | 说明 |
|---|---|---|
| 1 | **熄火前把音源切到 Android** | 多数 MCU 会记忆上次音源；下次 ACC 上电直接是 Android，FM 不播。**最省事的一招** |
| 2 | 车机设置里找「开机音源 / 默认音源 / 开机启动源」 | 常在 **设置 → 系统 / 工厂设置**（密码多为 8888 / 123456 / 000000），改成 Android / USB / AUX |
| 3 | 把 FM 音量用面板旋钮拧到 0 | MCU 通常记忆该音量，开机播也听不见 |
| 4 | 拔掉 FM 天线 | 极端但不影响其它功能 |

### L1 —— 抢占音源（App 内置，性价比最高）

- **原理**：MCU 的音源仲裁一般是「后来者抢占」——Android 侧出现一条活跃音频流，MCU 就把音源切过来。
- **操作**：车机上点 **「抢占音源：播 0.6 秒静音」**，FM 停了就说明这条路通。
- **固化**：有效的话告诉我，我把 `action=claim` 加进规则动作表，就能做成「开机 15 秒后自动抢占+静音」。
- 判定失败（FM 照响）→ 说明它不走音源仲裁，进 L2。

### L2 —— MCU 串口协议（需 root，成功率高）

SoC 与 MCU 通常走 UART（`/dev/ttyS0/1/2`、`/dev/ttyUSB*`、`/dev/ttyMT*`）。拿到协议后就能直接发
「切音源 / mute」帧，BootTask 的 **Root 命令**动作即可执行（例：`echo -ne '\xNN...' > /dev/ttyS1`）。

协议从哪来（按性价比排序）：

1. **反编译厂商 App**：诊断快照的「MCU/音源候选包」段会列出可疑包（含 mcu/radio/fm/tuner/audio/
   protocol/serial 关键词），把 APK 拉出来反编译，找串口写函数与帧格式——这是我们最熟的路线。
2. **嗅探对比**：root 下 `cat /dev/ttyS1` 抓心跳帧，同时按面板「音量+/切源」键，对比字节变化定位命令。
   快照已带 3 秒嗅探输出（`od -An -tx1`）。
3. 网上同平台协议（tcc893x / 该车型 MCU 协议文档）。

### L3 —— 功放 mute GPIO（需 root，有风险）

- 部分车机功放的 MUTE/STBY 由 SoC GPIO 控制：写 `/sys/class/gpio/gpioN/value`。
- 快照的 `su /sys/class/gpio` 段会列出可用引脚。
- ⚠️ **先记录原值再写**，写错会一直静音（可写回原值恢复）；一次只试一个引脚。
- 也可试内核侧通路切换：`amixer` / `tinymix`（若有）把 FM 通路关掉。

### L4 —— 硬件 / 固件

MCU 固件刷写（需厂商包，风险高）／拆机断开 FM→功放线路或加物理 mute 开关。

### L5 —— 接受现状

FM 响但音量由 MCU 旋钮控制（L0-3 已把音量拧到 0），或每次开车手动按一下面板 SRC 切到 Android。

### 铁律

- **一次只改一个变量**，改一项测一次（与亿连修复同一原则）。
- 串口写命令前先 `cat` 记录原状；GPIO 写前记录原 `value`。
- L0~L3 全试完、且诊断确认是 MCU 直连 → 这是**架构限制不是故障**，走 L5 收尾，别再折腾软件。

### v1.6.9（开机静音修复 + 媒体自启侦查）

- **根因修复**：旧 `mute` 动作只 `setRingerMode(SILENT)`——铃声模式只管来电/通知流，
  多媒体自启播 FM 走 **STREAM_MUSIC** 完全不受影响（用户车机实测「静音对多媒体不起作用」的根因）。
- 新增 `MediaMute.java`：muteAll = 铃声 SILENT + **媒体流音量归零 + 媒体流 mute**；
  unmuteAll 对称恢复。ExecService.smali 的 mute/unmute 分支尾插 invoke-static（不删原指令，最小改动）。
- 新增诊断段 **boot audio recon**：①root 读 **events 缓冲**的启动时间线（am_proc_start/
  am_create_activity——谁在开机时拉起了多媒体、几点）②dumpsys audio 各流音量/静音/播放者
  ③包名含 multimedia/media/fm/radio/audio/tune 的候选包逐一 dump **BOOT_COMPLETED 接收器**。
  ⚠ events 缓冲会轮转——重启车机后尽快开一次日志页才能抓到开机时间线。
- 若 FM 走独立 MCU/收音芯片直连功放，Android 侧 mute 仍管不住——快照会暴露真相。
- MuMu 实测：versionCode 16，0 崩溃，dex 五项标记全命中。

### v1.6.8（配置修改后自动重启亿连）

- v1.6.7 只 `force-stop`（车机上亿连不保证自启），现改为 **force-stop → 等 1.5s →
  `monkey -p net.easyconn -c android.intent.category.LAUNCHER 1` 拉起默认入口**。
  用 monkey 而非硬编码 Activity 名（手册核实入口是 StandMainActivity，但各版本可能变）。
- 覆盖修复菜单全部 5 项：写 conf 成功后重启、⑤还原删文件后也重启（默认配置即刻生效）。
- MuMu 验证：monkey 注入成功、亿连进程被拉起（其随后崩溃为亿连 7.3.7 自身 support-v4
  在 Dalvik 的 VerifyError，纯模拟器环境问题，真车机不受影响）；BootTask 本体 0 崩溃。

### v1.6.7（亿连修复矩阵：六个诊断分支 × 分支菜单）

- 依据用户提供的《按诊断结果修：四个层级的手段 × 六个诊断分支》修复矩阵，把 v1.6.6 的单一
  「亿连降码率」升级为**修复菜单**（一次只改一组变量——手册铁律「不要一次全上」，改一项测 15 分钟）：
  1. **① 降码率 mirror 1024x600** —— 第 1 轮先做，码率≈像素数线性（1024x600 约为 1080p 的 1/3）
  2. **② 分辨率对齐物理屏** —— 自动读 `wm size`（退回 DisplayMetrics），写实际分辨率，
     消除 SurfaceView 缩放开销（判据：画面卡但解码耗时平稳）
  3. **③ 降码率+强制软解** —— `video_codec_name=OMX.google.h264.decoder`。
     ⚠ 仅「整机跟手、只有画面卡」时用；整机卡/发热分支禁用（软解加 CPU 负载会更热更卡）
  4. **④ 追加色彩格式 0x14** —— 在现有 conf 基础上追加（保留其余配置）。
     该键按 **16 进制解析**（手册核实 b.java:200），必须写 `0x14` 不能写 `20`；
     针对 4.4 planar/semiplanar 不匹配走软件色彩转换的经典坑
  5. **⑤ 一键还原** —— 删 /etc/ec.conf + 重启亿连
- 「关 WiFi 省电」按钮保持独立（链路侧修复，与亿连配置互不影响）。
- 车上用法：诊断快照定分支 → 菜单选对应预设 → 测 15 分钟 → 没好换下一项；修复历史自动进快照。
- MuMu 实测：versionCode 14，0 崩溃；菜单五项正常渲染，①执行后无 root 优雅降级+历史落盘。

### v1.6.6（一键修复：诊断→修复闭环）

- 新增 `QuickRepair.java`（纯 Java 自包含，走 D8 合并通道），主界面两个修复按钮（均需 root、可逆、幂等）：
  1. **一键修复：关 WiFi 省电** —— 自动发现无线接口（`iw dev` 解析，退回 wlan0/p2p-wlan0-0 名单），
     逐个 `iw dev X set power_save off` 并回读确认。针对 GO 省电导致的 RTT 周期性飙高。
     ⚠ P2P 组重建后会恢复默认，再弹速率低时重按即可。
  2. **亿连降码率** —— 确认框 → remount rw → 写 `/etc/ec.conf`（mirror 1024x600 + keep_screen_bright）
     → chmod 644 → force-stop net.easyconn。针对「解码劣化→调度延迟→RTT 虚高」。
     还原：删 /etc/ec.conf 重启亿连。
- 修复动作带时间戳追加到 `files/log/repair_history.txt`，诊断快照新增「一键修复历史」段（扫码即可回溯做没做过修复）。
- MuMu 实测：versionCode 13，0 崩溃；无 root 时优雅提示（"su 不可用，修复未执行"）且历史落盘。
- ⚠ build_win.sh 两处清单都要加新 Java 文件（cp 段 + javac 文件列表）——本次踩坑。（v1.6.26 起已改 glob 全量编译，不再需要）

### v1.6.5（合并《亿连V7.0.1 排查手册》的四个日志源）

- 来源：用户提供的《亿连车机端「速率低→断连」排查手册》（基于 V7.0.1 反编译，与仓库
  `Yilian/04_文档` 分析互证）。
- **亿连 RTT/解码关键行**：root logcat 过滤新增 YILIAN_LOG_KEYS（EasyConn/ecsdk/EC_DECODE tag、
  `Ping ip`/`cost time`/`outputIndexTime`/`mMirrorDroped`/断连事件/心跳）——`cost time` 从 ~15ms
  涨到 40ms+ 且单调上升 = 解码降频实锤（比 cpufreq/thermal 间接推断更直接）。
- **`/etc/ec.conf`**（免重打包配置）：诊断直接 cat；降码率（mirror_width/height）改这里。
- **`/sdcard/logger/logs_*.csv`**：亿连自带文件日志（无条件开启、500KB 轮转）——ls 目录 +
  root tail 最新文件 300 行。注意：亿连设置页的「SDK_Logcat」按钮会把文件日志顶掉。
- MuMu 冒烟通过（versionCode 12，0 崩溃；ec.conf/logger 段车机上有内容）。

### v1.6.4（CPU 链仪表——「解码劣化→调度延迟→RTT 虚高」判据）

- 新假说（用户提出）：车机解码器 5-10 分钟后热降频/调度恶化 → 先卡（解码撑不住）→ ping 线程等
  CPU 的调度时间被算进 dt（r0.java 的 dt 是 Java 侧计时，含调度延迟）→ 连续 3 次 >200ms 弹提示 →
  socket 心跳超时断连。此链路下网络一包未丢，全靠 CPU 延迟撑爆提示。
- 新增免 root 段：`/proc/loadavg` + `scaling_cur_freq`(cpu0-3) + `thermal_zone*/temp`(0-7) + `top -n 1`
  快照。判读：B 快照（出症状时）vs A 快照（健康时）——频率掉+温度高+亿连进程 CPU 满+计数器不涨
  = CPU 链实锤；计数器 errs/drop 涨 = 网络链；断连时刻≈连接后 300s = DHCP T1。
- GO/STA 省电修正：framework power_save 只管 STA（嫌疑→手机），但 GO 固件 NoA 仍是 AP 侧省电，未排除。
- MuMu 冒烟通过（versionCode 11，0 崩溃；MuMu 无 cpufreq/thermal 节点，车机会出实际值）。

### v1.6.3（DHCP 租约表 + ARP 邻居表——针对「连接 5-10 分钟才断」）

- 新症状：连接初期不卡，5-10 分钟后提示速率低→断连，车机屏幕保持亮。定时性排除了随机射频问题。
- **`dnsmasq.leases`**（root）：`/data/misc/dhcp/dnsmasq.leases` 租约表——Android 热点/GO 默认租约
  600s，**T1=300s（正好 5 分钟）**手机发续租，老固件 GO 处理不当即 RTT 尖峰→提示→断连；
  断连时刻≈连接后 300s 即实锤。诊断文件里附判读说明。
- **`ip neigh`**（免 root）：ARP 表对端可达状态（REACHABLE/STALE/FAILED），断连前后各采一次
  可看链路何时真正不通。
- MuMu 冒烟通过（versionCode 10，0 崩溃；dnsmasq 段 root 门控）。

### v1.6.2（GO 省电探测 + 计数器双采样 diff）

- 背景：亿连 App 自己不读 RSSI/速率（「WiFi传输速率低」判的是 `ECSDK.ping` 的 RTT），硬件/软件判据
  必须系统层取。且车机是 P2P GO（EcWifiManager.java:187），GO 侧 `power_save=on` 会把 RTT 周期性
  顶到 100-500ms——与亿连 200ms 阈值正好撞车，是"速率低"的头号嫌疑（纯软件配置，可关）。
- **GO 省电探测**（root）：`iw dev`（接口列表+类型，确认 P2P-GO 角色）+ `iw wlan0/p2p-wlan0-0 get
  power_save`；=on 时在诊断文件里直接给出复测命令（`su -c iw ... set power_save off`）。
- **计数器双采样 diff**：每次抓快照保存 `/proc/net/{wireless,dev}` 原文到 `files/log/prev_counters.txt`，
  下次抓取时自动输出**两次之间**的收发/丢包增量（rx_errs/rx_drop 等按列算差）。用法：复现断连前后
  各开一次日志页——errs/drop 涨得快=链路在丢；不动=瓶颈不在丢包。
- **MuMu 实测通过**（versionCode 9）：0 崩溃；两次采样 diff 正确输出 eth0/eth1/lo 增量
  （rx_bytes/rx_packets 按列差分）；亿连检测（net.easyconn）不受影响。
- 判定矩阵（拿到车机数据后）：RSSI 好+RTT 烂→驱动/省电（软）；RSSI 差（<-65 且手机在旁）→天线/射频（硬）；
  GO 省电 on+RTT 周期尖峰→关省电即解；errs/drop 快涨+RSSI 好→芯片 GO 并发瓶颈（平台通病）。

### v1.6.1（MuMu 实测修复 yilianRecon 包匹配 bug）

- MuMu 4.4.4 + 亿连 7.3.7（net.easyconn）实测发现：**亿连永远匹配不上**。根因两个：
  ① `reconPackages` 取自 `pm list packages -f`（32KB 上限），MuMu 上输出在 PrintSpooler 处被截断，
  第三方段（含 net.easyconn）整段丢失；② `pickPackages` 不处理 `-f` 格式
  （`package:/path/xxx.apk=com.foo` 应取最后一个 `=` 之后）和 `AdvActions.run` 追加的 `(exit=N)` 尾巴。
- 修复：`envRecon` 额外存 `-3` 列表（上限提到 64KB，`-f` 提到 256KB），yilianRecon 收 `-f`+`-3` 拼接；
  `pickPackages` 剥 `(exit=N)` + 取 `=` 后真包名（`dumpCandidates` 同款解析一并修）。
- **MuMu 实测通过**（versionCode 8）：装/启/日志页 0 崩溃；分层 UI 正常；诊断快照含
  `亿连候选包 net.easyconn` + `亿连包详情`（MuMu 无 root 故 DUMP 被拒，车机 eng 版走 su 出全量）；
  HTTP 18081 日志下载页正常（refreshFiles 列出 diagnostic.txt）。
- ⚠ adb 本地路径坑：`MSYS_NO_PATHCONV=1` 会连**本地**路径转换一起禁掉，adb push/install/pull 的
  本地参数必须写 `C:/...` 形式；`install -r ... | tail -1` 会吞掉失败行，装完必须 `dumpsys package` 复核 versionCode。
- 与 CarLife 并存：**不冲突**（包名不同、无 `sharedUserId`、双方都无 `ContentProvider`，
  签名不同只在"同包名升级"时才校验）

### v1.6（WiFi 直连诊断增强 + 主界面 Java 化重构）

- **诊断增强**（`BootDiagnostics.java`）：新增 `hwRecon`（/proc/cpuinfo·meminfo·version·df、
  /proc/net/wireless·dev、ip addr/route 免 root 段；root 时加 `dumpsys wifi`/`dumpsys connectivity`
  过滤段 + root 全量 logcat 按 wifi/p2p/RSSI/disconnect/reason= 关键行过滤）与 `yilianRecon`
  （亿连候选包识别→包详情/运行进程/uid 网络连接/logcat 过滤，识别不到时提示人工看 `-3` 包列表）。
  `AdvActions.run()` 内部读取上限 128KB→4MB（否则 root logcat 被静默截断）。
- **主界面 Java 化**：`MainActivity.smali` 删除，改 `MainActivity.java` 走 build_win.sh 的
  javac+D8 合并通道（避开手写 smali 的 Dalvik VerifyError 老坑）。UI 分层：头部（标题+副标题）→
  「我的规则」（计数+添加按钮+列表）→「诊断与日志」（下载按钮+说明）。
- **两条编译期铁律**（新坑记录）：① 构建用 stub android.jar **无 org.json**，Java 类不许 import
  org.json；② smali 类对 javac 不可见——RuleStore/Util 走反射、组件拉起用 `setClassName`
  字符串形式（`getPackageName()` 拼接，不硬编码包名）。逻辑仍由 smali 版单一实现，不复制不漂移。
- 修旧 bug：旧版点「下载日志」在主线程同步跑 capture()（su 探测+logcat 可达 30s）会 ANR，
  现统一由 LogActivity.onCreate 的后台线程执行。
- versionCode 7 / versionName 1.6；成品 `dist/BootTask_v1.6.apk`。
- 验证：javac 通过、D8 合并、apksigner v1 校验过、dex 逐项核对（MainActivity/v1.6 标记/smali 类/反射串全命中）。
  （注：本版的 yilianRecon 包匹配 bug 在 v1.6.1 修复；运行态以 v1.6.1 的 MuMu 实测为准。）

### v1.3（车机失效诊断 + 扫码日志）

- 首页新增「下载日志」，复用 CarLife 已实测的二维码与 HTTP 下载核心，独立使用 `18081`，避免与 CarLife 日志页冲突。
- 开机广播、Service 启停、规则数量/命中、动作结果、规则保存失败均写入 `files/log/boottask.log`。
- 打开下载页前生成 `files/log/diagnostic.txt`，含规则原文、系统信息与 256 KB 过滤 logcat。
- 规则为空时首页明确提示；保存失败不再误报「已保存」。
- 强制内部安装，降低车机把 APK 放到外置存储后收不到开机广播的概率。

### v1.2（代码审查修复）

| 项 | v1.1 | v1.2 | 为什么 |
|---|---|---|---|
| 打开 App 拉起 ExecService | ❌ 只有保存规则/收到开机广播才起 | ✅ `MainActivity.onCreate` 补 `startService` | README 原文「打开一次 App 服务即常驻」是假的：服务被杀后亮屏/解锁规则静止，必须重存规则才复活 |
| versionCode / versionName | 2 / 1.1 | 3 / 1.2 | 覆盖升级 |

构建环境坑（本机 aarch64）：apktool 内置 `prebuilt/linux/aapt2` 是 x86-64，直接报
`Execution failed (exit code = 126)`。修法（已生效）：
`podman run --privileged --rm docker.io/tonistiigi/binfmt --install x86_64` 注册 binfmt
（qemu-x86_64 模拟），无需改 apktool。

### v1.1（针对 4.4.2 车机装不上的兼容性改造）

| 项 | v1.0 | v1.1 | 为什么 |
|---|---|---|---|
| `minSdkVersion` | 19 | **8** | 部分车机 ROM 的 `ro.build.version.sdk` 会谎报成 < 19，会静默 `INSTALL_FAILED_OLDER_SDK` |
| 签名 | v1+v2+v3（uber-apk-signer） | **纯 v1**（SHA-1 摘要） | 去掉 APK Signing Block 与 `X-Android-APK-Signed: 2, 3`，老 Dalvik 最稳 |
| 图标 | 无（默认图标） | `@drawable/ic_launcher` | 个别 OEM 安装器对无 icon / 无 resources.arsc 的包处理不佳 |
| 文件名 | `开机任务.apk`（中文） | **`BootTask_v1.1.apk`（ASCII）** | **实测中文文件名在 adb 安装时直接 `INSTALL_FAILED_INVALID_URI`** |
| `LOCKED_BOOT_COMPLETED` | 有（API 24+） | 移除 | 4.4 上无用，减少 OEM 解析变量 |
| versionCode | 1 | 2 | 支持覆盖升级 |

MuMu 4.4.4 回归全过：装/启/三页面、规则落盘、`am broadcast BOOT_COMPLETED` →
延迟 2s → CarLife 前台拉起（日志 `rule matched, executing` → `launched com.baidu.carlifevehicle`）。

### 排查工具：安装自检包 `dist/btcheck.apk`

**用途：隔离"车机环境问题" vs "BootTask 包问题"。** 它是个只有一页 TextView 的最小 App，
包名 `com.btcheck`，minSdk 8，纯 v1 签名，4 KB。

- `btcheck.apk` 能装上、能打开 → 说明车机安装环节没问题，问题在 BootTask 包本身（再反馈给我）
- `btcheck.apk` 也装不上 → 车机的安装器/系统在拦（未知名来源开关、ROM 白名单、/data 满等）

### 车机装不上时的定位步骤（拿到真实错误码）

4.4.2 车机"没报错就是装不上"，九成是 OEM 定制安装器把真实失败码吞了。用 adb 拿真相：

```bash
# 1) 看系统真实版本（若 sdk 不是 19，则 minSdk=19 的包必被拒）
adb shell getprop ro.build.version.release; adb shell getprop ro.build.version.sdk

# 2) 直接 pm install，错误码不会被安装器 UI 吞掉
adb push BootTask_v1.1.apk /data/local/tmp/
adb shell pm install -r /data/local/tmp/BootTask_v1.1.apk

# 3) 看 /data 剩余空间（满了会静默失败）
adb shell df /data

# 4) 边装边抓 logcat，看 PackageManager / dexopt / VFY
adb logcat -c && adb install -r BootTask_v1.1.apk && adb logcat -d | grep -E "PackageManager|dexopt|VFY|INSTALL"

# 5) 若以前装过同名包且签名不同 → 卸干净再装
adb shell pm uninstall com.boottask
```

**兜底方案：装成系统应用**（车机一般有 root，`BOOT_COMPLETED` 广播也更可靠）：

```bash
adb remount                      # 或 adb shell mount -o remount,rw /system
adb push BootTask_v1.1.apk /system/app/BootTask.apk   # 4.4 用 /system/app，文件名必须 ASCII
adb shell chmod 644 /system/app/BootTask.apk
adb reboot
```

系统应用不走安装器，能绕开 OEM 安装器的所有限制；4.4 不需要 priv-app 也能收开机广播。


---

## 一、CarLife 的开机自启是怎么做的（逆向结论）

源码位置：`AndroidManifest.xml` + `BroadcastActionReceiver.smali`

| 项 | 内容 |
|---|---|
| 权限 | `<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED"/>` |
| 接收器 | `com.baidu.carlifevehicle.BroadcastActionReceiver`（`exported=false`） |
| 监听事件 | `android.intent.action.BOOT_COMPLETED`、`android.intent.action.LOCKED_BOOT_COMPLETED`（**两个** intent-filter，各自 `priority=2147483647` 最高优先级）；另有 `USB_DEVICE_ATTACHED` 走 USB 拉起 |
| 触发后动作 | 读配置开关 `La/a/a/a/l/b;->j`（"应用自启动"开关）→ 若开，则 `Handler.postDelayed(Runnable, b;->y)` **延迟若干毫秒**再用 `startActivity` 拉起自己的 `CarlifeActivity` |
| 额外动作 | 若是有序广播（`isOrderedBroadcast`）则调 `abortBroadcast()`，**抢占并截断**后面的接收器 |

关键 smali 片段（`BroadcastActionReceiver.onReceive`）：

```smali
const-string v1, "android.intent.action.BOOT_COMPLETED"
invoke-virtual {v0, v1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
...
if-eqz v0, :cond_2      # 不是开机广播就跳过
sget-boolean v0, La/a/a/a/l/b;->j:Z     # 自启开关
if-eqz v0, :cond_1
    # 延迟 b.y 毫秒后拉起自己
    invoke-virtual {v2, v0, v3, v4}, Landroid/os/Handler;->postDelayed(Ljava/lang/Runnable;J)Z
:cond_1
invoke-virtual {p0}, Landroid/content/BroadcastReceiver;->isOrderedBroadcast()Z
if-eqz v0, :cond_2
    invoke-virtual {p0}, Landroid/content/BroadcastReceiver;->abortBroadcast()V
```

**结论**：CarLife 并没有做什么黑科技，就是「`RECEIVE_BOOT_COMPLETED` 权限 + 监听 `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` + 延迟 `startActivity`」。这套机制完全可以抽成独立 App。

---

## 二、BootTask 做了什么

### 首页（规则列表）
```
┌──────────────────────────────┐
│         添加规则              │
├──────────────────────────────┤
│ [启用] 开机完成 -> 等待3秒后打开应用 com.baidu.carlifevehicle │
│ [启用] 屏幕解锁 -> 静音        │
└──────────────────────────────┘
```
- 点击任意规则 → 弹窗：**删除 / 启用·停用 / 取消**

### 添加规则页
| 字段 | 选项 |
|---|---|
| 触发事件 | 开机完成（`BOOT_COMPLETED`）/ 屏幕亮屏（`SCREEN_ON`）/ 屏幕解锁（`USER_PRESENT`） |
| 执行动作 | 打开应用 / 关闭应用 / 静音 / 取消静音 |
| 执行前等待秒数 | 任意整数，默认 0 |
| 选择应用 | 列出所有带桌面的已安装应用（标签+包名），点选即回填 |

### 触发与执行链路
```
BootReceiver（静态注册，最高优先级）
    ├ BOOT_COMPLETED / LOCKED_BOOT_COMPLETED  → ExecService(event=boot)
ExecService（常驻 Service，动态注册 DynReceiver）
    ├ SCREEN_ON   → event=screen_on
    └ USER_PRESENT→ event=unlock
ExecService.run()（工作线程）
    └ 逐条匹配 enabled 且 event 相同的规则
        ├ delay>0 → Thread.sleep(delay*1000)
        └ exec(): open/close/mute/unmute
```
- 规则存 `shared_prefs/rules.xml`，格式为 JSON 数组（`org.json`，Android 内置）
- 「打开应用」：`PackageManager.getLaunchIntentForPackage(pkg)` + `FLAG_ACTIVITY_NEW_TASK` + `startActivity`
- 「关闭应用」：`ActivityManager.killBackgroundProcesses(pkg)`（仅能杀后台，非 root 无法 force-stop——这是 Android 限制）
- 「静音/取消静音」：`AudioManager.setRingerMode(0 / 2)`
- 日志 TAG 统一为 `BootTask`

---

## 三、源码结构

```
BootTask/
├── build.sh                     编译、合并诊断/日志下载类、签名
├── apktool.yml                  apktool 工程配置 (minSdk 8)
├── AndroidManifest.xml          权限 + 组件声明
├── src/com/boottask/
│   └── BootDiagnostics.java     持久化诊断日志 + 日志下载页入口
├── smali/com/boottask/
│   ├── MainActivity.smali       首页：列表 + 添加 + 长按弹窗删除/启停
│   ├── EditActivity.smali       添加页：事件/动作/延迟/选应用
│   ├── AppPickActivity.smali    应用选择页（queryIntentActivities）
│   ├── BootReceiver.smali       开机广播接收器
│   ├── ExecService.smali        执行引擎 + 动态注册屏幕事件
│   ├── DynReceiver.smali        SCREEN_ON / USER_PRESENT 接收器
│   ├── RuleStore.smali          规则读写（SharedPreferences + JSON）
│   └── Util.smali               标签映射、描述串生成、Toast、数组适配器
└── dist/BootTask_v1.3.apk       成品
```

UI 全部**代码构建**（不用布局 XML）；执行主体保持 smali，仅诊断与日志下载复用 Java/D8。

---

## 四、构建

```bash
bash BootTask/build.sh          # Linux（本仓库 CI/开发机）
bash BootTask/build_win.sh      # Windows Git Bash
```

两个脚本等价：全新临时目录 **glob 全量拷贝 + 全量编译**（v1.6.26 起不再手工维护类清单——
「两处清单都要加新类」的坑反复复发，glob 后新增文件自动进包；logxfer 共享目录里的
CarLife 专属类拷入后剔除，公共类若反向依赖被剔类会编译报错 fail-loud），
合并 apktool 的 smali dex，注入未压缩二维码资源，v1 签名 + verify。默认产物名跟随版本号。
logxfer 是两工程共享外部源码（`02_补丁脚本/logxfer_src`），被移动/改名会让编译静默断掉——
脚本已加提前断言。

## 五、安装与激活

```bash
# 注意：仓库 *.apk 走 Git LFS，没装 git-lfs 时拷出来的是 130 字节指针文本，装必失败
git lfs pull --include="BootTask/dist/*"   # 先拉真包（file xxx.apk 应显示 Zip archive）
adb install -r dist/BootTask_v1.3.apk
# 首次打开 App 后，添加一条规则并确认显示「[启用]」；
# 重启后点「下载日志」，扫码即可取回 boottask.log 与 diagnostic.txt。
```

> Android 4.4/5.x：安装后先打开一次，并确认至少存在一条启用的规则。
> Android 6+：需要额外在系统设置里授予「自启动/后台运行」权限，部分 ROM 还需关闭省电限制。

---

## 六、v1.2 MuMu 模拟器实测记录

测试机：MuMu 模拟器 Android 4.4.4（API 19），1440×810

| # | 用例 | 结果 |
|---|---|---|
| 1 | 安装、启动，界面渲染 | ✅ 首页/添加页/应用列表 3 页正常 |
| 2 | UI 添加规则：开机完成 → 等待 3 秒 → 打开 CarLife | ✅ 落盘 `rules.xml`：`{"action":"open","pkg":"com.baidu.carlifevehicle","enabled":true,"delay":3,"event":"boot"}` |
| 3 | 模拟开机广播 `am broadcast -a android.intent.action.BOOT_COMPLETED -n com.boottask/.BootReceiver` | ✅ 日志 `boot completed, start ExecService` → `rule matched, executing` → `launched com.baidu.carlifevehicle`；前台变为 `com.baidu.carlifevehicle/.CarlifeActivity` |
| 4 | 静音动作（延迟 2 秒） | ✅ `ringer -> SILENT`，`dumpsys audio` 中 muted streams 由 `0x0` 变 `0x1a6` |
| 5 | 屏幕亮屏 → 取消静音 | ✅ 按电源键熄屏再亮屏，日志 `screen_on` 规则命中 → `ringer -> NORMAL`，muted streams 复位 `0x0` |
| 6 | 规则列表显示 | ✅ `[启用] 开机完成 -> 等待3秒后打开应用 com.baidu.carlifevehicle` / `[启用] 屏幕解锁 -> 静音` |

v1.3 已通过 Java 编译、apktool 打包、反编译复核、ZIP 完整性与纯 v1 签名验证；运行态待车机实测。

截图见 `../../_mumutest/bt1_main.png`、`bt2_edit.png`、`bt7_rulelist.png`、`bt8_rulelist_fixed.png`、`bt6_boot_fired.png`（CarLife 被拉起）。

---

## 七、踩坑记录（改 smali 造 App 才有的坑）

1. **Dalvik 校验器不允许汇合点寄存器类型不一致**
   `VFY: rejected Lcom/boottask/Util;.describe` —— 同一个 v2 在一个分支里是 `int`、另一个分支里是 `String`，两条路径汇合（label 处）即触发 `VerifyError`，App 一打开对应页面就闪退。
   **解法**：给寄存器定「类型责任制」——`v1/v4` 只放 String，`v2/v3` 只放 int；把带分支的逻辑拆到**只有 early return、没有汇合点**的小方法里（`enabledTag` / `delayText` / `pkgText`）。

2. **`try/catch` 的 catch 入口也是汇合点**
   同一个寄存器在 try 路径是 `String`、catch 路径是 `Throwable`，同样可能被判失败。最省事的办法是干脆不用 try/catch（全用 `optString/optInt/optBoolean`，不抛异常）。

3. **`android:label` 可以写中文字面量**，不必建 `strings.xml`；不加 `android:icon` 时用系统默认图标，4.4 显示正常。

4. **4.4 的 `am broadcast` 不支持 `-p <package>`**，只能 `-n <pkg>/<receiver>` 指定组件；`am start` 后 `input tap` 生效需要真实坐标系（用 `uiautomator dump` 取 bounds，屏幕 1440×810 vs 截图 1080×608 有缩放，别照截图坐标点）。

5. **规则用 JSON 存 SharedPreferences** 是最省事的做法（`org.json` 是 Android 内置，无第三方依赖）。

6. 若有 GUI 脚本改 `shared_prefs/*.xml`，务必 `chown <app uid>:root`（MuMu 的 `chown` 不支持 `-R`，一次只能一个文件），否则 App 读不到 prefs（详见 CarLife 那边的同类坑）。

## v1.6.14 手机传 APK 到车机（免 adb）

> ⚠ **v1.6.28 起本功能已拆出**到独立 App「车机文件管家」（`FileMgr/`，`com.carfiles`），
> 本 App 的 18082 上传服务与「接收 APK 并安装」页已移除；下面内容为历史记录。

**入口**：主界面 →「传文件到车机」→「接收 APK 并安装」。

**流程**：车机打开接收页（起 HTTP 18082，二维码指向 `http://<车机IP>:18082`）→ 手机连同一网络（直连/热点/WiFi 均可）扫码或手输地址 → 手机浏览器选 APK 上传 → 车机收到即自动安装（可关）。

**安装的两条路**：
- 有 root：`su -c pm install -r <path>` 静默安装，全程无感。
- 无 root：`ACTION_VIEW` 拉起系统 PackageInstaller，车机上点一下「安装」。前提「未知来源」开关打开——关着时提示去设置开（root 时 App 会帮忙打开）。
- 4.4 上 `file://` 传给安装器是允许的（7.0 才禁），所以免 root 可行。

**实现要点**（改坏了按这个排查）：
- `UploadServer.java`：独立于 CarLife 仓库的 LogHttpServer（共享文件不动它），端口 **18082**，复用 `LogHttpServer.localIps()` 的 IP 优先级（直连 > WiFi > 热点 > 有线）。
- multipart 手写流式解析：按块扫 `\r\n--boundary`，**块尾保留 分隔符长度-1 字节**进下一轮（跨块边界不漏字节——否则 APK 尾部缺字节，安装报"解析包失败"）。已用 curl 实测 md5 一致。
- 上传文件落 `getExternalFilesDir/inbox/`（4.4 起写自己目录无需存储权限）。
- `Expect: 100-continue` 必须回 `HTTP/1.1 100 Continue`，否则部分客户端会卡住不发包。
- 服务随接收页 onStart/onStop 启停（页面关掉即放端口，不常驻）。
- assets：`recv.html`（车机二维码页，用 qrcode.js）、`upload.html`（手机上传页，XHR 进度条）。

**测试技巧**：`adb forward tcp:18082 tcp:18082` 后在 PC 上 `curl -F "file=@x.apk" http://127.0.0.1:18082/upload` 即可模拟手机上传（注意 Git Bash 的代理环境变量会劫持 127.0.0.1，要 `--noproxy '*'`）。

## v1.6.15 文件管理器 + 应用管理（手机遥控）

> ⚠ **v1.6.28 起本功能已拆出**到独立 App「车机文件管家」（`FileMgr/`，`com.carfiles`），
> 本 App 已移除三个文件按钮与 7 个相关类（详见文末 v1.6.28 记录）；下面内容为历史记录。

**入口**：主界面 →「文件管理器」/「传文件到车机」区。

**架构**：车机只跑 HTTP 服务 + 显示二维码，**所有操作在手机浏览器里做**（车机屏小，触屏操作不便）。

- 端口 **18083**，每次打开页面随机生成 8 位访问码（SecureRandom；鉴权失败强制延迟 300ms 防爆破），重启页面会变
- 手机打开 `http://车机IP:18083/fm.html?k=XXXXXX` 即可：浏览/下载/上传/新建目录/重命名/删除/复制粘贴/搜索/文本编辑/安装 APK
- **root 模式**勾选后可看/改系统目录（/etc、/system…），车机 eng 版可用；写系统文件走临时文件 + su cp 回目标（并 chmod 保权限位；非原子替换，但避开 shell 引号转义坑）
- **应用管理**（fm.html 顶部按钮）：列出车机全部应用（按第三方/系统筛选、按名称/包名搜索）→ 一键**卸载**或**启动**
  - 卸载两条路与装 APK 对称：有 root `pm uninstall` 静默（可选 -k 保留数据）；无 root 拉起系统卸载确认界面，车机上点一下确定
  - 不提供批量卸载系统应用（防手滑把车机搞砖），单个系统应用卸载会在文案里标注风险

**车机端二维码页**：左右排版（左二维码/右地址+说明），小屏（1024x600）也能显示全。

**实现要点**（改坏了按这个排查）：
- `ShareServer.java`：REST API（/api/list /api/read /api/write /api/op /api/apps /api/install /api/info /api/zip），`k=` 访问码鉴权；WakeLock 防息屏后 socket 失效；操作日志实时推到车机页面
- `FileOps.java`：root 模式用 `ls -la <dir>/` 解析（**尾斜杠必须加**——/sdcard 是软链接，不加只列链接本身一行）；Android 4.4 toolbox 的 ls 目录行没有 size 列，正则要兼容；su 超时 12s（卡授权弹窗快速失败），探测结果缓存 30s（授权后要等缓存过期或点「重试 root」）
- `AppManager.java`：卸载/启动；静默卸载后二次确认包真的没了（pm 偶发假成功）
- 测试坑：MuMu 截图是缩放图（1080 宽），**实际屏幕 1440x810**，input tap 坐标要按 wm size 算；MuMu 的 su 管理器不记住授权、重装后重置

## v1.6.16 诊断报告新增「P2P 角色 + 双连判读」

依据 10-01 车机日志实锤的断联机制（wlan0 连第三方热点 → 2.5 分钟后 P2P 组被拆），诊断快照新增自动判读段：

- **车机角色**：本机拿 192.168.49.1 = GO（SoftAP 在车机上跑）；其他地址 = client（GO 是手机）
- **双连告警**：P2P 组活跃且 wlan0 有 carrier/IP 时，直接输出大段 ⚠——TCC893x 单射频异信道并发 → RTT 尖刺（亿连弹「WLAN 速率低」）→ 驱动拆组（断联），并给出处置建议（关热点/取消保存）

用法不变：复现断连前后各开一次日志页，看这段 + 计数器增量即可定位。

## v1.6.17 直连保护（防热点双连断联，免 root）

**依据**：10-01 车机日志实锤——P2P 直连组活跃时 wlan0 连上安卓热点（172.29.200.x，ANDROID_METERED）→ 单射频异信道双连 → 2.5 分钟后组被拆（先弹「WLAN 速率低」后断联）。

**主界面新增「直连保护」分区（免 root，走 WifiManager，4.4 只需 CHANGE_WIFI_STATE）**：

- **开启直连保护**：后台 Service（`P2pGuard`）每 8 秒巡检 `ip -f inet addr`：
  - P2P 组接口（p2p*，192.168.49.x）活跃 且 wlan0 拿到非 49 网段 IP → **立即 disableNetwork(netId)+disconnect()**：断开热点并禁止自动重连（**配置保留**）
  - 组活跃但 supplicant 正在关联（ASSOCIATING/HANDSHAKE/COMPLETED）→ 提前切断
  - 组不存在 → 不动作，**热点模式照常可用**
- **立即检查并断开热点（单次）**：不开守护，手动跑一次巡检
- **恢复热点自动连接**：把所有被禁用的已保存网络重新 enable（用热点模式前点这个）
- 状态行实时显示：守护状态 + 最近动作 + p2pguard.txt 日志尾部（`files/log/p2pguard.txt`，随日志 zip 带出）

**实现要点**：
- `P2pGuard.java`：START_STICKY 服务；`ip -f inet addr` 按 `数字: 接口名` 分段解析 inet；startService 是异步的，UI 点完按钮延迟 1.2s 再刷状态（否则读到旧值）；readLog/logFile 支持外部传 Context（守护没启动过时 sCtx 为 null）
- 6.0+ ROM 上 disableNetwork 可能 SecurityException——捕获后写日志提示手动处理；车机 4.4 无此限制

## v1.6.26 热点一键攻坚 + Bug 大修 + 主界面卡片化重构

**背景**：rebase 上游 v1.6.22~25 后做了一轮全量代码审查（WifiRateProbe / LowRateFix /
MainActivity / HotspotProbe / FileShareActivity / AudioMonitor / BootDiagnostics / P2pGuard），
修掉 6 个真 bug，并把主界面从「40+ 个按钮平铺」重构成分区卡片。

### 一、审查修出的 Bug（P0×1 / P1×2 / P2×3）

| 级别 | 文件 | 问题 | 修法 |
|---|---|---|---|
| **P0** | WifiRateProbe | `mHandler.post(runProbe)` 把**最长 120 秒**的 ping 循环跑在**主线程**——点「开始测 RTT」整页冻结直到 ANR | 改独立线程 `new Thread(...).start()`（探测只写日志，不动 UI） |
| **P1** | WifiRateProbe | `pingOnce` 丢弃 rc、解析出的 `time=` 没用上；ping 失败（参数不支持/无二进制）时拿墙钟当 RTT → **假阴性报「链路良好」** | 重写 `pingRtt()`：优先解析 `time=`；rc≠0 按超时计；二进制不存在返回 -2 并在日志里明说 |
| **P1** | LowRateFix | `clearSavedNetworks` 先 `removeNetwork`（**永久删除**，还原按钮恢复不了，用户要重输密码），与「还原恢复全部网络」文案矛盾 | 改**禁用优先**（disableNetwork 可逆、同样掐断自动重连），禁用失败才删并在结果里警告 |
| P2 | WifiRateProbe | `findPeer()` 对无空格畸形行 `substring(-1)` 越界 → 整轮探测被 catch 吞掉 | 加 `indexOf(' ')<=0` 跳过 |
| P2 | WifiRateProbe | `sLast` 在「探测结束」行之前取，UI 永远缺最后一行 | 移到收尾日志之后 |
| P2 | MainActivity | 合并冲突残留：`@Override` 被并进注释行；一键攻坚按钮连点会起两个线程抢 hostapd | 拆回独立行；运行中 `setEnabled(false)` |

### 二、主界面 UI 卡片化重构

- 新增 `card(root, title, desc, right?)` / `addIn(card, v)` 辅助方法：**10 个分区全部改为
  「白底圆角卡片 + 左侧 4dp 色条标题 + 说明文字置顶」**，按钮/状态卡在卡片内部
- 说明文字从「按钮堆完后面跟一段灰字」移到标题下方——先看这区是干嘛的，再看按钮
- 去掉裸分隔线、每区 topMargin 统一 10dp、卡内统一 6dp
- 状态类 TextView（守护/探测/RTT/修复/监控）保留原字段与刷新逻辑，仅入卡片
- 页面仍由 ScrollView 包裹（车机 1024×600 矮屏可滚）

### 三、构建管线根治：类清单改 glob

- 「cp 段 + javac 段两处清单都要加新类」的坑反复复发（build.sh 曾长期停在 v1.5 的 2 个类，
  本版刚补 19 个又立刻漏掉上游新增的 LowRateFix/WifiRateProbe → javac 报错才暴露）
- **build.sh / build_win.sh 双双改为 `*.java` glob 拷贝 + `find` 全量编译**：新增文件自动进包
- logxfer 共享目录里 CarLife 专属类（Qr* 依赖 API17 `@JavascriptInterface`、BtGuard/
  LogXferEntry/NoBtFallback/SessionLog 用不到）拷入后 `rm -f` 剔除；公共类若反向依赖被剔类
  会编译报错（**fail-loud**，不会静默出残包）

### 四、一键攻坚（沿用本版另一提交，rebase 到 1.6.25 之上）

`HotspotProbe.attackOnce()`：反射 setWifiApEnabled → 读 AP 状态/配置/netcfg 192.168.43.x；
反射死且有 root 走 Plan B（探测网卡 → hostapd → ifconfig → dnsmasq）；结论行 `【攻坚结论】`
全程落日志。零 adb 工作流：手机传 APK（18082）→ 车机点一键攻坚 → 18081 扫码取 zip。

**验证**：Linux 构建通过；dex 含全部类（boottask 21 类 + logxfer 公共 3 类，共 122 个引用），
QrBadge/BtGuard/SessionLog 已剔除；新字符串（一键攻坚/热点探测与一键攻坚/attackOnce）全在；
versionCode 33 / 1.6.26；v1 证书 SHA-256 与历史版本一致。

### v1.6.27（开机静音升级：日志里开机自启的软件直接关掉）

用户需求原话：「日志里有开机打开的软件，开机静音这个功能直接把相关的软件关了，这样肯定静音了」。

- **「🔇 开机静音：选日志里开机自启的软件直接关掉（可多选）」**（原「设置开机自动静音」按钮改造）：
  1. 数据源 `AudioMonitor.bootCandidates()`：① 开机日志 `audio_monitor.txt` 里的
     「🟢 新进程」行（带 HH:mm:ss 首现时间——就是日志里的「开机打开的软件」）
     ② 当前 `ps` 里在跑的应用包名（补监控首轮建档之前就起来的漏网进程）；
     已剔除无 `.` 的 native 守护进程、SystemUI、桌面、本程序自己
  2. 多选弹窗（预勾当前目标）→ 保存为拦截目标 **+ 自动建 15 秒静音兜底规则**（双保险：
     root 杀得掉就杀，杀不掉 15 秒静音保底）
  3. 保存后**当场试杀一轮**（`AudioMonitor.killNow()`，后台线程过 su 授权）并弹结论
- **拦截能力升级（AudioMonitor）**：
  - 拦截目标单个 → **多个**（新 prefs 键 `blockPkgs` 逗号分隔，旧单目标键兼容读）
  - **root 下 `am force-stop`**：免 root 的 `killBackgroundProcesses` 杀不了前台
    （正在播的收音机恰恰是前台）；force-stop 前台也能杀，且应用进 stopped 状态
    **下次开机不再自启**（手动打开才恢复）——这才是「肯定静音了」的关键
  - 免 root 保持原路径：杀不掉 → 连续 2 轮存活仍触发 MuteGuard 静音兜底
  - **取消按钮**一并清掉静音规则 + 关软件拦截
- **附带修 P1（主线程 ANR 源）**：巡检 tick 原跑在 Service 主线程 Handler 上，
  里面 ps(最长 6s)+dumpsys audio(最长 8s) 两次阻塞执行 —— 与 v1.6.26 修的
  WifiRateProbe 同款问题。改独立线程 `AudioMonitor`，onDestroy interrupt 退出
- 开机杀的时序：`BOOT_COMPLETED` → `BootAudioReceiver` 拉起服务 → 首轮 tick 即查杀
  （不等新进程记录，先于监控启动的收音机也逃不掉）

**验证**：Linux 构建 0 error；dex 含 blockPkgs / force-stop / bootCandidates / killNow /
四个新界面文案；versionCode 34 / 1.6.27；v1 证书与历史一致。**实机未跑**（上车机点一遍即可）。

### v1.6.28（文件管理整体拆分为独立 App「车机文件管家」）

用户需求：「把文件管理这个功能，提取成一个新的 apk，原来的关于文件管理的不要了」。
新 App 见同仓库 `FileMgr/`（包名 `com.carfiles`，应用名「车机文件管家」）：

1. 扫码上传安装 APK（18082，原「接收 APK 并安装」原样搬家）
2. 卸载软件（**新增**车机屏原生列表 `AppListActivity` + 手机 `fm.html` 应用页，双入口；
   后端都是搬家过来的 `AppManager`：root 静默 `pm uninstall`，免 root 拉系统确认框）
3. 文件管理**含 U 盘**（原「手机遥控车机文件」+「车机本地文件管理器」搬家，
   `FileOps.removableMounts()` 解析 `/proc/mounts` 自动探测 U 盘/外置 SD 进 roots 和快捷跳转）

本 App（BootTask）移除（用户选「彻底删干净」，不留提示）：

- 主界面「文件管理」分区整块（3 个按钮 + onClick 三个分支 + 3 个字段）
- 7 个类：`FileShareActivity` / `ShareServer` / `FileManagerActivity` / `ReceiveActivity` /
  `UploadServer` / `ApkInstaller` / `AppManager` —— **`FileOps` / `AdvActions` 保留**
  （规则执行、P2pGuard、NoRootFixes 都在用；AppManager 无其他引用者）
- Manifest 3 个 Activity 条目 + `assets/logxfer/` 的 `fm/recv/upload.html`（3 个资产）
- 权限逐个核对**全部保留**：WakeLock/MulticastLock→NoRootFixes、Bluetooth→LowRateFix/P2pGuard、
  其余 WiFi/存储→现存代码
- **保留**：日志下载 18081（`LogHttpServer`/`LogDownloadActivity` 是 logxfer 共享源码，不
  属文件管理）、`FileOps`/`AdvActions`
- 分区注释编号顺位重排（原「分区四」没了，四点五~五 顺位改成 四~九）

**验证**：构建 0 error；条目级对比 12→9（正好少 3 个 html，无其他差异）；dex 里 7 个被删
类串全部消失、`MainActivity`/`AudioMonitor` 在、无 `com.carfiles` 串；versionCode 35 /
1.6.28；v1 证书与历史一致。**实机未跑**。

### v1.6.29（vc36，2026-10-12）：直连免打扰——自动同意手机连入（P2P 配对弹窗）

用户需求：「每次直连的时候，车机都会弹出是否让手机连接的弹窗」——这是 AOSP 4.x 的
WiFi Direct「组加入请求」弹窗（手机向车机组申请加入时框架发
`WIFI_P2P_CONNECTION_REQUESTED`，系统 Settings 侧接收器弹框要用户点「允许」）。
而「允许」的真实动作只是框架的**隐藏**方法 `WifiP2pManager.requestGroupInfo(WifiP2pDevice)`
——弹窗的允许按钮调的就是它。

- 新增 `P2pAutoAccept.java` + `P2pAutoAcceptReceiver.java`（**Manifest 静态注册**，
  进程被杀也接得住——直连配对时用户不该被弹窗拦住）：
  ① 收到广播 → 读 EXTRA_DEVICE（反射 `getDeviceName`/`getDeviceAddress`，多级降级）
  ② 反射调隐藏 API `requestGroupInfo(WifiP2pDevice)` 完成「自动允许」
  ③ 记录累计请求数 + 最近设备名 + 结果（日志进 boottask-logs.zip，主界面状态行可见）
- 隐藏 API 缺失/ROM 差异一律**只记日志不抛**（缺方法只说明该 ROM 弹窗消不掉，不崩）
- 主界面新增分区「直连免打扰」：开启/关闭按钮 + 状态行（开关态+累计次数+最近设备）；
  收到请求时也会记账（即使开关关着），用来区分「广播没发给第三方」与「自动同意没生效」
- 构建脚本默认产物名改为**从 manifest versionName 推导**（写死会静默覆盖上一版成品，
  已踩过一次，git 恢复才没丢产物）

**验证**：构建 0 error；条目级 9→9 无差异；dex 含 P2pAutoAccept/P2pAutoAcceptReceiver/
requestGroupInfo/wifi_p2p/新文案；versionCode 36 / 1.6.29；证书 d2519f98 一致。**实机未跑**
（上车机：开启后连一次直连，看状态行「累计收到配对请求」是否 +1）。

### v1.6.30（vc37，2026-10-12）：直连免打扰改用**无障碍自动点弹窗**（修 v1.6.29 的 P0）

**v1.6.29 的功能是无效的，写错了。** 那版假设 framework 有
`WIFI_P2P_CONNECTION_REQUESTED` 广播 + 隐藏方法 `WifiP2pManager.requestGroupInfo(WifiP2pDevice)`，
并把来源写成"标准做法"。用 **android-all 4.4 全量 jar（含 @hide）**逐项复核，三条全错：

| v1.6.29 假设 | 4.4 framework 实测 |
|---|---|
| `WIFI_P2P_CONNECTION_REQUESTED` 广播 | **不存在**，P2P 只有 6 个标准 action（STATE/PEERS/CONNECTION/DISCOVERY/THIS_DEVICE/PERSISTENT_GROUPS） |
| `requestGroupInfo(WifiP2pDevice)` | **不存在**，只有 `requestGroupInfo(Channel, GroupInfoListener)`（查组信息，不收设备） |
| `EXTRA_WIFI_P2P_DEVICE` = `...extra.WIFI_P2P_DEVICE` | 真值是 `wifiP2pDevice`（key 也写错了） |
| `acceptGroupInvitation` | 不存在 |

后果：接收器永不触发，`accept()` 必抛 NoSuchMethodException——不崩（防御写得好）但**功能静默无效**。

**这版的正解（用户提出的方案，已采纳）**：4.4 上唯一能拿到"弹窗出现了"的合法途径是
**无障碍服务**（系统弹窗也在可访问性树里）。

- 新增 `P2pDialogClicker extends AccessibilityService`：
  收 `TYPE_WINDOW_STATE_CHANGED` / `TYPE_WINDOW_CONTENT_CHANGED` →
  `getRootInActiveWindow()` 遍历 → 命中"确定/允许/连接/OK…"同意按钮 → `performAction(ACTION_CLICK)`
- 删掉假的 `P2pAutoAcceptReceiver`（含那个不存在的广播 action）
- `P2pAutoAccept` 退化为开关 + 计数 + 状态（不再自己做动作）
- **误点防护是硬约束**（无障碍能点任何界面，代价很大）：
  ① 不碰自己的窗口；② 必须同时出现 P2P 场景特征文本才点；③ 见到"取消/拒绝/不允许"立刻放弃；
  ④ 同意按钮判定"排除优先 + 短文本精确匹配"（"不允许连接"不会因含"允许"被点）；
  ⑤ 3 秒冷却防连点；⑥ 全程落日志（含为什么没点）
- 主界面分区：开启/关闭 + **①去系统设置启用无障碍服务**（必须用户在系统里手开，系统不给自动开）
  + **②立刻测试一次**（弹窗在场时点它验证文案规则是否匹配）+ 状态行（已点 N 次/错过 M 次/无障碍服务启用态）
- `build.sh` / `build_win.sh` 的 app_name 改法从"整文件重写"改成"只替换那一行"，
  不再冲掉 `res/values/strings.xml` 里的 `accessibility_desc`（BootTask/FileMgr 同步）
- 4.4 兼容注意：`AccessibilityEvent.getText()/getSource()` 在 stub 里声明在父类
  `AccessibilityRecord` 上，本类一律用 `getRootInActiveWindow()` 重新取树，绕开编译坑

**验证**：构建 0 error；aapt2 真编译了 `res/xml/accessibility_service.xml`（属性名都对，
若编错 aapt2 会报错）；条目 9→11（+xml +无变化）；dex 含新类且**已无** `P2pAutoAcceptReceiver`
与 `WIFI_P2P_CONNECTION_REQUESTED` 残留；resources.arsc 里 app_name=开机任务 1.6.30 +
accessibility_desc 都在；versionCode 37 / 1.6.30；证书 d2519f98 一致。**实机未跑**。

> ⚠ 装之前先在系统「设置→辅助功能」里手动启用「开机任务·直连自动允许」，
> 不然开关打开也不生效（状态行会显示"未启用"）。

### v1.6.31（vc38，2026-10-12）：P2pDialogClicker 三处修复

- **P0**：拒绝词整窗短路删除——配对弹窗本来就有「取消/拒绝」按钮，原版见到即放弃，
  带取消的弹窗永远不点，功能空转。拒绝词只保留在 isAcceptText 里修正按钮判定；
  同意词表补「允许连接/始终允许/接受并连接」
- **P1**：高频日志节流（同 key 10s 一条）；**P2**：修 root 双 recycle（4.4 抛 ISE）
- MuMu 4.4.4 实测：无障碍服务绑定成功、扫描判定正常、无误点、不崩

### v1.6.32（vc39，2026-10-13）：后台扫描抓现行 + 扫描静默（把「速率低」头号嫌疑做成证据链）

**背景**：亿连「WiFi传输速率低」= 每 2s ping 对端、RTT>200ms 连续 3 次（v1.6.24 复刻）。
RF 环境已排除后，头号未证实嫌疑是**后台 WiFi 扫描把单射频踢离信道**。要把真实原因抓出来，
需要数出扫描频率并与 RTT 尖峰做时间关联——原设计用 logcat 抓 wpa_supplicant 扫描日志，
**被 10-01 车机日志判死**：

- Android 4.1+ 第三方 App 的 logcat 只能读**自己 uid** 的日志（READ_LOGS 变签名权限）：
  diagnostic.txt 的 logcat 段 233 行全是本 App 自己的 pid 2697，-s 过滤的
  ActivityManager:I / AndroidRuntime:E 一条都没出来 → WifiService/wpa 扫描日志拿不到。

**换的口子（免 root 零权限）**：`SCAN_RESULTS_AVAILABLE_ACTION` 广播——系统每完成一次
WiFi 扫描（不管哪个 App/框架发起）必发这条全局广播，注册即收。

- 新增 `ScanCatcher extends Service`：
  - 会话式接收器（beginSession/endSession 引用计数，可与 RTT 探测重叠）；
    静态 API（beginSession/eventsBetween/eventCount）供 WifiRateProbe 关联
  - 独立 60 秒计数模式（主界面①）：背景扫描频率 + 分级判定，落
    `files/log/scan_catcher.txt` + `/sdcard/boottask/scan_catcher.log`
  - 如实交代局限：广播只能证明「发生了几次」，**点不了名**（发起点在 WifiService 日志里，
    本 App 读不到），定位靠「静默前后差分」
- 新增 `ScanSilence`：四步静默 + 逐步如实报成败
  - ① `settings put global wifi_scan_always_enabled 0`
  - ② `settings put global wifi_supplicant_scan_interval_ms 300000`（键名/单位 javap 复核自
    4.4 `Settings$Global`；**老键 wifi_scan_throttle_enabled 是 Android 7+ 的、4.4 上无效**）
  - ①②在本车必被拒（WRITE_SECURE_SETTINGS 是签名权限；10-01 日志实锤连 settings get 都是
    「无权限读取」）→ 失败时保留命令输出原文 + 给电脑端 adb 一条命令（shell uid 有权限，免 root）
  - ③ 禁用全部已保存 WiFi（disableNetwork，CHANGE_WIFI_STATE 普通权限**必成**——supplicant
    不再为它们扫描/漫游，免 root 唯一一定落地的硬手段）
  - ④ 高性能 WiFi 锁；`undo()` 重新启用网络 + 恢复 settings（原值没读到就给 adb 还原命令）
- `WifiRateProbe` 报告插入【② 后台扫描关联】节（原②③顺延为③④）：
  - pingLoop 记录每个超 200 尖峰的起点；关联窗口 = 尖峰前 1s ~ 后 4s
    （扫描广播在扫描完成时才发出，被拖高的 ping 必落在该区间）
  - 分级：窗口 0 扫描 → 扫描排除；≥70% 尖峰落窗且 ≥ 随机期望 2 倍 → ★强相关定罪；
    中度/弱相关如实报（随机期望按「每尖峰 5s 窗 / 总时长」折算，防误判）
  - 结论并进界面 verdict 行
- 主界面新分区「后台扫描抓现行 + 扫描静默」：①数扫描 60 秒 ②扫描静默 ③还原 + 状态行
- `BootDiagnostics.dumpLogcat`：加 WifiService/wpa_supplicant/WifiStateMachine/WifiNative
  标签 + 开头如实说明「本 App 只能读自己的 logcat，扫描抓现行请用『数扫描』」；
  诊断快照 settings 键表同换 supplicant 间隔键
- 系统修复⑤ 与 adb 清单 #5 同步换成 4.4 真键（原 throttle 键写进去无效 = 等于没修）
- **apktool.yml 版本漂移修复**：此前停在 37/1.6.30（manifest 已 38/1.6.31），本次两者对齐 39/1.6.32

**验证**：构建 0 error；dex 含 SCAN_RESULTS/新类/新文案全 OK；条目数不变（10，无新桌面入口）；
versionCode 39 / 1.6.32（二进制 Manifest 复核）；smali 寄存器 lint 通过（v0-v15）；
D8 的 `java.lang.Runnable not found` 警告经独立重建 1.6.31 A/B 对照，确认为**工具链既有**
（1.6.31 在 MainActivity$7 上同款），非本版引入。**实机待跑**。

**车机闭环用法**（抓现行→定罪→固化）：
1. 车机开着 WiFi（不必连手机）→ 点『① 数扫描 60 秒』记下背景频率；
2. 点『② 扫描静默』（③ 禁保存网络必成；①② 被拒会给 adb 命令，电脑执行后即生效）；
3. 复测『① 数扫描』+『测 RTT』：频率/尖峰大降 = 扫描定罪（保持 adb 设置固化）；
   没降 = 框架周期/位置扫描 → 执行 adb 命令后再复测。

### v1.6.33（vc40，2026-10-13）：WiFi 省电状态观测（博通 bcmdhd「省电断流」线索）

**线索（用户给的）**：博通 bcmdhd 驱动/固件的动态省电是 RTT 尖峰的经典来源——射频按
DTIM beacon 唤醒，首包时延 100~500ms，正好撞亿连「速率低」的 200ms 阈值。分析结论：
**值得加，而且是个观测盲区**——

- BootTask 早有「关 WiFi 省电」的杠杆（QuickRepair root 版 / adb 清单#1 `iw set power_save off`），
  诊断快照里也早有「GO 省电状态」段（v1.6.2）——但它跑的是 `su -c iw ...`，**这台车没 su**，
  修复按钮 hasRoot 短路 → 省电开关的真实状态在这台车上**从未被读到过一行**
- GET 操作（iw get / iwconfig / iwpriv get_power）**免 root 就能读**，缺的只是观测层

新增 `WifiPowerSave`（免 root 三视角采样，互为备份——这台 telechips 到底带哪套工具本身是未知数）：
- `iw dev <iface> get power_save`（nl80211 主力）· `iwconfig <iface>`（WEXT，
  解析 Power Management 行）· `iwpriv <iface> get_power`（用户线索命令；不支持就如实记
  `unsupported`——这本身也是驱动栈情报）
- 接口名解析 `iw dev`（免 root 可读）退回 wlan0；采样带 1.5s TTL 缓存（`cached()`）与
  新鲜采样（`sampleOnce()`）两档
- **诚实边界**（写进类注释与诊断判读）：iw/iwconfig 看到的是「驱动省电开关」；博通**固件内部**
  自适应省电不在此视图内 → 所以观测靠「尖峰时刻采样 + 空闲轨迹采样」让时间相关性说话

接入点：
- `WifiRateProbe`：探测启动/结束各采一次；pingLoop 里**每个 RTT>200 尖峰时刻采一次**
  （最多 5 次，缓存 1.5s 保证每次新鲜）→ 结论分级：尖峰时多为 on → ★省电嫌疑实锤方向
  （附 adb 关法）；全 off → 驱动级省电排除（其余嫌疑上升）；读不出 → 如实按未知处理
- `ScanCatcher` 60 秒数扫描：每 10s 顺带一条省电轨迹（空闲态 bcmdhd 动态 PS flapping 可见）
- `BootDiagnostics`：新增「WiFi 省电状态 v1.6.33（免 root）」段（放在 root 门之前，
  本车从此能看到数据）；判读说明一并写进段内

**验证**：构建/静态门禁（见版本记录）；**实机待跑**——第一份带省电数据的日志包
（一键攻坚/诊断快照/测 RTT 任一）就能告诉我们：这台车的 bcmdhd 到底带不带 iw/iwconfig/iwpriv、
以及省电开关此刻是 on 还是 off。

### v1.6.34 / v1.6.35（补记：变更记录在 git commit f486fade / 0a386b8f）
- v1.6.34：状态页瘦身（排查主线留守，其余分三页收纳）
- v1.6.35：低速蹲守常开自动记录 + 修规则列表白字隐形

### v1.6.40（vc47，2026-10-25）：无障碍点弹窗的触发关键字可自定义

用户需求：「有关键字了再点确定，关键字可以自定义」。

- 原 `P2pDialogClicker` 的场景特征词是写死的 `SCENE_TEXT`（内置 P2P 词表）；现在
  `P2pAutoAccept.sceneKeys()` 读 prefs `scene_keys`（逗号/分号/换行分隔，全角半角都认）：
  **设了自定义词就只认自定义词**，没设/留空走内置词表。窗口含任一词 + 有同意类按钮才点。
- UI：工具箱「按键」页新增「触发关键字」按钮 → 弹窗多行编辑（预填当前值）+
  保存 / 恢复默认词表；按钮文案显示当前是内置还是自定义（N 个词）。
- 无关键字跳过时的日志改为「窗口无触发关键字，跳过（pkg=…，自定义词表）」。

**验证**：构建 0 error；条目 10=10；dex 含 `sceneKeys/scene_keys/触发关键字/
恢复默认词表/窗口无触发关键字/自定义词表`；versionCode 47 / 1.6.40。**实机待验**：
设一个自定义词（如「配对」），连一次直连看是否照常自动点允许；再设个不相干的词，
确认弹窗不被点（日志出「窗口无触发关键字」）。

### v1.6.39（vc46，2026-10-25）：UI 页签化——车机屏整页不滚动 + 首页=常用

用户需求：「页面有点乱；都用点击操作，不要滚动」「首页放规则和声音，再加重启亿连/重启车机，其他的放第二页」。

**最终结构**：

| 页 | 页签 | 内容 |
|---|---|---|
| **首页 MainActivity** | **常用** | 横屏双列：左=我的规则（列表+添加）；右=声音（立即静音/抢占 0.6s/开机抢占/选自启软件关掉/取消开机静音）+ 设备（**重启亿连 / 重启车机**） |
| | **排查** | WLAN 速率低主线：测 RTT/数扫描/扫描静默/低速修复/蹲守（按钮两列四行 + 状态行限高 maxLines=5） |
| | **更多** | root 状态、下载日志、二级页入口（工具箱/Root 工具/已排除） |
| **工具箱 ToolboxActivity** | 监控 / 按键 / 工具 | 声音监控与拦截、P2P 弹窗自动允许 + 亿连按键转发、免 root 工具 |
| Root 工具 / 已排除 | — | 不变（仅去掉整页 ScrollView；内容本就一屏） |

- 机制：面板 onCreate 全预建，切页签只换 `setVisibility`；页签 52dp 大按钮、选中蓝底白字；
  规则/声音逻辑（RuleStore 反射、开机静音选择器）从 ToolboxActivity 原样迁入 MainActivity，
  Toolbox 只留监控/按键/工具三个页签；MainActivity 补了 `card(..., right)` 4 参重载。
- 新增 `NoRootFixes.rebootDevice`：`su -c reboot`，无 root 时如实提示手动重启（本车无 su）。
- 顺手修掉 MainActivity `wrStatusText` 双重赋值的孤儿 bug。

**验证**：构建 0 error；条目 10=10；dex 含 `buildDailyPanel/重启车机/rebootDevice/
callStore/showBootKillPicker/switchTab` + 1.6.38 全部功能串（MediaKeyRelay/maybeBootClaim/
net.easyconn.music.next/开机抢占音源）；签名验证通过；versionCode 46 / 1.6.39。
**实机待验**：首页三页签 + 工具箱三页签各点一遍——不滚动、按钮全能点、规则列表正常、
重启亿连生效、重启车机在无 root 时报提示。

### v1.6.38（vc45，2026-10-25）：亿连上一首/下一首 + 静音计数陷阱根治

**两个问题一次解决**（车机 2026-10-24 日志 + 按键检测照片双实锤）：

**① 亿连按键切音源**：车机面板/方控的「上一首/下一首」= 标准 `KEYCODE_MEDIA_PREVIOUS(88)`/`KEYCODE_MEDIA_NEXT(87)`，以**窗口键事件直发前台应用、不发 MEDIA_BUTTON 广播**。亿连不消费 → 落到德赛多媒体应用 → 音源被切成「多媒体」。

- **发现**：亿连 `BroadcastManager` 动态注册了 `net.easyconn.music.next/.previous/.play/.pause/.play.pause`，收到即 `ECSDK.sendBtnEvent(EC_BTN_MUSIC_NEXT…)` 发手机（**不查音乐焦点**）。V7.0.1 反编译全程核实，**亿连零改动**。
- **实现**：`P2pDialogClicker`（你车机上已在跑的无障碍服务）加 `flagRequestFilterKeyEvents`（API 18+，4.4.2 支持）→ `onKeyEvent` 在前台窗口之前拿到键 → 仅当前台是 `net.easyconn` 时拦下 87/88（返回 true 消费，德赛多媒体收不到 → 不切音源）+ 发对应 `net.easyconn.music.*` 广播 → 手机切歌。前台不是亿连时一律放行，不影响本地多媒体按键。
- 新类 `MediaKeyRelay`：开关（默认开）+ 计数 + 状态行；前台包名由窗口事件实时跟踪。开关 UI 进「直连免打扰」卡片。
- **上车前零成本验证**（车机有 adb/终端时）：连着亿连执行 `am broadcast -a net.easyconn.music.next`，手机切歌 = 链路实锤。仓库反编译的是 V7.0.1，车机装的版本若更新需这条命令复核。
- ⚠ 不确定性：若 MCU 在硬件层也自己切音源（不经过 Android），拦键拦不住切源——装好按一下就知道，还切 = MCU 行为，Android 侧无解。

**② 静音被「搞坏」**：根因是 `setStreamMute` 按**调用方 AudioManager 实例的 Binder 计数**——`MediaMute`（Activity 上下文）与 `MuteGuard`（Application 上下文）计数对不上，连按 4 次「立即静音/抢占音源」后媒体流**永久卡 mute**（`isStreamMute=true`），且 mute 状态下 `setStreamVolume` 写不进去 → 0 音量被持久化 → 每次开机都是 0。日志实锤：10:19 取消恢复 `music=7/15 mute=false`（正常），16:05:57 起连按 4 次后所有恢复行都是 `music=0/15 mute=true`。

- **修复**：`MuteGuard.applyAll` / `MediaMute.muteAll` 彻底删掉 `setStreamMute`——音量归 0 就是静音，没有计数器就没有坑。`MediaMute.unmuteAll` 顺带把 music 音量从 0 恢复到 max/2（旧版「音量不自动恢复」+ 卡死 mute = 用户以为静音坏了）。
- **现机救回**（不装新版也行）：重启车机清掉 AudioService 计数 → 按音量+ 拧回媒体音量。

**③ 开机抢占音源（时长可自定义）**：开机后先播 N 秒静音把音源从收音机/多媒体抢到 Android，等亿连连上由亿连接管出声——治「开机收音机巨响」。

- `MediaMute.playSilence(ctx, secs)`：MODE_STREAM 循环写全 0 PCM（write 阻塞自带节奏）；`maybeBootClaim(ctx)` 由 BootAudioReceiver 在 BOOT_COMPLETED 调用，后台线程执行。
- ⚠ 结束后**不**调 muteAll（目的是抢音源交给亿连，静音会把媒体音量清零，反而堵住亿连出声）。
- ⚠ QuickBoot 护栏：开机广播也可能在「挂起恢复」时触发，`isMusicActive()` 为真（亿连正在播）就跳过，不把正在响的流顶掉。
- 开关在「开机静音」卡片：「开机抢占音源」按钮 → 弹窗选 关闭 / 15 / 30 / 60 / 120 / 180 秒，默认关。prefs `boot_claim`。

**验证**：构建 0 error（`onKeyEvent` 不能写 `@Override`——stub android.jar 的 AccessibilityService 没声明它，运行时 4.4 真类有，按签名分派）；条目级 10=10；dex 含 `MediaKeyRelay/noteForeground/handleKey/net.easyconn.music.next/.previous/上一首/下一首` 与 `maybeBootClaim/playSilence/isMusicActive/开机抢占音源/boot_claim` 全 OK；解包成品 `accessibilityFlags="...|flagRequestFilterKeyEvents"` 实锤进包；versionCode 45 / 1.6.38。**实机待验**（验收点：亿连前台按 87/88 → 手机切歌且音源不切；静音→取消→media 音量回到 7/15；开机后日志 `silence played Ns（音源已抢到 Android）` 且收音机不响）。

### v1.6.36（vc43，2026-10-19）：修「取消静音后仍开机静音」的根因

**症状**：用户关掉开机静音后，车机每次开机仍静音，且任务列表里没有任何静音任务。

**根因（代码+2026-10-17 日志双实锤）**：
1. `MuteGuard` watchdog 到期只 `releaseWatchdog` **不恢复音量** → 六流音量 0 与
   `ringer=SILENT` 被 Android AudioService **持久化**到 Settings.System，
   此后每次开机系统直接恢复 0 → 表现为「开机静音且无任务」。全程日志无一条
   `MuteGuard restored`（10:46:17 起 6 流全 0；10:55:22 到期 final 后再无恢复）。
2. AudioMonitor 兜底每 5 秒重复 `mute()`，且 `applyAll(firstPass)` 每次都重读
   "静音前音量"（此时已 0）覆盖 `sSavedVolumes` → 就算 restore 也没有真原值。
3. 「取消开机静音」按钮只删规则 + 清拦截目标，从不恢复音量。

**修复**（src/com/boottask）：
- `MuteGuard`：① 静音前音量/铃声持久化进 `prefs(muteguard)`，重复 `mute()` 幂等
  （只有新会话才记录原值）② watchdog 到期 → unlock + `restore()` ③ `restore()` 支持
  从 prefs 取回原值（存值为 0 时逐流兜底 max/2）④ 新增 `autoRestore()` 开机自愈
  （leftover 标记 + 有 mute 规则时不插手；另含**一次性升级自愈**：装本版后首次开机
  「六流全 0 且铃声静音且无 mute 规则/拦截目标」即判定旧版残留，恢复到各流 50%）⑤
  新增 `cancelIfMuted()`（不改 `unmute()V` 签名——smali ExecService 按旧签名引用）。
- `BootAudioReceiver`：BOOT_COMPLETED 时先 `MuteGuard.autoRestore`。
- `ToolboxActivity`：「取消开机静音」顺带 `cancelIfMuted()`，恢复时提示。
- `BootDiagnostics`：快照头部新增 `audio=` 行（各流音量/铃声/静音标志）——
  「开机静音」类问题从此一眼可查。

**验证**：构建通过（javac+D8+apktool 3.0.3）；条目级对比 10=10 无缺漏；
dex 字符串 `muteguard/saved_volumes/MuteGuard autoRestore/upgrade heal/saved pre-mute/MuteGuard restored/cancelIfMuted/audio=` 全命中；
versionCode 43 / versionName 1.6.36，成品 `dist/BootTask_v1.6.36.apk` 已提交。
**装车验收点**：装本版后重启一次——
① boottask.log 应出现 `MuteGuard upgrade heal`（六流恢复到各流 50%，铃声恢复 NORMAL）；
② 若之前手动静音过：`MuteGuard autoRestore: ...`；
③ 诊断快照头部多一行 `audio= music=7/15 ... ringer=2 ...`；
④ 若 FM/收音机开机仍无声而媒体有声 → 那是 MCU/功放层的事，不在 Android 静音范围。


