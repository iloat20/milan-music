# 1.0.89：Android 17（API 37）适配 + 两条遗留缺口

这一批做三件事：把 `targetSdk 37` 的行为变更逐条核对并落地、把上一轮审计列出的两条
缺口补掉（M3 1.5 形状库没用上、系统媒体控件没有收藏按钮）、把 Gradle 从 9.9.3 升到
9.9.4。版本号 `appVersionCode = 90`（versionName 派生 1.0.89）。

## 一、Android 17 逐条核对

以官方两页为准：[以 Android 17 为目标平台的变更][t37] 与 [所有应用的变更][tall]。
下表只记结论和证据，不复述文档。

[t37]: https://developer.android.com/about/versions/17/behavior-changes-17
[tall]: https://developer.android.com/about/versions/17/behavior-changes-all

| 变更 | 适用 | 现状与证据 | 本批动作 |
| --- | --- | --- | --- |
| 本地网络权限 `ACCESS_LOCAL_NETWORK` | 否 | 应用没有网络能力：Manifest 用 `tools:node="remove"` 移除 `INTERNET` / `ACCESS_NETWORK_STATE`，仓库契约脚本守着这一条；不调用 `NsdManager`、无投屏 | 不加权限。R8 后的 APK 权限清单由 `review/check-shipped-permissions.py` 守护 |
| `static final` 字段不可修改 | 否 | `app/src/main/java` 内无 `getDeclaredField` / `setAccessible` / `Class.forName`（grep 0 命中）；无 JNI | 无 |
| `MessageQueue` 无锁实现 | 否 | 同上：不反射 `MessageQueue` 的私有字段 | 无 |
| 大屏 sw>=600dp 忽略方向 / 可调整大小 / 宽高比 | 是（合规） | Manifest 从来没有 `screenOrientation`、`resizeableActivity=false`、`minAspectRatio`；布局按窗口尺寸排（`fillMaxWidth` + 权重 + inset），不按设备类 | 显式写 `android:resizeableActivity="true"`，把"可调整大小"从"默认值"变成"声明" |
| 后台音频强化（targetSdk 37 额外要求 WIU） | 是（合规） | 走 media3 的 `MediaLibraryService`（即 `MediaSessionService`），`foregroundServiceType="mediaPlayback"` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK`；播放由可见界面、通知、媒体键或小组件触发，FGS 因此带 WIU。官方给的首选缓解措施就是"用 media3 的 MediaSessionService" | 无代码改动；小组件冷启动那条路径原本就只"打开 Activity 再播"（`MusicWidgetProvider.handleToggle` 的注释），不改 |
| RemoteViews 位图内存上限 | 是（已兜底） | 部件封面是 256 px ARGB（约 262 KB/尺寸桶），超过 `mMaxWidgetBitmapMemory` 时 API 37 直接抛 `IllegalArgumentException`，API 36 只是 `Slog.w` | `MusicWidgetProvider.render` 捕获该异常后去掉封面重试：卡片、标题、播放键都还在，只是没封面 |
| 物理键盘下的密码可见性 | 否 | 没有密码输入 | 无 |
| 无障碍 `TYPE_VIEW_TEXT_CHANGED` 需 `setTextChangeTypes()` | 否 | 不实现 `AccessibilityService`；搜索框是 Compose `BasicTextField`，语义层由 Compose 自己发事件 | 无 |
| `usesCleartextTraffic` 弃用计划（全应用） | 是（已迁移） | 原来用 `android:usesCleartextTraffic="false"` | 新增 `res/xml/network_security_config.xml`（`cleartextTrafficPermitted="false"`），Manifest 改挂 `networkSecurityConfig` |
| Contacts Provider 2 / OTP / ECH / 原生库 DCL | 否 | 不读联系人、不接短信、无网络、无动态加载原生库 | 无 |

**这一批没有为"适配"而改行为**：上表里唯一会被用户看见的差异是部件在极端内存预算下
退化成无封面的卡片，而这本来就是"更新被系统拒绝"时的唯一活路。

## 二、形状库：`MaterialShapes` 用在选中态

`material3 1.5.0` 的 `MaterialShapes` + `RoundedPolygon.toShape()` 之前一直没被用上，
`Motion.kt` 里还留着"本工程是 1.4.0，没有 MaterialShapes"的过期注释。这一批：

- 面板容器**仍然是圆角矩形**，只保留 28dp → 20dp 的收敛动画。`Cookie*` / `SoftBurst`
  那类多瓣形状做菜单容器会读成"花"，与 M3 的菜单语汇不符。
- 选中态的那块底色换成 `MaterialShapes.Square`（squircle），6dp 外留白 + 6dp 内留白
  与原 16dp 内边距等价，行高和点按区域不变；颜色是 `primary` 12% 透明度，随选中项
  以 140ms 渐变。
- `MaterialShapes` / `toShape()` 在 1.5 仍带 `@ExperimentalMaterial3ExpressiveApi`，
  opt-in 只标在 `SortMenuOverlay` 一个函数上：形状是稳定的设计语言，不稳定的是签名，
  真要退回 `RoundedCornerShape` 只改一行。

## 三、系统媒体控件里的收藏按钮

media3 没有"收藏"这种播放命令，所以走自定义 `SessionCommand`
（`com.milan.music.session.TOGGLE_FAVORITE`）：

1. `onConnect` 在 media3 的默认可用命令集（信任/非信任各一套，含 library 命令）上加
   这一条。不加的话按钮能出现但 `enabled=false` —— media3 的做法是把不可用的按钮
   置灰而不是抛异常。
2. `CommandButton` 用 `SLOT_OVERFLOW`（唯一保证会被系统控件渲染的自定义槽位），
   实心/描边两枚 drawable 表示状态，`setDisplayName` 给通知里的小标签。
3. `onCustomCommand` 只写 `UserDataStore` —— 与界面里的心形同一个文件、同一条写入
   路径，写完由 DataStore 的流回推按钮图标，所以按钮不会先变后变回来。
4. 状态按曲目缓存（`favoriteIds` + `favoriteButtonState`）：换曲时直接查缓存，不在
   application looper 上等一次文件读；`setMediaButtonPreferences` 只在状态真的变了
   才发，避免每次换曲都重推一遍同样的列表。

## 四、Gradle 9.9.4

`distributionUrl` 换到 `gradle-9.9.4-bin.zip`。仓库契约里的工具链下限仍是 9.9.3
（下限是"不许更低"，不是"必须等于"），没有再改脚本。

## 五、门禁

- `:app:testDebugUnitTest` 314/314（47 个 suite，0 失败）
- `:app:lintRelease` 0 issue
- `python review/check-repo-contract.py --root .` 退出码 0；自测
  `python -m unittest discover -s review -p test_check_repo_contract.py` 10/10
- `aapt2 dump permissions app-release.apk | python review/check-shipped-permissions.py --stdin`
  退出码 0（7 条，无网络权限）
- `:app:assembleRelease` / `:app:bundleRelease`，`apksigner verify` 通过：v2 + v3，
  证书 SHA-256 `34:0c:eea2…a86c`（沿用旧证书）
- APK 16 KB 页对齐：`zipalign -c -P 16 -v 4` → Verification successful

成品：`app-release.apk` 2,355,622 B（vc 90 / 1.0.89），
SHA-256 `3CFEBE5D6545DC26DC67DFDBC8487EF8FA740511F7F0E286EF41A23DA12E813F`；
`app-release.aab` 6,429,976 B，SHA-256
`79094E72F8C2FF4D34EEB6C6D2910F4FEBB5BB976D919416B9B8348EAF52CD8D`。

跟上一批（vc 89，2,337,474 B）比大了约 18 KB：多出两枚矢量、几条字符串，以及
`SessionCommand` / `CommandButton` 的引用让 R8 少剥掉一些 media3 session 的路径。
没有新增依赖。

## 六、离线没有验证的部分

真机上的四件事只能在设备上确认：sw>=600dp 的自由窗口布局、Android Auto 的库浏览
（`onConnect` 改了可用命令集，虽然只是加一条）、系统播放面板里收藏按钮的实际渲染与
点击、16 KB 页大小设备上的安装。归档时以这四条为"未验证"，不当成"已验证"。

## 七、补修：迷你播放器消失（vc 91 / 1.0.90）

装上 vc 90 后用户反馈"下方的播放器没了"，附图：曲库 10 首正常渲染，底部连标题都没有。

### 判定：不是玻璃没画出来，是播放状态整体为空

迷你播放器由 `playerState.hasQueue && playerState.currentTrack != null` 控制
（`hasQueue = queueSize > 0`），`MiniPlayer` 内部还有 `currentTrack ?: return`。
截图底部连一行标题都没有 → 是 `_state` 为空，不是 `GlassSurface` 渲染失败。
同一张图里搜索框"看不见玻璃"也不是回归：`GlassSurface` 的 KDoc 写明内部 tint 归零，
面板内与背景等价，只在边界留光学。

### 已排除的怀疑（源码 + 字节码证据）

- 本批唯一落在连接链路上的改动是 `PlaybackService.onConnect`（加一条自定义命令）。
  `javap` 反编译 `MediaSessionImpl.onConnectOnHandler`：返回值不做任何校验，直接
  `updateLegacySessionConfiguration` 后 `immediateFuture`；
  `MediaSessionLegacyStub.setPlatformMediaButtonPreferences` 只是把列表存进字段。
  "自定义命令让连接被拒"在 media3 1.11.1 里不存在。
- `PlaybackSnapshotStore.restore` 对"映射后为空"返回 null（不是空队列），
  所以不会出现"恢复成功但队列为空"这种静默态。
- `PlayerController.playQueue` 在 `controller == null` 时先入 `pendingActions` 再
  `connect()`，冷启动路径本身是完整的。

### 真正修掉的缺陷：会话掉线不会自愈

`detachSession()` 把 `_state` 重置成空的 `PlayerUiState()`，而首页启动 effect 用
`autoStarted`（remember）做一次性门禁。两者叠加：服务被系统停掉（Android 17 收紧了
后台音频）、用户在系统播放面板里停播、或首次连接失败过一次，首页就永久停在
"有歌单、没有播放器"，只能靠点一首歌救回来。这是产品级缺陷，与本批改动无关，
但正好被这次截图撞上。

修法（零新增依赖，不复制启动逻辑）：

- `HomeScreen` 增加 `startTicket` 作为启动 effect 的第四个 key；
- 新增自愈协程 `state.map { queueSize }.distinctUntilChanged().collectLatest`：
  队列归零后等 `SessionRestartGraceMs = 6000`（冷启动期间元数据异步解析那段合法的 0
  必须听完），宽限期结束仍是 0 → 复位 `autoStarted`、`startTicket++`，让同一个
  effect 重跑"快照恢复 → 随机起点 → playQueue → connect"。`collectLatest` 保证队列
  在宽限期内回来就取消判定；恢复后队列 0→1，`distinctUntilChanged` 不会空转。
- `PlaybackService.onConnect` 改成"永不失败"：主体抽成 `acceptedWithFavoriteButton`，
  外层 try/catch 回落默认 `AcceptedResultBuilder(...).build()` —— 收藏按钮是附加项，
  不值得拿会话去换。

### 门禁与成品

- `testDebugUnitTest` 314/314（47 suite）；`lintRelease` No issues found
- `check-repo-contract.py` 退出码 0；自测 10/10
- 权限白名单 7 条、无网络权限；`zipalign -c -P 16 -v 4` Verification successful
- `apksigner`：v2 + v3，证书 SHA-256 `34:0c:eea2…a86c`（沿用旧证书）
- APK 2,355,622 B（vc 91 / 1.0.90），SHA-256
  `56290C8C5D49ED3D5B529DB4F1DBD3C6AF8D7E74CE0803B88E78585F5E3279F1`
- AAB 6,433,161 B，SHA-256
  `B58A41998C301781E14B735972B124EF8BBED28B00984881760E84B05D3FC815`

### 仍未验证

无设备（`adb devices` 为空）：自愈在真机上多久生效、服务被系统杀掉后能否重新拉起，
都只能在设备上确认。归档以此为未验证项。

## 八、第二刀：点歌也没反应（vc 92 / 1.0.91）

用户补了关键一条：**点歌也不播**，播放器还是不出现，也没有崩溃。这条把范围收窄了。

点歌走 `playQueue(list, index)`：`controller == null` 时先入 `pendingActions` 再
`connect()`，而 `connect()` 的 `connection != null` 守卫会让"已经挂着的那次连接"
挡住之后所有调用。所以"点了没反应 + 没有播放器 + 没有崩溃"只剩两种解释：

1. `MediaController.Builder.buildAsync()` 悬挂 —— 服务端起不来时它既不完成也不失败；
2. `setMediaItems` 等 `onAddMediaItems` 的元数据解析悬挂 —— `queueSize` 恒为 0。

两处都补了硬上限，并把失败原因送到界面上：

- `PlayerController.connect()` 加 8 秒看门狗（`CONNECT_TIMEOUT_MS`）：超时按失败
  收尾（`detachSession()`），下一次点击还能重绑；失败原因写进 `_sessionError`。
- `PlaybackService.onAddMediaItems` 用 `withTimeoutOrNull(QUEUE_METADATA_TIMEOUT_MS)`
  包住解析：超时退回未补全元数据的原始条目（能播，通知栏少专辑信息），不再让
  `setMediaItems` 悬着；服务销毁导致的取消仍然补完 future（否则调用方悬住）。
- 界面：没有播放器且 `sessionError != null` 时，底部显示一行 `类名: message`。
  技术文案不进 strings.xml —— 它不是产品文案，是在没有 adb 的机器上取证的唯一通道。

门禁：314/314（47 suite）、lint 0 issue、契约脚本 0、权限 7 条无网络、
`zipalign -P 16` 通过、v2 + v3 沿用旧证书。

成品：APK 2,355,622 B（vc 92 / 1.0.91）SHA-256
`3E9B0455A4887EEEE3CFF0186D6B4A489535271CA736E0A4BC935411CCDB1D68`；
AAB 6,435,162 B SHA-256
`21C6BAB44DC0740095D2F371962CDF49C55A18981CF0C1FF5C94C10CA9D47024`。
三版 APK 字节数相同是 zipalign 对齐填充吸收了增量，hash 每版都不同。

已核对 `classes.dex` 内确实含有新日志串（"connect timeout"、"queue metadata
resolution timed out"、"session disconnected"、"onConnect: falling back"），
排除打到旧产物。

仍未验证：真机上到底是哪一条悬挂 —— 这正是那行诊断字的用途。

## 九、第三刀：连接被会话拒绝（vc 93 / 1.0.92）

第三张截图把方向钉死了，底部红字是：

    ExecutionException: java.lang.SecurityException: Session rejected the connection request.

这是 media3 客户端的拒绝路径，不是"连上了但没数据"。`javap` 反编译
`media3-session-1.11.1` 后，这条串只出现在 `MediaControllerHolder.onRejected()`：
它由 `MediaController.ConnectionCallback.onRejected()` 触发，无条件
`setException(new SecurityException(...))`。服务端一侧只有三处会走到
`disconnectIMediaController` —— `MediaSessionServiceStub.connect` 里
`serviceReference.get()==null`、包名校验失败、或 `onGetSession()` 返回 `null` /
`addSession()` 抛异常（"Session ID should be unique"）。也就是说：拒绝发生在
"服务端没有可交付的会话"这个瞬间，客户端对此完全无声。

因此 vc 93 不去猜，而是让"会话建到哪一步"留下跨进程的痕迹，并顺手给一个
能真救回来的动作：

- `diag/SessionTrace.kt`：`SharedPreferences` + `commit()` 同步落盘，只留最近
  10 行。为什么不是 Log：这条时间线要在没有 adb 的真机上取证；为什么不是
  DataStore：最需要记下的恰恰是 `onCreate` 抛异常、进程随后被杀的那一次写。
- `PlaybackService`：`onCreate` 首行、会话构建成功/失败、`onGetSession` 返回
  null、`onDestroy` 各记一行；新增 `playerRef` 独立持有播放器（会话是它原来的
  唯一持有者，会话没了就再没人能回答"播放器在不在"）。
- `PlayerController`：连接失败写入时间线；若是 `SecurityException`（穿透
  `ExecutionException` 的 cause 链）则退避 700ms 重绑，最多 2 次。冷启动里
  "服务已 onBind、会话未就绪"和被拒给的是同一句错误，客户端分不出来，重绑
  一次比让用户再点一次强。连上即清零。
- `HomeScreen`：无播放器时优先显示时间线（8 行，超长省略），没有时间线才回落
  到单行错误。

这一版的诊断价值在于它能区分两种根因：时间线里完全没有 `service onCreate`
说明服务压根没起来（绑定层面失败）；有 `service onCreate` 却没有 `session ready`
说明 `onCreate` 死在会话构建；有 `session ready` 之后又有 `onGetSession rejected`
说明会话被释放后旧 stub 仍在被连。

门禁：`testDebugUnitTest` 314/314（47 suite）、`lintRelease` 0 issue、
收口脚本退出码 0、自测 10/10、打包权限 7 条无网络、`zipalign -c -P 16` 通过、
签名证书仍是 `340ceea2…`。`classes.dex` 内已核对到新串（"session ready id="、
"onGetSession rejected"、"client retry"、"client connect request"）。

成品：APK 2,355,622 B（vc 93 / 1.0.92）SHA-256
`7073274487F5FDE0B4C6E31D15C153B190C7569D73E572E7E9BD2B272D2F8940`；
AAB 6,437,508 B SHA-256
`31813793AA7D6B3201B1ACE02153F421996BA97296D1659B1C4E7C367CD62AE6`。

仍未验证：真机上这条时间线到底停在哪一行。

## 十、第四刀：时间线把范围收到 onConnect（vc 94 / 1.0.93）

用户装 vc 93 后的屏幕时间线（原样）：

    15:15:19 client connect request
    15:15:19 service onCreate
    15:15:19 session ready id=
    15:15:19 client connect failed ExecutionException: java.lang.SecurityException: Session rejected the connection request.
    15:15:19 client retry 1
    15:15:19 service onDestroy session=true

三条结论，都能从 media3 源码逐行对上：

1. `session ready` 出现但没有 `onGetSession rejected` —— 说明服务端**把会话交出来了**，
   服务在那一刻是健康的。排除"服务没起来""会话没建""onCreate 抛异常"。
2. 时间线里服务创建 → 会话就绪 → 立即被销毁，且销毁发生在连接失败之后：
   绑定是被客户端在失败后放掉的，销毁是结果不是原因。
3. 剩下的可能就是 `MediaSessionServiceStub.connect` 之后那一步：
   `session.handleControllerConnectionFromService` → `MediaSessionStub.connect`。
   这段里唯一属于本 App 的代码就是 `onConnect`。`MediaSessionStub.connect` 的证据
   （1.11.1 源码）：连接结果 `!isAccepted && !isTrusted` 直接断连；`onConnect`
   抛异常则走 `onFailure` → 同样断连。两条路径给客户端的都是同一句
   "Session rejected the connection request."，这就是为什么前三刀都猜偏。

顺带记下另一个异常值：`session ready id=` 是空 id（从未 `setId`）。空 id 不是非法的，
但它是排查时的噪声，也说明这棵会话树没被显式命名过。

vc 94 的改动只有取证，不动行为：

- `PlaybackService.onBind` 记 `action=`（区分"没绑上"和"绑上了被拒"）。
- `onConnect` 进函数记一行（`pkg=` / `trusted=`），拿到结果记一行
  （`accepted=`），抛异常记一行（`failed 类名: message`）。
- `onCreate` 那行补上 `sdk=`（这台设备是 Android 17 预览，版本号本身是线索）。

门禁：314/314、lint 0 issue、契约脚本 0、权限 7 条无网络、16KB 对齐、
证书 `340ceea2…`。dex 内已核对到 "onBind action=" / "onConnect pkg=" /
"onConnect accepted=" / "service onCreate sdk="。

成品：APK 2,355,622 B（vc 94 / 1.0.92）SHA-256
`727A770974D639006FCC741DA852865DDE084467ABFC88FF1113D2EAADB162DE`；
AAB 6,436,395 B SHA-256
`DBBBB5902E713EB117FB46ECC0502B244B2A20F40F29C909A76898164E86E7A7`。

## 十一、第五刀：时间线倒序 + 客户端落地证据（vc 95）

vc 94 的时间线（15:28:29，原样）：

    client connect request
    service onCreate sdk=37
    session ready id=
    onBind action=androidx.media3.session.MediaSessionService
    onConnect pkg=com.milan.music trusted=true
    onConnect accepted=true…

最后一行被界面省略号切掉了，而答案恰恰在它后面 —— 这是这一版要修的第一件事。
但前六行已经排掉了一大批可能：

- `onBind` 收到的 action 正是 media3 的服务接口，绑定这一层没问题。
- `onConnect` 被调用了，包名是本 App，`trusted=true`，结果 `accepted=true` ——
  也就是说本 App 在会话里**同意**了这次连接，前三刀怀疑的"我们的 onConnect 把人拒了"
  可以结案。

于是拒绝只能发生在 `onConnect` 返回之后的 media3 内部：`MediaSessionStub.connect` 的
`onSuccess` 里还有三处会走到同一个 `finally { if (!connected) disconnect }` ——
`getSequencedFutureManager` 为 null（"Ignoring connection request from unknown
controller info"）、`caller.onConnected` 抛 `RemoteException`（含
`TransactionTooLargeException`）、以及会话在中间被释放。三条都**不打日志**，客户端
看到的也还是同一句 SecurityException。

vc 95 只动取证和展示，不动行为：

- `SessionTrace.read()` 改成取最后 6 行并倒序（最新在最上）。原先按时间正序放，
  8 行上限先把尾巴吃掉 —— 屏幕上那个省略号就是这么来的。
- 客户端连上时记 `client connected`：这是整条链路真正走通的唯一证据。
  `onConnect accepted` 只证明服务端点头，不证明 `onConnected` 送到了。
- `onUnbind` 记一行：区分"最后一个客户端自己解开"和"被别人 stop"。
  media3 在 `onDestroy` 里会断开还挂着的控制器，客户端在这种时刻没连上就是那句
  "拒绝连接"。
- `onDestroy` 补 `controllers=`：死的时候到底有没有控制器挂着。

门禁：314/314、lint 0 issue、契约脚本 0、权限 7 条无网络、16KB 对齐、
证书 `340ceea2…`。dex 内已核对 "client connected" / "onUnbind" / "controllers="。

成品：APK 2,355,622 B（vc 95 / 1.0.94）SHA-256
`35DB191F9B807D6377EE88846E599E04BD2CA735C05CE3A4F2E18E92BAAF966B`；
AAB 6,438,680 B SHA-256
`590D3298736B3BF51AB36B973245B92C0916298D4162A9173CB79114014C0C56`。

## 十二、第六刀：换掉运输层，界面直接驱动服务里的播放器（vc 96）

vc 95 的时间线把证据链走完了：服务端 `onConnect pkg=com.milan.music trusted=true`
→ `onConnect accepted=true`，紧接着客户端仍然 `Session rejected the connection
request.`，`client connected` 一次没出现，服务死时 `controllers=0`。

也就是说：同意发生在会话内部，拒绝发生在 `onConnect` 返回之后、`onConnected` 之前。
media3 1.11.1 在这段路上有四条静默出口（`isReleased` 早退、
`getSequencedFutureManager==null` 的 "unknown controller info"、`addController` 的
线程断言、`onConnected` 抛 `RemoteException` 被 Guava `ExecutionList` 吞掉），
四条给客户端的都是同一句 SecurityException，本机又没有 adb 可以看 logcat。
继续在这条链上二分已经没有观测手段。

所以这一刀不再修握手，而是把 App 自己人和会话之间的这段运输换掉。

- 新增 `play/PlaybackBridge.kt`：单进程内把服务里的 `ExoPlayer` 直接交给界面。
  `PlaybackService.onCreate` 建好播放器后 `attach`，`onDestroy` 再 `detach`；
  界面用 `StateFlow` 收，服务建好就等于"连上了"，服务销毁就等于"断开了"。
- 桥上一起交出的是 `Binding(player, resolveQueue)`。后者是服务侧的
  `resolveQueueMetadata`：队列项只带 `mediaId` + `uri`，元数据原本由
  `MediaSession.Callback.onAddMediaItems` 补 —— 那是**控制器经会话下发队列**才
  触发的回调，直接对播放器 `setMediaItems` 会绕过它，通知栏和锁屏就会变空标题。
- `PlayerController` 不再构建 `MediaController`：`controller` 的类型从
  `MediaController` 换成 `Player`，删除 `connection` / `connectEpoch` /
  `sessionListener` / `isRejection` / 重试常量，`connect()` 改为
  `startService(Intent(this, PlaybackService::class.java))` + 8 秒看门狗，
  `release()` 改为摘监听 + 无队列时 `stopService`。
- 会话本身一点没动：`MediaSession` 仍建在同一台播放器上，通知栏、锁屏、蓝牙、
  车机、收藏按钮、小组件快照全部照旧。
- 副产物：R8 顺着新引用把 `MediaController` 那一整支从包里删掉了，
  APK 从 2,355,622 B 降到 2,335,354 B。

门禁：314/314 单测、lint 0 issue、契约脚本 0、权限 7 条无网络、16KB 对齐、
证书仍是 `340ceea2…`。dex 内已核对 "client start service" 在位。

成品：APK 2,335,354 B（vc 96 / 1.0.95）SHA-256
`7AE5D53AD3D10BC0AA81368C52E75A7DB3937F934B44EE93731F5FE0E4174B55`；
AAB 6,379,199 B SHA-256
`C9DA56FA438D074DDB4FDABE8055FAAF0827812F234A0FD661A4210432C9810F`。

**未验证**：仍然没有真机，没有任何一行运行期证据。这一刀的正确性靠的是"少一层
Binder 就不会再丢"，不是靠观测。

## 十三、第七刀：绑定代替拉起，红字只报当前错误（vc 97）

vc 96 的真机反馈把上一刀留下的第二个坑炸出来了。时间线：

```
16:33:07 service onDestroy session=true controllers=0
16:36:34 client start service
16:36:34 start service failed BackgroundServiceStartNotAllowedException:
         Not allowed to start service Intent { cmp=com.milan.music/.play.PlaybackService }
         : app is in background uid Uid
16:36:32 client timeout waiting for player
```

两件事同时错了：

1. **拉起服务的方式错了。** `startService` 从后台被禁止（Android 8 起的后台执行限制），
   而这套界面恢复播放的时机正好踩在"回到前台的那一瞬间"——服务起不来，播放器
   永远不出现，8 秒后就是那句 `client timeout waiting for player`。
   改用 `bindService`：绑定不受后台限制，服务随绑定存在，`release()` 一解绑就自然
   回收。Intent 用 media3 的服务接口作为 action（`PlaybackService.onBind` 只认这个），
   但**拿回来的 binder 一律不看**、从不调用 —— 会话握手被拒就拒在那条调用链上，
   不调它就再无谓地被拒一次，播放器照旧走 `PlaybackBridge`。
2. **红字是历史，不是当前状态。** `SessionTrace.read()` 读的是 SharedPreferences，
   一旦有过失败就永远非空，而首页原来无条件显示它 —— 停歌、服务正常回收之后，
   首页照样挂一片红字，看起来像"又报错了"。现在只在 `sessionError != null`（当前
   这次真的失败）时才读、才显示；`onPlayerGone()` 也不再写错误：服务随停歌消失是
   正常生命周期，不是故障。

门禁：314/314 单测、lint 0 issue、契约脚本 0、10/10 自测、权限 7 条无网络、
16KB 对齐、证书 `340ceea2…`。dex 内已核对 "client bind service" 在位、
"start service failed" 已不存在。

成品：APK 2,335,354 B（vc 97 / 1.0.96）SHA-256
`DC669DFC51A890463904E6D8D2A5DE00300524E7DB2F424F2F0699758F1713DF`；
AAB 6,379,837 B SHA-256
`FB13F36C4BDD6D98CB47CBBFCA61244FF928480882EF03692AB3BBCDBB8FC996`。

**未验证**：仍无真机。这版的判据很直接——装上后正常停歌不该再有红字；再次点歌应当
直接出声；真出问题时会看到 `client bind service` / `client bound` / `client attached`
三行里的哪一行停下。

---

## 十四、第八刀：播放器归进程（vc 98）

用户对 vc 96 的反馈是"歌曲停了以后还是会报错"，配图是
`start service failed BackgroundServiceStartNotAllowedException` 与
`client timeout waiting for player` 并存。这两行合起来说明同一件事：**播放
是否出声，被绑在了"服务能不能起来"上**。

### 本质原因

不在某一行代码里，在依赖方向上：

```
UI 点歌  ->  拉起 Service  ->  Service 建 Player  ->  握手/绑定  ->  出声
```

这条链上四个环节每一个都曾单独失败过（vc 91 会话拒绝、vc 96 后台禁
`startService`、vc 96 看门狗超时、服务回收后播放器被 release），而它们的失败
在用户那里永远是同一句话："点了没反应"或者"停歌之后又报错"。补丁补的是链上
某一环，链本身没动。

第一性原理下，这个 App 只有一个进程、一台播放器、一个用户：

* "点歌要出声"只需要**一次同步方法调用**；
* "息屏/后台继续放"才需要前台 Service；
* "通知栏/锁屏/蓝牙"才需要 MediaSession。

三件事被压成一条链之后，最弱的一环决定了全部。所以把它们拆开：

1. `PlaybackEngine` 归 `AppContainer`（进程），播放器随进程存在，永不因服务生死
   而释放；渲染器、缓冲、监听全部跟着上移，服务重建不再重复挂载。
2. `PlayerController` 不再连接任何东西：`playQueue` 就是 `setMediaItems` +
   `prepare` + `play`。没有绑定、没有握手、没有看门狗、没有待执行队列。
3. `PlaybackService` 降级为**由播放状态驱动的外壳**：播放真正开始
   （`EVENT_IS_PLAYING_CHANGED`）才 `ensureSessionHost()` 尽力拉起它，负责
   MediaSession、通知栏、前台保活。它起不来只丢通知，不丢声音；失败只落
   `SessionTrace`，不再写进首页红字。

顺带修掉两处真实缺陷：

* **停歌报错的第二条来源**：旧 `PlaybackService.onDestroy` 会
  `session.player.release()`。服务被系统回收（停歌后最常见）时，界面手里的播放器
  就成了已释放对象，任何一次读状态都抛 `IllegalStateException`。现在 `onDestroy`
  只拆会话、摘监听，播放器不动。
* **元数据不再经过会话**：直接 `setMediaItems` 绕过
  `MediaSession.Callback.onAddMediaItems`，所以 `toMediaItem()` 自己挂
  `MediaMetadata`（`TrackMetadata.kt`，从服务搬出）。否则通知栏与锁屏只剩空标题。
* **错误只报当前的**：`sessionError` 仅由 `onPlayerError` 写入、下一次
  `playQueue` 清空；`startService` 失败只留痕不上屏。

### 删除的东西

`PlaybackBridge`（服务与界面之间的中间人）整份删除；`MediaController`、
`SessionToken`、`connectWatchdog`、`pendingActions`、`queueResolver`、`bound`、
`serviceConnection` 全部消失。少掉的是三处曾经静默失败的分支。

### 门禁

314/314 单测（47 suite）、`lintRelease` 0 issue、契约脚本 0、契约自测 10/10、
权限 7 条无网络、16KB 对齐、证书 `340ceea2…`。dex 内核对：
`PlaybackEngine` 在位、`PlaybackBridge` 已不存在。