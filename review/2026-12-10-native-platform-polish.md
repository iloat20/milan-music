# 米兰音乐 · 原生平台标准打磨报告（2026-12-10）

> 范围：`milan-music-main`（Kotlin + Compose + Media3，`com.milan.music`）。
> 方式：三路只读审计（原生/Compose、Media3/系统集成、构建/性能/质量）→ 总编排裁决 → 一次实施 → 一次全新上下文的独立复核（强制 `--rerun-tasks` 重跑）。
> 约束：不联网、无广告、无账号、不采集数据；播放页仍是覆盖层而非导航目的地；播放服务随进程存活；离线权限白名单不扩权；不改变现有公开行为。
> 设备：**本轮无任何 Android 设备/模拟器**。凡涉及观感、TalkBack 实际播报、通知栏实际渲染、真机播放行为的结论，全部标注"无法设备验证"，未做任何真机声明。

---

## 0. 结论

- 这个工程已经很成熟：三路审计核实出 **26 + 28 + 11 项"已经做对"** 的平台实践（edge-to-edge、预测式返回、Insets、无障碍语义、MediaSession 浏览契约、前台服务类型、音频焦点/becoming-noisy、WakeLock 策略、R8 规则、配置缓存兼容等）。本轮**没有为"看起来更原生"而重写任何已正确的实现**。
- 实际只改了 **5 组、11 个文件**，每组都有客观标准或实测数值支撑；**没有一项改功能**。
- 门禁：**316/316 JVM 用例通过（基线 302 + 新增 14）**、`lintRelease` **No issues found**、`assembleDebug` **BUILD SUCCESSFUL**、仓库契约脚本与它的 10 条自测全通过、`compileDebugKotlin` **零 `w:` 警告**。
- 唯一 P1 遗留是「应用级 baseline profile 从未采集」——它需要真机，本轮**做不了**，如实留档。

---

## 1. 基线（改动前，由总编排先行实测锁定）

| 项目 | 数值 |
|---|---|
| JVM 用例 | 302 tests / 44 suites / 0 failures / 0 errors / 0 skipped |
| `:app:lintRelease` | `No issues found.` |
| 工程规模 | 290 文件 / 约 7.55 MB（已删除 build/.gradle/.kotlin） |
| 工具链 | AGP 9.5.3、Kotlin 2.5.0、Gradle 9.9.3、Compose BOM 2026.12.00、Media3 1.11.1、JDK 17.0.21 |

改动后：**316 tests / 47 suites / 0 failures**；仓库 294 文件 / 7.21 MB（290 + 4 个新增文件）。

---

## 2. 实际改动（5 组，11 文件）

### 2.1 通知栏小图标：从 Media3 通用音符换成应用自有剪影

| 项 | 内容 |
|---|---|
| 文件 | `app/src/main/res/drawable/ic_stat_milan.xml`（新增）、`app/src/main/java/com/milan/music/play/PlaybackService.kt:24, 736-743` |
| 问题证据 | 会话只设了 `sessionActivity` 与 `bitmapLoader`，未注入 provider，于是走 Media3 默认 `DefaultMediaNotificationProvider`，小图标是库自带的**通用音符**——状态栏上看不出这是哪个应用。 |
| 依据 | 状态栏通知小图标应标识所属应用（Android 通知规范）；小图标只认 **alpha 通道**，不能带彩色/渐变。 |
| 改法 | 沿 `ic_launcher_monochrome.xml` 的「唱片环 + 中心点」母题，在 24dp 画板**重新定标**半径（外环 r=8、内孔 r=5、中心点 r=2，纯白 + `evenOdd` 镂空）；`onCreate` 里 `DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_stat_milan) }` → `setMediaNotificationProvider(...)`。渠道沿用库默认 `DEFAULT_CHANNEL_ID`，**不另设 channelId/channelName**，避免已安装用户多出一个重复渠道。 |
| 一个必须记下的实现偏差 | 我最初下发的写法（`Builder.setSmallIcon` / 会话 `Builder.setNotificationProvider`）在 **Media3 1.11.1 上不存在**。实施代理用 javap 核对本地 AAR 后，改用服务侧 protected 钩子 `MediaSessionService.setMediaNotificationProvider`，`setSmallIcon` 挂在 provider 实例上——编译与门禁证明这条路可行。**这是本轮唯一一次"任务书与真实 API 不符"的修正**。 |
| 行为影响 | 仅通知栏/锁屏小图标外观；播放、封面、通知按钮逻辑不变。真机渲染效果**无法设备验证**。 |

### 2.2 浅色主题 `onPrimary` 对比度：白字压金不达标 → 墨色

| 项 | 内容 |
|---|---|
| 文件 | `app/src/main/java/com/milan/music/ui/theme/Theme.kt:14-41`、`app/src/test/java/com/milan/music/ui/theme/LightThemeContrastTest.kt`（新增 4 用例） |
| 实测证据（WCAG 2.1 公式离线计算） | White(#FFFFFF) / Amber(#BE9743) = **2.73:1**；Ink(#2A2419) / Amber = **5.64:1**；GoldInk(#7A5F22) / Amber = **2.21:1** |
| 影响面 | 权限门那个 M3 filled `Button`（`HomeScreen.kt:886`）的标签色走 `onPrimary`；2.73:1 低于 AA 正文 4.5:1。 |
| 改法 | `LightColors.onPrimary: Color.White → Ink`。**只改这一个 token**；`primary`、`primaryContainer`、`secondary`、深色表全部未动。同时把 `LightColors` 由 `private` 改 `internal`，让测试断言**真正生效的那组值**（照 `DarkColors` 的既有口径）。 |
| 一处推翻了审计的建议 | 审计建议改用 `GoldInk`；我实测 GoldInk/Amber 只有 **2.21:1**，比白色更差。达标的是 `Ink`。**没有照单执行。** |
| 新增守护 | `LightThemeContrastTest` 4 条：深浅两套 `onPrimary/primary ≥ 4.5`、浅色三对正文 ≥ 4.5、深色正文 ≥ 7（与 `DarkThemeToneTest` 同口径）。断言读真实主题对象，不在测试里复制色值。 |
| 行为影响 | 权限门按钮文字由白转暖墨（用户可见）；对比度 2.73 → 5.64。观感**无法设备验证**。 |

### 2.3 无障碍语义 4 处（零视觉变化）

| 位置 | 改动 | 依据 |
|---|---|---|
| `ui/components/TrackRow.kt:54, 68` | `.clickable(onClickLabel = playLabel, role = Role.Button, …)` | 可点击行应给出角色与动作标签，TalkBack 才会播报"播放"而不是只读标题 |
| `ui/components/MiniPlayer.kt:74` | `noRippleClickable(..., onClickLabel = stringResource(R.string.cd_open_player))` | 卡片级动作（打开播放页）缺标签 |
| `ui/library/HomeScreen.kt:812-816` | 页签补 `.semantics { this.selected = active }` | `Role.Tab` 已有，但选中态没进语义；`selected` 被外层同名 `Int` 参数遮蔽，必须显式 receiver（注释已写明） |
| `ui/library/HomeScreen.kt:553, 593` | `BasicTextField` 补 `.semantics { contentDescription = searchLabel }` | 输入框无字段名，TalkBack 聚焦时读不出"搜索" |
| `res/values/strings.xml:30-31` | 新增 `cd_search`、`cd_open_player` | 主代码不得出现中文字面量（CI 门禁），文案只进资源 |

TalkBack 实际播报**无法设备验证**（尤其页签 `selected` 是否真被读出，取决于 ROM 的合并语义）。

### 2.4 补两个纯逻辑测试缺口（并抽出一个纯函数）

| 项 | 内容 |
|---|---|
| 测试缺口证据 | `BitmapBudget.slice` 是纯算术却无用例；`UserDataStore.toggleFavorite` 的增删分支埋在 DataStore `mutate` 里，收藏状态反转不会被任何测试抓到。 |
| 改动 | `UserDataStore.kt:30-31` 抽出 `internal fun UserData.withFavoriteToggled(trackId)`，`mutate { it.withFavoriteToggled(trackId) }`（`UserDataStore.kt:83`）逐字等价；新增 `UserDataToggleTest`（5 条：已含移除 / 未含追加末尾 / 空列表 / 两次切换回到原状 / 不动其他元素顺序）与 `BitmapBudgetSliceTest`（5 条：整比例精确 / 分子 0 落到下限 1 / `Int.MAX_VALUE` 走 long 不溢出 / 极小值仍 ≥1 / 向下截断而非四舍五入）。 |
| 一个如实记录的行为约束 | 收藏里**中段元素**「移除再追加」会落到末尾、不恢复原位置（`list - id` / `list + id` 的既定语义）。测试因此用**末尾元素**做"两次回到原状"的断言，没有偷偷改实现去保序。 |
| 行为影响 | 无（逻辑逐字等价，只是可测）。 |

### 2.5 修正一条不准确的注释

`ic_stat_milan.xml` 原注释写"等比缩放"，但 108 → 24 等比换来的环只有约 2.2dp 宽、中心点约 1.3dp，实际是**小尺寸重新定标**（环 3dp、点 4dp）。独立复核把它记为 P3-1，我按实测改成了成立的说法。这个仓库的注释就是规格，注释不真等于规格失真。

---

## 3. 审计提出、但本轮**明确不改**的项（21 项，逐条给理由）

这一节是本报告的主要价值：**改了什么容易看到，没改什么、为什么，才是判断是否乱动的依据。**

| # | 审计建议 | 裁决 | 依据 / 代价 |
|---|---|---|---|
| 1 | 播放页底部补 `navigationBarsPadding()`（P2） | **不改（误报）** | `PlayerScreen.kt:725-727` KDoc 写明「三组内容从封面底边往下依次排开、**都不吸底**，屏幕下方留给色场」。控制条不贴底，导航栏只压在色场上；加 padding 会吃掉这块设计留白。 |
| 2 | 搜索框"清除"26dp、"排序"34dp 触控目标（P2） | **不改** | 容器是 `Modifier.height(46.dp)`（`HomeScreen.kt:574`），48dp 目标物理上塞不进去。任何解法都要么抬高 46dp、要么重分尾部横向预算——都是视觉版面改动，且无真机可验。 |
| 3 | 小组件播放键 38dp（P2） | **不改** | 2×2 版式里封面/标题/按钮的权重已按 launcher 单元宽调过；放大按钮会挤压标题区，属 launcher 版面改动，无真机不可验。 |
| 4 | 引入 `WindowSizeClass` 做平板/折叠屏/横屏自适应（P2） | **不改** | 属产品布局决策（曲库单列 vs 双栏），会改变大屏观感；没有平板/折叠屏设备就无法验收。不是缺陷，是取舍。 |
| 5 | 浅色主题"当前曲目"标题 `primary` 对 Paper 仅 2.46:1（P2） | **不改** | 品牌金强调色是设计师调过多轮的结果；行内已有跳动波形作为**非颜色**线索；改色需要视觉签核，无真机不验。数值已留档（见 §5）。 |
| 6 | 选中对勾 16dp / 空态图标 52dp 同用 `primary`（未单列） | **不改** | 同上：属品牌金前景色，且都是装饰性/辅助图形。 |
| 7 | `imePadding()` 消费 IME inset（P3） | **不改** | 搜索框在**顶部**；给根级加 `imePadding` 会让整页在弹键盘时上移，改变现有观感。`adjustResize` 已声明，真实行为需真机确认。 |
| 8 | 接入 Material You 动态取色（P3） | **不改** | M3 动态取色是 **opt-in**，不接不违规；本应用是固定品牌金（`Color.kt` 有完整的香槟金配方 KDoc）。 |
| 9 | 列表行 lambda memoize / 批量补 `@Immutable`（P3） | **不改** | `build/compose_compiler` 报告不存在，没有 unstable 节点清单、没有重组计数或帧率证据。归档 `2026-10-24-p1-compose-stability.md` 已在有报告时判定过"改不到可测量收益"。凭感觉加 `@Immutable` 会让本该发生的重组被跳过。 |
| 10 | 底栏页签高约 45dp（P3） | **不改** | 与第 2 条同源：抬高就把底栏整体变高，视觉改动无真机不可验。 |
| 11 | 浅色启动窗 `windowBackground` 是纯白、首帧是 Paper #FAF3E1（P3） | **不改** | 两者都是近白，ΔL*≈2，肉眼几乎不可辨；夜间主题已钉同色（有先例），但本轮不做**无法目检**的观感微调。 |
| 12 | `onTaskRemoved` 覆盖未调 `super`（P3） | **不改** | 现版本行为等价（非播放中才停服）；补 `super` 等于引入第二条 `stopSelf` 路径，而 `PlayerControllerLifecycleTest` 只守既有三条释放路径。作为前向兼容风险留档。 |
| 13 | 通知权限被拒后补"去设置开启"引导（P3） | **不改** | 属**新增功能**（新增一个跳系统设置的入口），超出"打磨"边界；`PermissionGate` 已有同类模式可复用，需要单独的产品决策。 |
| 14 | 通知/锁屏加收藏按钮（`setMediaButtonPreferences`，P3） | **不改** | 功能取舍，既有评审已记为 P1-3「需要时再做」；为凑按钮而加会牵动状态刷新与图标下发。 |
| 15 | 系统"最近播放"bare item 兜底补元数据（P3） | **不改** | 极边缘场景（快照无 current 且曲库缓存未命中）；改它要动快照写入或加一次解析，风险大于收益。 |
| 16 | 应用层显式声明音频焦点策略（P3） | **不改** | 现行为完全委托 Media3 默认（永久丢失停播、瞬时丢失暂停、可 duck 降音量、重获续播），与本地音乐播放器惯例一致；再包一层只会制造第二套口径。 |
| 17 | Android 17 AudioHardening 真机复现（P3） | **不做** | 代码路径已符合豁免方向（媒体键/小组件/通知点击），但需要 `adb cmd audio set-enable-hardening` + logcat，无设备。 |
| 18 | 采集应用级 baseline profile（**P1，唯一 P1**） | **做不了** | `app/src/release/` 不存在，全仓无 `baseline-prof.txt`；采集链路配置本身正确（`saveInSrc=true`、`automaticGenerationDuringBuild=false`），但从未在有设备的环境跑过。自有启动路径（App→MainActivity→曲库恢复→首帧）目前无规则覆盖，冷启动该段走 JIT。**无设备即无法做**；也绝不能把采集挂到 `assembleRelease`，否则无设备的构建会直接失败。 |
| 19 | 体积/冷启动"还能省多少、快多少"（P2/P3） | **不做** | 本树无成品 APK、无 dex/arsc/so 分布、无 `am start -W` 基线。任何百分比都不成立，一律降级为"待度量"。 |
| 20 | `ui-tooling-preview` 降为 debug、`baselineprofile` 的 espresso 声明精简（P3） | **不改** | 两者运行时零占用（R8 会裁掉；后者不进发布包），代价只是编译期类路径多一条。没有 dex 残留证据前不动声明。 |
| 21 | 下调 `-Xmx4096m`、`PlaybackTrackIndex`/`LibraryRevision` 补测试（P3） | **不改 / 不能做** | 堆参数无峰值数据；`PlaybackTrackIndex` 的 `Track` 持有 `android.net.Uri`，纯 JVM 单测构造 `Track` 会抛 not-mocked——开 `returnDefaultValues` 或引 Robolectric 都违反"不引入重型测试框架"。`LibraryRevision` 只是 `AtomicLong` 计数器，风险极低。 |

---

## 4. 验证证据（全部为本机真实输出）

| 门禁 | 命令 | 结果 |
|---|---|---|
| JVM 用例（强制重跑） | `.\gradlew.bat :app:testDebugUnitTest --rerun-tasks` | `BUILD SUCCESSFUL`；解析 47 份 XML：**tests=316, failures=0, errors=0, skipped=0**；无 `@Ignore`/`@Disabled` |
| 终验（编排者本人） | `:app:testDebugUnitTest :app:lintRelease :app:assembleDebug` | `BUILD SUCCESSFUL in 2m 27s`；`TESTS=316 FAILURES=0 ERRORS=0 SKIPPED=0` |
| Lint | `.\gradlew.bat :app:lintRelease` | `app/build/reports/lint-results-release.txt` = **`No issues found.`** |
| 打包 | `.\gradlew.bat :app:assembleDebug` | `BUILD SUCCESSFUL`；`app-debug.apk` **25,028,502 B**，SHA256 `D20FD4AD…F09798` |
| 编译警告 | `.\gradlew.bat :app:compileDebugKotlin --rerun-tasks` | **0 条 `w:`**（仓库 CI 是零警告口径） |
| 仓库契约 | `python review/check-repo-contract.py --root .` | 退出码 **0**，契约通过 |
| 契约自测 | `python -m unittest discover -s review -p "test_check_repo_contract.py"` | **Ran 10 tests — OK** |
| 仓库卫生 | 文件/目录统计 | 294 文件 / 7.21 MB；`app/build`、根 `build/`、`.gradle`、`.kotlin` 全部已删；无 `.apk/.log/.bak/.orig/.rej/.tmp` 残留 |

独立复核（全新上下文、不采信实施者自述）另行确认：11 个文件全在声明范围内无越界；清单权限与两条 `tools:node="remove"` 原样；`versionCode 89 / versionName 1.0.88` 派生未动；README、`review/` 归档、`MilanApp.kt`、`PlayerScreen.kt`、Haze 三件套均未被触碰；主代码剥离注释后中文硬编码 0 命中。发现清单 **P0=0 / P1=0 / P2=0**，仅 1 条 P3（已修）。

---

## 5. 剩余风险（只有真机能关闭）

1. **通知栏小图标实际渲染**：不同 ROM 对 24dp 剪影的 tint/裁切策略不同，可能偏小或被统一染色。
2. **权限门按钮文字由白转墨的观感**：对比度达标是硬指标，但"香槟金 + 暖墨"是否仍符合品牌语气，需目检。
3. **TalkBack 播报**：曲目行的"播放"动作、迷你卡的"打开播放页"、页签"已选中"、搜索框字段名——语义已挂，实际播报（尤其页签是否被合并读出）需设备。
4. **三键导航下播放页控制条与导航栏间距**：设计意图是"下方留色场"，但没有在 3-button nav 的机型上量过。
5. **浅色主题"当前曲目"标题 2.46:1**：已量化、已接受、未改；若后续要做，需先在浅色底上目检再决定压暗强调色还是加重字重。
6. **Android 17 后台音频加固（AudioHardening）**：代码路径符合豁免方向，未实测；若某机型不认豁免，小组件冷启动起播可能被静音。
7. **应用级 baseline profile 仍为空**（唯一 P1）：`./gradlew :app:generateReleaseBaselineProfile` 需连设备；采完才会写回 `app/src/release/generated/baselineProfiles/` 并进 `assembleRelease`。
8. **`onTaskRemoved` 前向兼容**：现版本等价，未来 Media3 若在该回调里新增清理逻辑会被跳过。
9. **浅色封面上的白字**（`CoverPalette`）：设计已记录的已知代价，未改。

---

## 6. 回滚

仓库无 `.git`，改动直接落文件。回滚最小集就是这 11 个文件：

- 删除：`app/src/main/res/drawable/ic_stat_milan.xml`、`app/src/test/java/com/milan/music/ui/theme/LightThemeContrastTest.kt`、`app/src/test/java/com/milan/music/data/media/BitmapBudgetSliceTest.kt`、`app/src/test/java/com/milan/music/data/userdata/UserDataToggleTest.kt`
- 还原：`play/PlaybackService.kt`（去掉 provider 注入与 import）、`ui/theme/Theme.kt`（`onPrimary` 回 `Color.White`、`LightColors` 回 `private`）、`ui/components/TrackRow.kt`、`ui/components/MiniPlayer.kt`、`ui/library/HomeScreen.kt`、`res/values/strings.xml`、`data/userdata/UserDataStore.kt`

每一项都是独立的，可以单条回滚，互不依赖。

---

## 附录：为什么"没改"的项比"改"的项多

三路审计一共核实出 65 项**已经符合**平台实践的事实（Compose 26 / Media3 28 / 构建 11），包括：`enableEdgeToEdge()` + 三处 inset 消费、`enableOnBackInvokedCallback` + 可寻回 `PredictiveBackHandler`（含取消回弹）、播放页系统栏图标随封面色反转并在退场还原、`LazyColumn` 稳定 key、进度条 48dp 命中区与完整 `progressBarRangeInfo` 语义、动画倍率跟随系统"移除动画"、`MediaLibraryService` 浏览契约 + `setSessionActivity` + `onPlaybackResumption`、Media3 内部音频焦点与 becoming-noisy、`WAKE_MODE_LOCAL`、快照双库 + revision 校验 + 损坏兜底、R8 规则窄且有据、配置期文件读取走 `providers.fileContents` 与配置缓存兼容。

在一个已经过了 89 个版本的工程里，"重新打磨"的正确形态不是重写，而是：**把还漏的补上，把已经对的证据留档，把不该动的明确写成"不动"。**
