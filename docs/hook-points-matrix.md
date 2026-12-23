# 跨代 Hook 点位与适配矩阵

XMillet 基于 Modern LibXposed API（API 102）同时注入两个系统作用域：`"system"`（`system_server`）与 `"com.miui.powerkeeper"`（电量与性能）。本文列出当前代码实现的全部 Hook 点位、跨 ROM 签名差异、能力探测门控与核心裁决逻辑。

## 一、能力探测与覆盖记账机制

不同代次 ROM 会增删整个子系统（例如 OS3 移除 `com.miui.powerkeeper.millet.*`，OS4 移除 `FrozenAppController` 与 `PowerCheckerController`）。模块采用两层过滤（见 `core/RomCapabilities.kt` 与 `core/HookInstallRegistry.kt`）：

1. **版本门控（`HookSpec.gate`）**：用于明确二选一或按代次启用的点位（如 `S9` / `S10` 按 `SDK_INT > 33` 互斥，`P29` 仅在含 `ENABLE_DOUBLE_APP` 字段的 OS2 安装）；不满足时记为 `SKIPPED_GATED`。
2. **反射存在性探测（`RomCapabilities.isInstallable`）**：检查目标类与方法名是否存在，缺失时记为 `SKIPPED_UNSUPPORTED` 而非安装失败。
3. **双进程覆盖汇总**：两侧账本经 Binder 汇总到 App 端，合并时按 `HookDecisions.acceptLedgerReport` 的 `total` 单调递增规则避免热重载竞态下的残缺覆盖。

---

## 二、`system_server` 作用域 Hook 清单（共 61 项）

### 1. IPC 握手、服务句柄与生命周期

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S1` | `ActivityManagerService#registerReceiverWithFeature` | `BEFORE` | 全版本 | 拦截 `ACTION_XMILLET_BINDER` 注册请求，通过伪粘性 `Intent` extras 回传 `SystemBinderService` 句柄；通过 `paramResolver` 动态匹配含 `IntentFilter` 的重载 |
| `S2` | `GreezeManagerService#<init>` | `AFTER` | 全版本 | 捕获 `GreezeManagerService` 与 `Context` 实例；MIUI 14–OS2 为 `<init>(Context)`，OS3–OS4 改为无参 `<init>()`，由 `paramResolver` 兼容 |
| `S2_Gate` | `GreezeManagerService#<init>` | `AFTER` | 全版本 | 开启全局就绪标志 `isGreezeReady`，读取模块 `lastUpdateTime`，注册亮灭屏与统计广播监听，触发首次 `ForceFreezeBridge` 下发与 `NoRestrictSync` 同步 |
| `S3` | `AurogonImmobulusMode#<init>` | `AFTER` | 全版本 | 捕获 `Aurogon` 实例并同步消息应用与双开配置；OS1–OS2 为 3 参 `(Context, HandlerThread, GreezeManagerService)`，OS3–OS4 为无参 `<init>()` |
| `S11` | `ActivityManagerService#setSystemProcess` | `BEFORE` | 全版本 | 捕获 `ActivityManagerService` 实例用于提取系统 `Context` |

### 2. 进程缓存与 ANR 屏蔽

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S4` | `ProcessList#addProcessNameLocked` | `BEFORE` | 全版本 | 缓存非系统应用（及强冻目标）的 `ProcessRecord` 快照，供 ANR 与冻结态查询复用 |
| `S15` | `ProcessList#removeProcessNameLocked` | `AFTER` | 全版本 | 进程退出时清理 `ProcessRecord` 缓存与 PID 冻结记账表 |
| `S16` | `ProcessList#handleProcessStartedLocked` | `AFTER` | `simplifyLog` 门控 | 进程启动后补记 PID 并标记解冻状态，输出精简墓碑日志 |
| `S5` | `ProcessErrorStateRecord#appNotResponding` | `BEFORE` | 全版本 | 冻结或受管应用触发 ANR 时在 `ProcessErrorStateRecord` 层拦截；优先反射声明参数，并保留 10 参回退签名 |
| `S19` | `AnrHelper#appNotResponding` / `deferAppNotResponding` | `BEFORE` | 全版本 | 遍历 `AnrHelper` 全部 `void` 同名重载与 `S5` 组成双保险，阻断冻结态引发的 ANR 弹窗与杀进程 |

### 3. 冻结 / 解冻闸门与墓碑统计

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S6` | `GreezeManagerService#freezeUids` | `BEFORE_AND_AFTER` | 全版本 | 批量 UID 冻结入口：调用 `GateDecision.decideFreeze(..., checkFgs = true)` 剔除受保护 UID，`after` 按返回值做冻结统计与日志 |
| `S7` | `GreezeManagerService#freezeAction` | `BEFORE_AND_AFTER` | 全版本 | 单 UID 冻结总闸；OS1–OS3 为 4 参 `(int, int, String, boolean)`，OS4 扩展为 5 参 `(int, int, String, boolean, boolean)`，由 `paramResolver` 适配 |
| `S8` | `AurogonImmobulusMode#checkAppStatusForFreeze` | `BEFORE` | 全版本 | 最早一道冻结否决门，拦截白名单/系统服务角色等硬保护目标进入冻结队列 |
| `S17` | `GreezeManagerService#freezeProcess` | `AFTER` | `simplifyLog` 门控 | 记录单进程级冻结事件与 UID 冻结进程占比（跳过 WebView 沙盒进程） |
| `S18` | `GreezeManagerService#thawProcess` | `BEFORE_AND_AFTER` | 全版本 | `before` 拦截绕过 `thawUid` 的单进程解冻请求（同线程由 `S20` 已原子放行的 `thawUid` 内部循环不再二次拆半拦截）；`after` 在 `simplifyLog` 开启时异步更新进程解冻记账 |
| `S20` | `GreezeManagerService#thawUid` | `BEFORE_AND_AFTER` | 全版本 | 单 UID 同步解冻闸门，执行 `GateDecision.decideThaw`（禁止插电解冻、亮屏保持冻结、后台解冻压制、禁同步 Binder、忽略网络唤醒） |
| `S21` | `GreezeManagerService#thawUids` | `BEFORE_AND_AFTER` | 全版本 | 批量 UID 解冻闸门，逐 UID 复用 `decideThaw` 过滤被拦截目标 |
| `S22` | `GreezeManagerService#dispatchThawEvent` | `BEFORE_AND_AFTER` | 存在即装 | 解冻事件最终派发点；安装成功后作为 `FreezeStatsRecorder` 的精确解冻记账源 |
| `S23` | `GreezeManagerService#freezePids` | `BEFORE_AND_AFTER` | OS3–OS4 等存在即装 | 进程级批量冻结闸门（拦截 `ActionExecute.freezeNonKeyProcesses -> freezePids` 绕过 UID 闸门冻死多进程子进程的问题），并校验 `/proc/<pid>/stat` 启动时间戳防 PID 复用错记 |
| `S26` | `GreezeManagerService#thawUidAsync` | `BEFORE` | 存在即装 | 异步单 UID 解冻入口 `(int uid, int caller, String reason) -> void`，与 `S20` 共享裁决 |
| `S27` | `GreezeManagerService#thawAll` | `BEFORE` | 全版本 | 全量解冻入口 `(String reason) -> boolean`；按 `disableCharge` / `disableScreenOnThaw` 拦截全量解冻，并在拦截后异步单独放行白名单与亮屏豁免目标 |
| `S33_POLICY_ALLOW_FREEZE` | `com.miui.server.greeze.power.PolicyMaker#isAllowFreeze` | `AFTER` | OS4 | OS4 移除 `FrozenAppController` 后，冻结资格判定下沉至 `PolicyMaker`；命中硬保护目标时将 `FREEZE_ABLE` 改写为 `CANNOT_FREEZE` |
| `S43_LIST_APPS_INIT` | `com.miui.server.greeze.power.ListAppsManager#<init>` | `AFTER` | OS3–OS4 | 构造完成后记录类句柄并将主用户免冻白名单（`whiteAppSet`）差分同步进 `USE_DATA_WHITE_LIST`，按需触发云白名单屏蔽 |
| `S44_WHITE_LIST_QUERY` | `com.miui.server.greeze.power.ListAppsManager#isInWhiteList` | `AFTER` | OS3–OS4 | 查询层同步落实主用户免冻白名单补充（`whiteAppSet` → `true`）与强制冻结覆写（`forceFreezeSet` 且非硬保护 → 覆写官方本地/亮屏白名单为 `false`） |
| `S45_AUROGON_FILTER` | `com.miui.server.greeze.AurogonFilterManager#filter` | `BEFORE_AND_AFTER` | OS3–OS4 | `before` 对命中 `forceFreezeSet` 且非硬保护的受管 UID 剥离 `policy` 中的 `MSG_FILTER_NO_RESTRICT_CASE(64)`（仅跳过 `NO_RESTRICT_APP` 豁免，保留音视频/定位/前台等运行态安全位）；`after` 对含 64 位且命中 `whiteAppSet` 的受管 UID 改写为 `false` 并置位 `mContinueReason = 64`（仅对冻结主路径 `537029184` 计入保护统计） |
| `S66_LM_REPORT_NET` | `GreezeManagerService#reportNet` | `BEFORE` | MIUI 14–OS4 | Launch Mode 3 秒窗口内对已冻结受管 UID 收到网络包时按 `"packet"` 复用 `GateDecision.decideThaw` 源头拦截，防止借 `"launch_mode"` 绕过 `ignoreNetworkWakeSet` / `blockThawSet` |
| `S67_LM_EXECUTE_SERVICE` | `GreezeManagerService#notifyExcuteServices(3)` | `BEFORE` | 仅存在 3 参 `(int, boolean, String)` 重载（OS3–OS4） | 与 `S30` 互斥；Launch Mode 3 秒窗口内对已冻结受管 UID 的后台服务调度（`!fg`）按 `"execute_service"` 复用 `GateDecision.decideThaw` 源头拦截 |
| `S68_LM_QUIT_LIST_GUARD` | `AurogonImmobulusMode#addLaunchModeQiutList` / `addLaunchModeQuitList` | `BEFORE` | MIUI 14–OS4 | 仅拦截 `AurogonAppInfo` 重载并自动适配 `Qiut`/`Quit` 拼写差异：阻止国际版 `isAutoStartRestrict` 等路径把显式配置了 `forceFreezeSet` / `blockThawSet` 的有图标第三方应用加入退出解冻列表，不触碰 `bf`/`signal` 等关键系统通道 |

### 4. 广播、WakeLock、查杀防护与双开 / 云白名单

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S9` | `BroadcastSkipPolicy#shouldSkipMessage` | `REPLACE` | `SDK_INT > 33`（Android 14+） | 冻结态动态广播跳过；OS1/OS2 为 2 参 `(Record, BroadcastFilter)`，OS3+ 为 3 参 `(Record, BroadcastFilter, boolean)`；放行 4 类核心网络状态广播 |
| `S10` | `BroadcastQueue#deliverToRegisteredReceiverLocked` | `REPLACE` | `SDK_INT <= 33`（Android 13） | 与 `S9` 互斥；冻结态投递瞬间置空 `receiverList.app` 并在 `finally` 恢复原引用，防止解冻后动态接收器永久失效；同样放行 4 类核心网络状态广播 |
| `S24` | `GreezeManagerService#isAllowBroadcast` | `REPLACE` | OS1–OS4 | 系统官方广播放行裁决入口（覆盖绕过广播队列的直连推送路径），通过 `GateDecision.decideBroadcastAllow` 区分拦截、消息/白名单放行与交回系统 |
| `S25` | `GreezeManagerService#deferBroadcastForMiui` | `REPLACE` | 存在即装 | 系统延后广播入口（仅含 `action`，无收件 UID），当前透传原实现 |
| `S21_WAKELOCK` | `PowerManagerService#acquireWakeLockInternal` | `BEFORE` | 全版本 | 拦截已冻结应用（`uid > 10000`）申请 WakeLock，防止持有唤醒锁影响待机 |
| `S22_KILL` | `miui.process.ProcessManager#kill` | `BEFORE` | 全版本 | `system_server` 侧查杀守卫：目标已处于冻结态或开启 `disableKill` 时拦截查杀并记入统计 |
| `S28` | `AurogonImmobulusMode#isUidValid` | `BEFORE` | OS2–OS4 | 绕过 OS2 机型白名单与 OS3/OS4 云控 `mDoubleAppCtrlCloud`，按 `freezeDualApp` 开关控制 `userId == 999` 准入 |
| `S29` | `GreezeManagerService#checkStateForScrOff` | `BEFORE` | OS2–OS4 | 解除 `uid <= 19999` 上限，使双开应用进入息屏状态检查 |
| `S30` | `GreezeManagerService#notifyExcuteServices` | `BEFORE` | 仅存在单参 `(int)` 重载（MIUI 14–OS2） | 与 `S67` 互斥；Launch Mode 3 秒窗口内按 `"execute_service"` 源头拦截已冻结受管目标，并补齐双开 UID 的服务启动通知；OS3/OS4 为 3 参重载且已自带 `999` 放行，门控自动跳过 |
| `S31` | `AurogonImmobulusMode#updateTargetList` | `BEFORE` | 仅无 `isUidValid` 时（MIUI 14 / OS1） | 将双开 UID 加入 `mImmobulusTargetList` |
| `S32_CLOUD_FROZEN_WL` | `com.miui.server.greeze.power.ListAppsManager#dealCloudWhiteList` | `BEFORE` | OS3–OS4 | 拦截系统侧官方云墓碑白名单注入，并缓存原始串以支持关闭开关后免重启热恢复 |

### 5. Doze 深度睡眠控制与观测

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用 |
| --- | --- | --- | --- | --- |
| `S12` | `DeviceIdleController#onStart` | `AFTER` | 全版本 | 捕获控制器句柄、按构造器参数类型动态反射初始化 `DeviceIdleController$Shell`（兼容 Android 16 无参/静态构造变化），执行启动期同步 |
| `S13` | `DeviceIdleController#motionLocked` | `BEFORE` | 全版本 | 开启屏蔽移动传感器后，将 `mNotMoving` 置 `true` 并拦截原方法，避免移动打断 Doze |
| `S14` | `DeviceIdleController#moveToStateLocked` | `BEFORE_AND_AFTER` | 全版本 | `skipStateCheck` 跳过 `IDLE_PENDING(2)`（强制态改写为 `LOCATING(4)`，非强制态改写为 `IDLE_MAINTENANCE(6)` 并补超时字段）；`after` 取消延时闹钟并上报统计 |
| `S34` | `DeviceIdleController#isUpcomingAlarmClock` | `BEFORE` | 全版本 | 强制推进（`mForceIdle == true`）期间全状态短路为 `false`，避免 10 分钟闹钟窗口中断推进 |
| `S41_ALARM_ADJUST_IDLE_UNTIL` | `AlarmManagerService#adjustIdleUntilTime` | `BEFORE` | 全版本 | 强制深睡期间跳过 `FLAG_IDLE_UNTIL` 提前唤醒裁切，并调用 `restoreRequestedTime` 维持 `IDLE(5)` 直至闹钟准点触发 |
| `S42_DOZE_CONSTRAINTS` | `DeviceIdleController#updateActiveConstraintsLocked` | `AFTER` | 全版本 | 强制推进经过 `INACTIVE`–`LOCATING`（状态 1..4）时清零 `mNumBlockingConstraints` |
| `S46_DOZE_WHITELIST_APPIDS` | `DeviceIdleController#updateWhitelistAppIdsLocked` | `AFTER` | 全版本 | 仅在运行态 AppId 层（`mPowerSaveWhitelistAllAppIds` / `mPowerSaveWhitelistAllAppIdArray`）合并活跃消息应用并同步至 AMS/PMS，不修改 `mPowerSaveWhitelistApps`（避免 AOSP 电池页开关变灰）且不落盘 |
| `S38_DOZE_BECOME_ACTIVE` | `DeviceIdleController#becomeActiveLocked` | `AFTER` | 全版本 | 捕获绕过 `moveToStateLocked` 直接回到 `ACTIVE(0)` 的退出事件 |
| `S39_DOZE_STEP_IDLE` | `DeviceIdleController#stepIdleStateLocked` | `AFTER` | 全版本 | 在不易被内联的步进入口读取 `mState`，补齐深睡进入与维护观测 |
| `S40_DOZE_EVENT` | `DeviceIdleController#addEvent` | `AFTER` | 全版本 | 订阅 ROM 事件环写入（`4 -> IDLE`、`5 -> IDLE_MAINTENANCE`、`1 -> ACTIVE`），在 `S14`/`S39` 受 AOT 内联影响时稳定提供实时统计 |

### 6. 冻结态唤醒治理（跨包 Service / 周期 Alarm / Job 与自动同步）

三个运行时对象（`system/BackgroundServiceWakeGate.kt`、`system/FrozenAlarmDeferral.kt`、`system/FrozenJobAndSyncDeferral.kt`）只负责取参数、调用策略与保存待重放数据，全部裁决由 `core/WakeGovernancePolicy.kt` 的纯函数给出。跨包 Service 拦截与冗余广播严格过滤（`S9`/`S9_STATIC`/`S10`）共用开关 `blockBgWake`；Alarm、Job 与自动同步共用开关 `deferFrozenPeriodic`。延后项在亮屏、插电、目标 UID 解冻、开关关闭与热重载时回放。

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S49_START_SERVICE` | `ActiveServices#startServiceLocked` | `BEFORE` → `result = null` | 全版本（`A13` 11 参 / `A14+` 14 参，按参数个数 + 类型指纹双路径解析：`intent=1`、`callingUid=4`、`fgRequired=5`、`callingPackage=6`、`userId=8`） | 拦截「后台第三方调用方 → 已冻结托管目标」的普通跨包 `startService`；静默返回 `null`，不抛异常。放行同包调用、带 URI 授权或 data 的 Intent、系统核心 / root / `system` UID、前台 UID、当前输入法、当前动态壁纸、`Bundle` 白名单与受信调用方 |
| `S50_BIND_SERVICE` | `ActiveServices#bindServiceLocked` | `BEFORE` → `result = 0` | 全版本（12 参，`intent=2`；调用方 UID 取 `Binder.getCallingUid()` 而非参数位） | 与 `S49` 同一豁免矩阵，在绑定入口阻断后台互拉，返回 `0` 视为绑定失败 |
| `S51_ALARM_DELIVER` | `AlarmManagerService$DeliveryTracker#deliverLocked(Alarm, long)` | `BEFORE` → `result = null` | 全版本（签名一致） | 真实闹钟时钟（`alarmClock != null`）无条件放行；仅在开关开启、息屏、未充电且目标 UID 已冻结时延后 `repeatInterval > 0` 的周期 Alarm、已确认的高频自重排心跳（回调内重排且下次触发 ≤ `60000ms`，或 `180000ms` 内同键投递 ≥ 3 次），以及「禁止后台解冻 / 强制冻结」名单内应用的单次 Alarm，并登记待重放。重排发生在 `triggerAlarmsLocked` 内、早于 `deliverLocked`，故跳过投递只推迟本次而不丢失后续周期 |
| `S52_ALARM_SET_IMPL` | `AlarmManagerService#setImplLocked(Alarm)` | `AFTER` | 全版本（签名一致） | 为 `AlarmRearmHistory` 补充入队证据：同一键在投递后 `5000ms` 内重新入队且下次触发 ≤ `60000ms` 记为回调内快速自重排（证据保留 `30min`）；不改变原生返回值 |
| `S53_JOB_READY` | `JobSchedulerService#isReadyToBeExecutedLocked(JobStatus, boolean)` | `BEFORE` → `result = false` | 全版本（签名一致） | 单一入口统一治理普通周期 Job、链式自重排 Job 与自动账号同步（所有同步都经 `com.android.server.content.SyncJobService` 调度）；放行加急、用户发起、`>= PRIORITY_HIGH(400)`、失败重试与手动/加急同步 |
| `S54_JOB_COMPLETED` | `JobSchedulerService#onJobCompletedLocked(...)` | `AFTER` | 全版本（`A13` 为 `(JobStatus, int, boolean)`，`A14+` 为 `(JobStatus, int stopReason, int debugStopReason, boolean)`，按 `parameterCount` 取最大匹配） | 按 `(uid, jobId)` 记录完成时刻，供 `SelfRescheduledJobHistory` 在完成后 `30000ms` 内同键再次入队时判定链式自重排（证据保留 `30min`）；跳过周期 Job，其节律由 `S53` 直接治理 |

### 7. 消息应用长连接保护

`system/FrozenSocketRetention.kt` 在运行期从 `ServiceManager` 取 `connectivity` 服务实例，钩住其 `handleDestroyFrozenSockets`，只改写「消息应用 UID 且状态为冻结」的那一项销毁理由。

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S55_FROZEN_SOCKET_RETENTION` | `ConnectivityService#handleDestroyFrozenSockets(int[] uids, int[] states)`（按实例类层级查找，`Connectivity` 可能来自独立 APEX 类加载器） | `BEFORE` → 改写 `args[1]` | `SDK_INT > 33`（Android 14+；A13 无冻结拆链行为按门控跳过） | 把 `states[i] == UID_FROZEN(1)` 且 UID 属于活跃「消息应用」名单（含双开，排除压制项）的项改写为 `UID_UNFROZEN(2)`，其余销毁理由保持原样；热重载时取消延迟重试 |

### 8. 消息应用唤醒窗口

`system/MessageAppWakeWindow.kt` 监听网络可用事件并观测通知投递：在 `system_server` 注册 `ConnectivityManager.NetworkCallback`（事件驱动，不是 Hook），网络可用时对冻结态消息应用做 3 秒短解冻，窗口结束后满足「仍不可见、仍未冻结、仍在消息应用名单」才交回官方冻结；通知链路上观测到推送到达即视为已交付，把剩余驻留时间收短到 0.8 秒。

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S56_NOTIFICATION_POSTED` | `com.android.server.notification.NotificationManagerService#enqueueNotificationInternal(...)`（按 `parameterCount` 选最长内部实现重载：`A13` 9 参 / `A14` 10–11 参 / `A15` 11 参 / `A16–A17` 12 参） | `BEFORE`（只观测，不改返回值） | 全版本（类或方法缺失时降级为未安装） | 直接读取 `args[2]` 的 `callingUid`（零 PM IPC、原生支持双开），仅当该 UID 处于本模块打开的活跃唤醒窗口时在 `XMillet-MemBg` 线程提前收尾；异常完全吞掉不影响系统投递 |

### 9. 密码填充与通行密钥会话保护

`system/AutofillCredentialShield.kt` 监控系统自动填充与通行密钥会话生命周期，会话开始时通过官方 `GreezeManagerService#thawUid` 短时解冻处于冻结态的密码管理器并在冻结闸门（`GateDecision`）授予会话期免冻，会话结束或 5 分钟 TTL 兜底后立即撤回。另 `system/OnDemandDownloadShield.kt` 在冻结闸门内直接读取公开 `TrafficStats` 计数实现按需下载网速防误冻，无需新增 Hook 点。

| ID | 目标类与方法 | 模式 | 适用代次 / 门控 | 作用与跨代签名要点 |
| --- | --- | --- | --- | --- |
| `S57_AUTOFILL_START` | `AutofillManagerServiceImpl#startSessionLocked(...)` | `AFTER` | 全版本（`A13–A16` 12 参 / `A17` 13 参，按返回 `long` 且 `parameterCount` 最大匹配） | 会话成功创建后登记 `(userId, sessionId) -> providerPackage` 并异步解冻冻结态密码管理器 |
| `S58_AUTOFILL_END` | `AutofillManagerServiceImpl#removeSessionLocked(int)` | `AFTER` | 全版本（签名一致） | 移除会话记录并立即撤回免冻豁免 |
| `S59_CREDENTIAL_START` | `CredentialManagerServiceImpl#initiateProviderSessionForRequestLocked(RequestSession, List)` | `AFTER` | `SDK_INT > 33`（Android 14+；A13 无 CredentialManager API） | 通行密钥提供方会话创建后登记会话并异步解冻冻结态密码管理器 |
| `S60_CREDENTIAL_END` | `RequestSession#finishSession(...)` | `BEFORE` | `SDK_INT > 33`（`A14` 1 参 / `A15–A17` 2 参，按 `parameterCount` 最大匹配） | 遍历 `mProviders` 清除该请求关联的全部提供方会话记录并恢复正常冻结 |

---

## 三、`com.miui.powerkeeper` 作用域 Hook 清单（共 35 项）

### 1. 启动链路、旧版 Millet 策略层（MIUI 14–OS2）

| ID | 目标类与方法 | 模式 | 适用代次 | 作用 |
| --- | --- | --- | --- | --- |
| `P1` | `PowerKeeperApplication#onCreate` | `BEFORE` | 全版本 | 建立至 `system_server` 的 Binder 双向链路并上报 `MILLET_NO_RESTRICT_APP` |
| `P38_PK_BG_SERVICE_START` | `PowerKeeperBackgroundService#onStartCommand` | `AFTER` | 全版本 | 进程存活但尚未完成握手时按节流窗口在 IO 线程补发双向握手，已连时零 IPC 返回 |
| `P2` | `MilletPolicy#<init>(Context)` | `BEFORE_AND_AFTER` | MIUI 14–OS2 | 捕获实例、清空内置 `musicApp` 列表，按 union 方式重放 6 组白/消息/强冻名单 |
| `P3` | `MilletPolicy#dealCloudWhiteList` | `BEFORE` | MIUI 14–OS2 | 受 `blockCloudFrozenWhitelist` 控制，拦截官方云墓碑白名单载入 |
| `P4` | `MilletPolicy#onCloudWhiteListChanged` | `BEFORE` | MIUI 14–OS2 | 拦截运行期云白名单热更新回调 |
| `P5` | `MilletPolicy#dealNoRestrictApp` | `AFTER` | MIUI 14–OS2 | 系统省电「无限制」变更后重放模块白名单并上报 `system_server` |
| `P6` | `MilletPolicy#dealSleepModeWhiteList` | `BEFORE` | MIUI 14–OS2 | 阻止睡眠模式改写免冻结与省电名单 |
| `P9` | `MilletHandler#handleMessage` | `BEFORE` | MIUI 14–OS2 | `what == 13` 按 `forbidSyncBinderSet` 剔除查询队列；`what == 16`（`arg1 == 1`）在 `disableCharge` 时阻止插电全解冻 |
| `P10` | `MilletBrightHandler#handleMessage` | `BEFORE` | MIUI 14–OS2 | 亮屏处理器同口径拦截同步查询（`what == 13`）与插电全解冻（`what == 16`） |
| `P17` | `FreezeBinder#<init>` | `BEFORE` | MIUI 14–OS2 | 旧架构 Millet 宿主能力检测点 |
| `P18` | `PowerKeeperManager#<init>` | `BEFORE` | 全版本 | 缓存 `PowerKeeperManager` 句柄（供查找 `FrozenAppController` 纠正插电标志）并同步双开开关 |
| `P20` | `BrightScenarioBase#<init>` | `AFTER` | MIUI 14–OS2 | 缓存场景基类句柄并重建 `preloadWhiteApps` |
| `P29` | `MilletUtils#isAppUid` | `BEFORE` | OS2（含 `ENABLE_DOUBLE_APP` 字段） | 绕过 OS2 四机型限制，按 `freezeDualApp` 放行双开 UID |
| `P36_BRIGHT_FROZEN_THAW` | `BrightController#frozenThaw` | `BEFORE` | MIUI 14–OS2 | 将超过 `5,000ms` 的息屏冻结延迟（原生 `62,000ms`）钳位至 `5,000ms` |

### 2. 新版控制器架构（OS3–OS4）

| ID | 目标类与方法 | 模式 | 适用代次 | 作用 |
| --- | --- | --- | --- | --- |
| `P22_KILL_POLICY` | `KillProcessController#shouldKillByCheckerPolicy` | `BEFORE` | OS3–OS4 | `disableKill` 或命中免冻/硬保护目标时返回 `false`，阻断策略层查杀判定 |
| `P23_FROZEN_DECISION` | `FrozenAppController#appIsAllowToFrozen` | `BEFORE` | OS3（OS4 已移除该类） | 冻结资格判定拦截，保护白名单、当前默认输入法与无障碍服务 |
| `P24_NO_CHARGE_THAW` | `EventsAggregator#notifyForCharging` | `BEFORE` | OS3–OS4 | `disableCharge` 开启时拦截充电事件广播，并尝试纠正 `mCurFreezeCondition` |
| `P28_NO_RESTRICT` | `ActiveStateController#dealNoRestrictApp` | `AFTER` | OS3–OS4 | 替代 `P5`，在 `ActiveStateController` 重建 `MILLET_NO_RESTRICT_APP` 后回传快照至 `system_server` |
| `P33_CHARGE_STRATEGY` | `FrozenAppController#setChangeFrozenStrategy` | `BEFORE` | OS1–OS3 | `disableCharge` 开启时阻止插电置位 `CHARGING(0x01)`（防止 `mCurFreezeCondition` 由 40 变为 41 后停止产生新冻结） |
| `P34` | `AppClusterController#isControlApp` | `BEFORE` | 全版本（存在即装） | 解除 `uid <= 19999` 限制，按 `freezeDualApp` 控制双开应用进入集群管控 |
| `P35_FAST_SCREEN_OFF_FREEZE` | `FrozenAppController$AppStateFrozenControl#frozenAppLater` | `BEFORE` | OS1–OS3 | 将息屏延迟冻结（原生 `62,000ms`）收敛至 `5,000ms` |

### 3. 后台查杀、云控配置与系统省电策略保留（全版本 / 按存在挂载）

| ID | 目标类与方法 | 模式 | 适用代次 | 作用 |
| --- | --- | --- | --- | --- |
| `P11` | `PowerCheckerController#clearApp` | `BEFORE` | MIUI 14–OS3 | `disableKill` 时拦截后台清理（OS4 已移除该类） |
| `P12` | `PowerStateMachine#clearAppWhenScreenOffTimeOut` | `BEFORE` | 存在即装 | `disableKill` 时拦截息屏超时清理 |
| `P13` | `PowerStateMachine#clearAppWhenScreenOffTimeOutInNight` | `BEFORE` | 存在即装 | `disableKill` 时拦截夜间超时清理 |
| `P14` | `PowerStateMachine#clearUnactiveApps` | `BEFORE` | 存在即装 | `disableKill` 时拦截不活跃应用清理 |
| `P21_KILL` | `miui.process.ProcessManager#kill` | `BEFORE` | MIUI 14–OS2（OS3 移除 `miui.process`） | `disableKill` 时拦截 `PowerKeeper` 进程内直接杀后台 |
| `P25_AUTO_KILL` | `PowerCheckerController#autoKillApp` | `BEFORE` | OS3（OS4 已移除） | 自动查杀落地入口守卫 |
| `P26_AUDIO_KILL` | `AudioDisguiseController#killApp` | `BEFORE` | OS3–OS4 | 音频欺骗查杀入口守卫 |
| `P27` | `GlobalFeatureConfigureHelper#updateGlobalConfigure` | `BEFORE` | 全版本 | 按 `blockCloudDozeWhitelist` 与 `blockCloudFrozenWhitelist` 分别过滤 `dozeWhiteListApps` / `FrozenNewWhiteList` / `bright_frozen` 等 Bundle 键 |
| `P30_CLOUD_DOZE_READ` | `GlobalFeatureConfigureHelper#getDozeWhiteListApps` | `BEFORE` | 全版本 | 开启 `blockCloudDozeWhitelist` 时对宿主返回空列表（模块自身查询读取时绕过） |
| `P7` / `P8` | `CommonAdapter#addPowerSaveWhitelistApps` / `removePowerSaveWhitelistApps` | `BEFORE` | 全版本 | 拦截 `PowerKeeper` 自动增删持久化 Doze 用户白名单；`P7` 仅放行手动租约、库内 `noRestrict`、免冻白名单与 `com.xiaomi.xmsf`（消息应用深睡网络可达走纯内存 `mPowerSaveWhitelistApps` 投射），`P8` 在手动租约之外仅放行非白名单且非 `noRestrict` 的 `forceFreezeSet` 目标移除 |
| `P31_USER_POWER_SAVE_CONFIG` | `PowerSaveConfigureManager#setPowerSaveAppConfigure` | `BEFORE_AND_AFTER` | 全版本 | 记录用户在系统设置「省电策略」手动设置 `no_restrict` / 默认的短时意图；拦截 `getPowerSaveAppConfigure` 内部重入对非 `whiteAppSet` 应用自动升格 `no_restrict`；非重入返回 `-1`（缺库行）时调用 `BatteryPolicyApplier` 补写配置行避免界面回弹 |
| `P32_GET_POWER_SAVE_CONFIG` | `PowerSaveConfigureManager#getPowerSaveAppConfigure` | `BEFORE_AND_AFTER` | 全版本 | 标记读取重入深度，区分系统内部自发回退/升格写入与用户手动点击；若 `P31` 拦截了重入自动升格，则在返回前将输出 Bundle 中的 `AppConfigure` 还原为 `miui_auto` |

---

## 四、统一裁决引擎（`GateDecision`）与关键边界

双进程所有冻结、解冻与广播裁决统一收口在 `core/GateDecision.kt`，避免 `system_server` 与 `powerkeeper` 语义漂移：

1. **冻结三层优先级（`decideFreeze`）**：
   - 硬安全层：用户免冻白名单 → 内置核心保护（`BuiltinProtect.FREEZE_EXEMPT_PACKAGES`）→ 当前默认输入法 → 已启用无障碍服务 → 服务角色读取未就绪保守保护；
   - 软豁免层：未配置强制冻结且勾选「有前台服务不冻结」时，若 `checkAppFgService(uid)` 为真则放行（单纯消息应用仍正常冻结，仅在推送/广播到达时短暂解冻）；
   - 默认层：交回官方链路冻结。
2. **亮屏保持冻结的精准豁免（`decideScreenOnThawExempt`）**：
   - 核心系统 UID（`appId < 10000`）、免冻白名单、当前前台/可见应用、输入法/无障碍服务、当前动态壁纸、当前自动填充服务、前台 Binder 关联 UID 无条件随亮屏放行；
   - 未配置后台解冻压制（`blockThawSet` / `ignoreNetworkWakeSet`）且未强制冻结的桌面小组件应用及活跃前台服务豁免应用同样随亮屏放行。
3. **热重载清理与安全边界**：
   - `SystemHooks.onHotReloading()` 与 `PowerKeeperHooks.onHotReloading()` 在卸载旧 ClassLoader 前注销亮灭屏/电量广播、取消 Doze 与息屏强制冻结闹钟、停止所有后台线程（含双侧 `UidPackageCache` 与日志 IO 线程）、屏蔽旧代 Binder 回调并清空 `HookInstallRegistry`，通过纯 JDK `Array<String>` 跨代交接纯内存深睡投射名单；
   - 非主子进程（如 `com.miui.powerkeeper:ui`）与非目标进程保持 `ROLE_IGNORED` 空载待命而不调用 `detach()`，不装业务 Hook 且在热重载时正常收口；
   - `ModernHookEntry.onHotReloaded()` 重装 Hook 后复原 `AMS`/`Greeze`/`Aurogon`/`Doze` 句柄、从 `AMS.mProcessList.mLruProcesses` 回填在跑进程缓存，并主动补齐内存名单同步与 Binder 链路重建（检测到新代已注册时跳过旧代回调回填）；
   - `ModernHookInstaller` 的 `BEFORE_AND_AFTER` 与 `REPLACE` 模式在 `chain.proceed()` 抛出异常时保留异常传播契约，避免二次执行原方法或导致重入深度与统计计数泄漏。
