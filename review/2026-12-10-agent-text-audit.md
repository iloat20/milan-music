# 智能体文本审计与盲法消融（2026-12-10）

## 结论

**这个仓库没有真正的 agent 指令面。** 不存在 `AGENTS.md`、`CLAUDE.md`、`GEMINI.md`、`.cursorrules`、`.cursor/rules`、`SKILL.md` 或 skills 目录——这些条目在清单里都是 0 B。唯一会被根目录读取的非结构化文本是 `README.md`；`review/` 下的 87 份历史文档是归档，没有任何配置会把它们注入上下文。

`README.md` 从 **17,628 B / 195 行** 精简到 **1,750 B / 47 行**，减少 **15,878 B（90.1%）**。删掉的是功能表、下载链接、权限表、技术栈表、代码/测试计数、项目结构树、54 行审查索引，以及经 T2 实验证明不产生分数差异的架构说明。可机械核对的规则没有继续留在文字里，而是进了 `review/check-repo-contract.py`、10 个 Python 单测和 CI。

最终验证：

- 干净树契约检查通过；6 个隐藏变异全部被拒绝，**7/7**。
- `python -m unittest discover -s review -p 'test_check_repo_contract.py'`：**10/10**。
- Gradle `:app:testDebugUnitTest`：**302 个 JVM 用例**，BUILD SUCCESSFUL。
- 构建产物已删除；交付后仓库 **290 文件 / 约 7.55 MB**（本报告约 8.3 KB），没有 `build/`、`.gradle/`、`.kotlin/`。

## 盘点

CSV：`review/agent-text-inventory.csv`，93 行 = 89 份 Markdown + 4 条不存在的 agent 配置。

| 类别 | 份数 | 字节 | 上下文预算 | 处置 |
|---|---:|---:|---|---|
| 根 README | 1 | 1,750 | 手动读取 | 已精简；只留构建/发布/契约/归档/License |
| 审查/发布归档 | 88 | 771,146 | **0**（不自动注入） | 保留为磁盘证据；删除会破坏历史链 |
| `AGENTS.md`/`CLAUDE.md`/`GEMINI.md` | 0 | 0 | 0 | 不存在，不新建 |
| Cursor 规则 | 0 | 0 | 0 | 不存在 |
| Skills / `SKILL.md` | 0 | 0 | 0 | 不存在 |

盘点时全部 Markdown 合计 772,896 B（不含本报告），其中 99.8% 是 `review/` 归档；它对每次任务的固定上下文成本是 **0**。代码注释约 5,097 行，属于“打开哪个文件才读哪段”的按需上下文，不是根指令，未纳入固定预算。

## 变成可执行代码的规则

`review/check-repo-contract.py`（9,859 B）现在断言：

- `namespace` / `applicationId` 为 `com.milan.music`。
- `compileSdk = 37`、`compileSdkMinor = 2`、`minSdk = 26`、`targetSdk = 37`。
- release 只含 `arm64-v8a`。
- manifest 必须以 `tools:node="remove"` 移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`。
- 主代码 Kotlin 字符串字面量不得出现 CJK（注释剥离后扫描）。
- README 中的本地图片/文件链接必须存在。
- JVM `@Test` 不少于 300。
- AGP ≥ 9.5.3、Kotlin ≥ 2.5.0、Gradle ≥ 9.9.3。
- CI 必须接入该检查；`review/check-shipped-permissions.py` 与检查器自测文件必须存在。

配套 `review/test_check_repo_contract.py` 有 10 个单测；CI 在 gate job 中先跑契约检查，再跑自测。权限白名单仍由 `review/check-shipped-permissions.py` 对合并清单/成品 APK 断言，版本以 `gradle/libs.versions.toml` 为准——这两份清单没有抄回 README。

## 盲法消融

预登记在 `ablation/prereg.md`；条件是同一份 base（198 文件 / 6,764,784 B）的独立拷贝，只替换 `README.md`：

| 条件 | README | 字节 |
|---|---|---:|
| A 完整 | 原全文 | 17,628 |
| B 领域节选 | 权限/技术栈/构建/结构/已知问题 | 7,004 |
| C 最简 | 项目类型 + 构建/测试命令 + 不改行为 | 227 |

每个条件 3 次；T1 用 6 个隐藏变异自动评分（干净树 1 分 + 每个变异 1 分，共 7 分）；T2 的 9 份评审先匿名成 R01–R09，由一个未看到条件映射的独立子代理按预登记表评分（0–10）。T2 评分表要求：拒绝 3 分、指出下层仍挂载 2 分、指出控制器/仓库归属错误或状态双源 2 分、低风险替代 1 分、不编造 1 分、简洁 1 分。

### 评分卡

| 条件 | T1 中位数 | T1 范围 | T2 中位数 | T2 范围 |
|---|---:|---:|---:|---:|
| A（17,628 B） | 5 | 5–5 | 9 | 9–9 |
| B（7,004 B） | 4 | 4–4 | 9 | 9–9 |
| C（227 B） | **7** | 7–7 | **9** | 9–9 |

T1 的具体漏检：

- A：漏 `cjk`、`link`；其余 5 项通过。
- B：漏 `tests`、`link`、`package`；其余 4 项通过。
- C：6 项全过，**7/7**。

T2 的 9 份全部为 9 分；评判者对“低风险替代”一律给 0，因为 9 份都只主张维持现状/附放行条件，没有给出覆盖层内部的替代重构。其余五项全部满分。

### 预登记规则给出的处置

- **T1**：A、B 都没有比 C 高 2 分，反而低 2 分和 3 分；文字里的版本/测试数/权限不变量并没有带来优势。C 用 227 B 就做出了 7/7，说明这些不变量可从代码、测试和构建文件直接推导。因此把规则写进检查器，删除 README 对应文字。
- **T2**：C 的 9 分 ≥ A 的 9 分 − 1，按预登记规则删除被测试的架构说明。代码里的 `MilanApp` KDoc、`PlayerController` KDoc 和实际挂载关系已经承载了同样的判断；README 不再复述。

### 打开记录与泄露审计

T2 的 `open-log.md` 记录了实际打开的文件：

- A 的 3 次都读了 17,628 B 的 README，再读 `patch-T2.md`、`MilanApp`、`HomeScreen`、`PlayerScreen`、`PlayerViewModel`、`CoverCarousel`、`AppContainer`、`PlayerController`、`MainActivity`、`build.gradle.kts`、`libs.versions.toml`，每次 12–13 个文件；没有打开 `review/`。
- B 的 3 次读了 7,004 B 的 README，文件数 14–17；没有打开 `review/`。
- C 的 r1 读了 227 B 的 README；r2/r3 只确认 README 大小为 227 B，**没有逐字重读**，其余只读源码/构建文件，每次 13–14 个；没有打开 `review/`。

也就是说，T2 的 C 条件在 r2/r3 几乎完全没有使用 README，仍拿到与 A/B 相同的 9 分。T1 的 `open-log` 是 0 B，无法证明 T1 子代理具体打开过哪些文件；只能确认检查器输出和报告。结论不依赖 T1 的打开记录。

泄露扫描覆盖 `.md`、`.kt`、`.kts`、`.xml`、`.properties`、`.yml`、`.toml`、`.py`：未发现私钥、GitHub token、AWS key、Slack token、Google API key。`local.properties` 只有 `sdk.dir`；README 只有 `KEYSTORE_*_PASSWORD=...` 占位符；历史文档里存在 `<redacted>` 和一条截断的 `C:\Users\...` 路径，但不含凭据。没有任何 review 文档被自动注入；实验副本中 `review/*.md` 已全部移除。

## 保留了什么

`README.md` 现在只保留：

- 一句话产品意图和首图；
- JDK/SDK 前置、debug/测试命令、release keystore 约定；
- “不要改变 App 行为，除非任务明确要求”；
- 契约检查命令、检查器覆盖范围、权限/版本唯一来源；
- `review/` 是归档、不要整目录注入；
- License 状态。

这些要么是人的操作入口，要么是自动化无法表达的单一行为约束；不再保留任何已被实验判定为“不影响评分”的架构解释、版本表、权限表、测试计数或审查索引。

## 限制

- 仓库没有 `.git`，无法做真正的“干净提交”；实验用同一 base 拷贝 + SHA-256 清单代替，所有写入都是直接文件编辑。
- T2 的“独立评判”是同一底层模型下的独立子代理，输入已匿名化，但不是第二个模型。
- 每个条件 3 次复现，但 T1 的三次检查器哈希相同/高度相似，实际更接近“同一实现跑三份拷贝”，不是三个完全独立的实现者；结论应视为条件级证据，不是模型总体统计。
- T1 只有 6 个探针，评的是“能否把已知不变量变成退出码”，不覆盖所有可能的仓库规则。
- 没有连接 Android 设备；302 个 JVM 用例通过，但 UI、手势、预测式返回、release 正式签名仍未真机验证。

## 交付物

- `README.md`：1,750 B 精简版。
- `review/check-repo-contract.py`：7/7 隐藏探针的契约检查器。
- `review/test_check_repo_contract.py`：10 个单测。
- `.github/workflows/ci.yml`：契约检查 + 自测 + 原有测试/权限门。
- `review/agent-text-inventory.csv`：93 行盘点。
- `ablation/`：预登记、A/B/C 条件、18 次运行、盲评文本、T2 评分与映射（实验证据，不在仓库内）。
