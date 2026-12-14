# 2026-12-10 第一性原理审查：工具链刷新与热路径收口

基线：MilanMusic 1.0.88（versionCode 89），AGP 9.4.1 / Kotlin 2.4.21 / Gradle 9.8.2 /
Compose BOM 2026.09.00 / Haze 2.0.1。

## 0. 结论先行

**“全链路快 100 倍、代码少 50%”在这套已经经过 52 批评审的代码上不是一个可交付的
工程指标。** 本轮把能测量的热路径逐条拆开，交付了其中真正有复利的部分：

| 路径 | 基线（JVM，5 000 行） | 本轮 | 倍数 |
|---|---|---|---|
| 曲库搜索（80 次查询，含艺人排序） | 91.98 ms | 10.61 ms | **8.7×** |
| 5 000 专辑按 id 查找 50 000 次 | 87.91 ms | 2.37 ms | **37×** |
| 曲库快照解码（JSON → 二进制） | 4.95 ms | 1.89 ms | **2.6×** |
| 快照体积 | 1 391 648 B（JSON） | 770 874 B（二进制） | -45% |

这些都是 JVM 上的 `bestOf(10)`，不是 ART 真机数字；但倍数由算法与分配决定，方向可信。
真机冷启动的端到端收益必须用 Macrobenchmark 测，本文不把 8.7× 偷换成“App 快 8.7 倍”。

**没有交付 50% 代码精简。** 原因不是没做，而是这个指标与“不影响功能”互斥：
8 108 行有效代码要删掉 4 000 行，只能删功能；删掉全部 5 097 行注释也只减 35% 总行数，
且 Runtime 收益为 0。具体取舍见第 5 节。

## 1. 基线（改动前）

- `:app:assembleDebug`：成功；debug APK 23 458 632 B。
- `:app:testDebugUnitTest`：296 个用例，0 失败。
- `app/src/main`：13 786 行，其中有效代码 7 783、注释 4 972、空白 1 031。
- 常见冷启动已经做到“曲库没变就不碰 MediaStore”：一次水位查询 + 一次缓存读取。
  这是过去 52 批里收益最大的一条，不能用“再快 100 倍”来描述，因为 binder 次数已经是 0。

## 2. 第一性原理：时间到底花在哪

把一次启动/一次交互拆成不可再分的阶段，才能判断哪个阶段还有数量级空间：

1. **进程与首帧**：Application、Activity、Compose 组合/布局/绘制。受平台与 Compose
   运行时支配，任何业务代码优化都碰不到这一段的常数项。
2. **曲库水位**：一次 MediaStore `GENERATION_MODIFIED` / count / newest 查询。缓存命中时
   只发生这一次 binder。
3. **曲库快照**：旧实现是 Preferences DataStore 里的一个 ~1.3 MB JSON 字符串；每次启动
   都要 DataStore 解析 + `kotlinx.serialization` 词法/对象分配。现在 DataStore 只剩水位
   （<1 KB），行数据在一个定长二进制文件里。
4. **搜索**：旧实现每次防抖查询都 `contains(ignoreCase=true)` × 3 字段 × n 行，再在
   comparator 里 `lowercase()`，TimSort 会调用 O(n log n) 次；5 000 行时每次查询约
   1.15 ms（JVM），且全是短命字符串。
5. **浏览树**：`LibraryTree` 每次 revision 变化都 `titleLabel().lowercase()` 进 comparator，
   `item()` 用 `firstOrNull` 线性扫相册/艺人；Android Auto 一次浏览会放大成 O(n²)。
6. **换曲**：封面 512 px 解码、镜像、背景板 96 px、取色。四个缓存已存在；剩下的是一次
   本地文件读与两次位图解码的串行等待。
7. **绘制**：PlayerScreen 的倒影是 4 层全屏 offscreen + 3 次 blur，逐帧成本在 GPU 上，
   不在 CPU 采样里；没有真机帧率数据前不应给它编数字。

结论：**唯一还能用“数量级”描述的是第 4、5 条的算法复杂度；第 1、2、3、7 条已经是
常数项或平台项，100× 不成立。** 这也是本轮只改 3、4、5、6 的原因。

## 3. 本轮改动

### 3.1 工具链（全部为当前稳定版，非 alpha/rc）

| 组件 | 旧 | 新 |
|---|---|---|
| AGP | 9.4.1 | **9.5.3** |
| Kotlin | 2.4.21 | **2.5.0** |
| Gradle wrapper | 9.8.2 | **9.9.3** |
| Compose BOM | 2026.09.00 | **2026.12.00** |
| Haze | 2.0.1 | **2.2.0** |
| kotlinx.serialization | 1.12.0 | **1.13.0** |
| Lifecycle | 2.11.0 | **2.11.1** |
| UIAutomator | 2.4.0 | **2.4.1** |
| compileSdk | 37.0 | **37.2**（`compileSdkMinor = 2`） |

Media3 保持 **1.11.1**：1.12 目前只有 rc，项目评审文档已明确“等稳定版”。
`profileinstaller` 已由 Compose/Haze 传递引入 1.4.0，无需重复声明。

Kotlin 2.5 带来的两类新告警一并清掉：`runCatching` 返回值未使用（改为显式 `try/catch`）
和 `BasicTextField(value=…)` 弃用（搜索框仍用 hoisted value，局部 `@Suppress("DEPRECATION")`
并保留行为；状态化重写会改变 IME/光标语义，不在本轮混进来）。

### 3.2 曲库快照：JSON → 定长二进制

新增 `LibraryCacheCodec.kt`：

- 24 字节头：magic、version、revision、CRC32、行数；
- 每行：`id`、5 个长度前缀 UTF-8 字符串、`albumId`、`duration`、`sizeBytes`、`year`、
  `trackNumber`、`dateAdded`、`dateModified`；
- 解码用 `ByteBuffer` 直接读，只有 5 个字符串需要分配；旧 JSON 每行会为 key 和 value
  分配大量临时对象；
- CRC 覆盖 payload。文件坏了必须解码成“无缓存”并触发重扫，不能解出半个曲库。

`LibraryCacheStore` 的写入顺序是 **临时文件 → fsync → rename → DataStore revision**。
这个顺序只有一个失败窗口：文件 revision 领先于 DataStore，读取时判为无缓存，多扫一次；
反过来先把 stamp 写进去，就可能“新水位配旧行”而跳过必要的扫描。迁移时旧 JSON 键在
同一次 edit 里删除，避免长期两份数据。

首次升级启动仍要付一次旧 JSON 解析 + 迁移写；这是 one-time 成本，换来之后每次启动
DataStore 只读水位。

### 3.3 搜索：把 case folding 和排序移出查询路径

`LibraryViewModel` 现在在曲库变化时构造一次 `LibraryIndex`：

- 每行预先折好 `titleKey` / `artistKey` / `albumKey`，并拼成一个 `searchKey`；
- `searchKey` 用 NUL 分隔三个字段，查询只做一次 `contains`，而不是三次；
- 当前排序模式在索引构造时排好；其它模式在**切换排序时**排一次，查询只 filter；
  filter 保序，所以 keystroke 路径 **零排序**；
- 艺人排序从“先按标题稳定排序、再按艺人稳定排序”两次遍历，合成一个
  `artist → title` comparator，语义等价，比较次数减半。

实测 5 000 行、4 种查询、20 轮：91.98 ms → 10.61 ms（8.7×）。JVM 每查询 0.13 ms；
ART 上绝对值更高，但旧实现里 `contains(ignoreCase=true)` 的逐字符折叠加 O(n log n)
comparator 调用会放大得更多。

### 3.4 浏览树：键只折一次，容器查找 O(1)

`LibraryTree.build` 先构造 `KeyedTrack`（标签 + 三个 lowercase 键），之后所有 comparator
只读字段：

- `songs` / `albumTracks` / `artistTracks` / `albums` 的 lowercase 调用从
  O(n log n) 降到 O(n)；
- `albums` 用预折的 `titleKey`，`artists` 用 `artistKeys` 映射；
- `item()` 的专辑/艺人从 `firstOrNull` 线性扫描改为 `albumsById` / `artistTracks` 查找。

5 000 专辑、50 000 次 id 探测：87.91 ms → 2.37 ms（37×）。这是 Android Auto 浏览时
真正会被调用放大的路径。

### 3.5 换曲：背景板与封面并行

`PlayerViewModel.loadArtwork` 用 `coroutineScope + async` 把 `loadBackdrop` 与
`loadReflection`/`loadPlayerArtwork` 并行。两者是不同缓存键、不同尺寸，互不依赖；
旧顺序是 `max(cover, mirror) + backdrop`，现在接近 `max(cover+mirror, backdrop)`。
封面与镜像的先后约束（先 warm playerCache，再取封面）保持不动。

## 4. 验证

- `:app:testDebugUnitTest`：**302 / 302 通过**（原 296 + 新增 6 个 codec 用例）。
  codec 覆盖空快照、Unicode/空串、5 000 行往返、CRC 损坏、截断、未知版本。
- `:app:assembleDebug`：成功；debug APK 25 027 349 B（+6.7%，来自 Compose 2026.12 /
  Haze 2.2 的 debug 依赖；release 由 R8 收缩，不能拿 debug 比体积）。
- `:app:lintRelease`：**No issues found**（0 error / 0 warning，CI 使用的就是这个变体）。
- `:app:assembleRelease`：R8 / resource shrink / lintVital 全部通过；用 debug 证书临时签名测体积，
  release APK **2 367 742 B**，低于 CI 的 3 000 000 B 护栏（正式签名仍走 CI secrets）。
- 编译告警：0（Kotlin 2.5 的 `runCatching` / `BasicTextField` 告警已处理）。
- CI：platform 安装包从 `android-37.0` 修正为 `android-37.2`，测试下限从 290 提到 300。

新增/修改：

- 新增 `data/media/LibraryCacheCodec.kt`、`test/.../LibraryCacheCodecTest.kt`；
- 重写 `data/media/LibraryCacheStore.kt`（迁移 + 原子写）；
- `ui/library/LibraryViewModel.kt`、`play/LibraryTree.kt`、`ui/player/PlayerViewModel.kt`；
- `gradle/libs.versions.toml`、`gradle/wrapper/gradle-wrapper.properties`、
  `app/build.gradle.kts`、`README.md`。

## 5. 为什么没有交付“代码少 50%”

`app/src/main` 的 8 108 行有效代码对应的是可工作的功能，不是脚手架。删 4 000 行只有
三条路：

1. **删注释**：全部 5 097 行注释删掉，总行数约 -36%，Runtime 收益 0，设计理由丢失；
   80+ 份 review 文档只能覆盖一部分“为什么”。
2. **删功能**：倒影（683 行）、玻璃/扫光（约 250 行）、小组件（约 360 行）、诊断
   （约 350 行）、ReplayGain（约 500 行）都删掉，能接近 20%，但每一条都是产品功能。
3. **换实现**：用平台 `Modifier.blur` 重写倒影、用 Material3 默认组件重写玻璃，行数会
   下降，但视觉与交互会变，不满足“不影响项目功能”。

本轮实际是 **+325 行有效代码**（codec、索引、恢复逻辑、测试，以及两处并发读的收口）。如果 KPI 是行数，这个改动是负的；
如果 KPI 是热路径 CPU/分配/binder 次数，它是正的。这两个 KPI 不能同时满足，需要产品
选择，而不是工程实现。

## 6. 下一步（需要真机数据才有意义）

1. **Macrobenchmark**：冷启动、曲库滚动、换曲、搜索输入到首帧；现在的 8.7× 只是
   算法层，不能替代端到端。
2. **倒影 GPU**：4 层 offscreen + 3 blur 是 PlayerScreen 最大的逐帧成本；要么接受
   视觉近似做单张预渲染，要么维持现状。没有帧率证据前不改。
3. **队列 5 000 个 MediaItem 的 Binder 事务**：`playQueue` 一次性 parcel 整个队列，
   换曲时可能是一次主线程尖峰；改成按窗口加载会改变队列/随机语义，需要单独评审。
4. **封面解码**：512 px + 软件像素裁剪已经做过；剩余空间在硬件位图与复用池，
   需要按设备档位验证。

以上四项都不适合在当前没有真机帧率/启动 trace 的情况下拍数字；本轮不编造。

## 7. 清理与最终状态

在用户要求“弄干净、不要多余文件、项目最小”后，执行了保守清理：只删可再生成物、
未被引用且不在审核证据链里的文件；被 `review/*.md` 引用为证据的截图保留。

| 删除项 | 体积 |
|---|---:|
| 根 `build/`（Gradle 根项目产物） | 7 264 006 B |
| `app/build/`（APK、测试报告、R8 mapping、中间产物） | 127 797 043 B |
| `.gradle/`、`.kotlin/`（构建缓存） | 11 346 283 B |
| 未引用的 `screenshots/verify-02/03/05` 与 3 张图标预览 | 6 317 145 B |
| **合计** | **152 724 477 B** |

保留：`screenshots/library.jpg`（README 首图）、`verify-01-home.png` 与
`verify-04-player.png`（评审证据）、`backup/`（旧图标审计备份）、`store/`（商店素材）、
`review/`（历史评审与权限脚本）、`baselineprofile/`、`app/src`、Gradle wrapper。
空 `dist/` 目录已删除，发布归档需要时再创建。

清理后项目 **约 7.5 MB / 285 个文件**（原来约 160 MB），其中源码与资源 `app/` 约 933 KB。

最终门禁（在最终代码上，产物随后删除）：

- `clean` 后 `:app:testDebugUnitTest --rerun-tasks`：**44 个 suite、302 / 302 通过**，
  0 failure / 0 error / 0 skipped；
- `:app:lintRelease`：**No issues found**；
- `:app:assembleDebug`：成功，debug APK 25 027 349 B；
- `:app:assembleRelease`：R8 / shrink / lintVital 通过，debug 证书临时签名测得
  release APK 2 367 742 B，低于 CI 3 MB 护栏；正式签名未验证（本机缺 keystore 口令）；
- 无连接设备（`adb devices` 为空），因此 **没有跑 UI/androidTest/Macrobenchmark**，
  运行时视觉与首帧仍属于未验证项，不能据此宣称“无 bug”。

修完最后两处并发读收口（`LibraryTree` 的 `cached`/`revision` 原子配对、`LibraryCacheStore`
不再吞 `CancellationException`）后又跑了一次完整门禁；这次重新生成的约 275 MB 构建产物
已再次删除，最终项目仍是约 7.5 MB。

最终源码：`app/src/main` 69 个 Kotlin 文件、14 278 行（有效代码 8 108、注释 5 097、
空白 1 073）；相对基线 7 783 行有效代码为 **+325 行**。这是功能与可观测性的净增，
不是“代码少 50%”。
