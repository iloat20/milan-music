# 播放器的「旧世界」残留审计（vc99 / 2026-12-13）

vc98 把播放器从 `Service` 收回进程，方向是对的。问题在于**代码是新的，假设是旧的**：一批按
「播放器活在 Service 里、进程会被系统回收、UI 与播放生命周期绑定」写下的分支与注释留在了原地。
它们不报错、不告警、单测也能过，只有在真机上以特定的时序走一遍才会变成用户看见的故障。

本批只做三件事：把这类残留找出来、按「能不能造成用户可见故障」排序、只修前三个加一个纯函数化。

## 一、缺陷台账

| 编号 | 症状（用户视角） | 机理 | 处置 | 证据等级 |
|---|---|---|---|---|
| P1-1 | 退到后台再回来，切歌 / 暂停都不刷新，迷你播放器冻在旧状态 | `PlayerController.release()` 在「UI 停止且队列为空」时摘掉 listener 并 `resetState()`，**之后没有任何路径把它装回去** | 删除 `release()` / `resetState()` / `shouldReleaseOnUiStopped()`；`onUiStopped()` 只调 `stopServiceIfIdle()` | B（单测断言监听器在所有路径下保持挂载） |
| P1-2 | 冷启动后后台扫描完成时，音乐自己响了；回到前台却没有声音 | `HomeScreen` 的启动 effect 以「曲库就绪」为 key，扫描在后台完成同样触发起播；Android 17 后台音频加固下这次起播被静音 | `decidePlaybackStart` 增加 `resumed` 硬门；`LifecycleResumeEffect` 维护状态并进 key；未 RESUMED 时**不消费**一次性播放入口 | B（+2 例：后台不起播、widget 请求保留至 RESUMED） |
| P2-3 | 杀任务重开后，播放正常但通知栏与锁屏控件永久缺席 | `sessionHostRequested` 仍是 true，而 `startService` 只在它转 true 的那一刻发生一次 | 新增 `onUiStarted()`：队列非空时复位标记并重发 `startService`，由 `MainActivity.onStart()` 调用 | B（状态机单测） |
| P3 | ——（无可感症状，是维护性缺陷） | 「上一首 / 下一首 / 三秒回 0:00」三处规则散在 `PlayerController` 里，靠注释约定，改一处漏一处 | 抽出 `TransportPolicy.kt`（`NextMove` / `PreviousMove` / `RESTART_WINDOW_MS` / `nextMove` / `previousMove` / `skipPreviousMove`） | A（11 例纯函数测试，含恰好 3000ms 边界、空队列、负位置） |

P1 与 P2 的区别值得说清：P1-1 是**前台错误**（状态不再更新），P1-2 是**后台越权**（不该出声时出声），
P2-3 是**能力缺失**（该有的控件没有）。三者都源于同一个错误前提——「UI 停了，播放器就可以歇了」。

## 二、为什么是这几个修法，而不是别的

**P1-1 的候选方案与取舍。**

| 候选 | 结论 |
|---|---|
| 在 `onUiStarted()` 里重新 `addListener` | 否。它把「监听器可能不存在」变成一条必须永远记得的不变量，而下一次改动就会忘 |
| 保留 `release()`，加一个 `attach()` 在 `MainActivity.onResume` 调 | 否。同一个不变量被拆到两个文件里维护 |
| **删掉释放路径，让监听器生命周期 = 进程生命周期** | **采用**。监听器是一个对象引用，不是资源；`resetState()` 想省的是一点内存，代价是状态可能永远静止 |

**P1-2 的关键不是「加一个判断」，是「不消费入口」。** 一次性播放入口（widget / 通知）如果
在后台被读走却因为 `resumed=false` 没执行，用户点的那次就凭空消失了。所以 `proceed=false`
时必须保持 `handledPlayRequest` 不变，等 RESUMED 后再走一遍。这条是测试断言的第 2 例。

**P2-3 为什么放在 `onStart()` 而不是 `onResume()`。** `onStart()` 时应用已可见，不触发后台
启动服务限制；`onResume()` 之前完成，通知栏的补装与首帧绘制同批发生，不会出现「先空一帧再出现」。

## 三、五步法的第一步：删掉的东西

按「让需求不存在」的顺序，本批删掉的比加上的多：

- `PlayerController.release()`、`resetState()`、`shouldReleaseOnUiStopped()` —— 整个释放分支。
- `RESUME_POSITION_MS` 常量与一处冗余 `refresh()` 调用 —— 传输规则搬去 `TransportPolicy`
  之后不再需要。
- `PlayerControllerLifecycleTest.kt` —— 它测的是被删掉的那套设计。**留着它才是风险**：它会把
  错误行为固化成「预期」。测试数量因此净增（314 → 324），而不是靠删测试变绿。

## 四、顺带纠正的注释（P2-4）

注释错的地方，下一个人就会照着写。本批改了五处：

1. `PlaybackService` 类注释：从「播放服务」改为「进程级播放器的系统集成外壳」——它不再持有播放器。
2. `PlaybackTrackIndex` 补「为什么存在」：队列项自带 `MediaMetadata`，索引只服务两件事——UI 解析
   当前曲与相邻曲、external controller 补元数据；并写明「同进程」这个前提。
3. `PlayerController.playQueue` 里「元数据从索引取」的错误描述。
4. `MilanMusicApp` 的 `pendingAction` 残留说明。
5. `HomeScreen` 自愈注释里「启动未落地」的旧说法。

## 五、取证降噪（P2-5）

`SessionTrace.record()` 原来是「`apply()` 一把梭」，崩溃前的最后一行可能没落盘——而取证代码
存在的唯一理由就是崩溃后还能读到。改为 KTX `prefs.edit(commit = sync) { }`：正常事件 `apply()`，
含 `failed` / `rejected` 的行 `commit()`。顺带用 `try/catch` 替换 `runCatching`，消掉
`Unused return value of 'runCatching'` 警告（vc98 release 的最后一条 lint 警告 `UseKtx` 一并消失）。

## 六、证据与缺口

已跑通（本机，B 级）：`testDebugUnitTest` 324 例 0 失败；`lintDebug` / `lintRelease` 均
No issues found；`compileDebugKotlin` 零 `w:`；`assembleRelease` / `bundleRelease` 成功；
`aapt2 dump badging`（vc 99 / 1.0.98 / targetSdk 37 / arm64-v8a）；`apksigner` v3 通过；
权限白名单 7 条无网络权限。

**没有闭合的（D 级，缺真机）**：冷启动出声、扫描途中按 Home、杀任务重开后通知栏回来、后台
十分钟不掉、播放中删文件、切歌无断流、锁屏封面。本机 `adb devices` 为空，按纪律不做推断。

结论只到这一步：**代码层面这三条故障路径已经被单测钉住，真机上的「声音真的出来了吗」仍未观察。**
