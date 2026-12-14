# 米兰音乐 · Milan Music

Android 本地音乐播放器：直接读取设备音频，**不联网、无广告、无账号、不采集数据**。
Jetpack Compose + Media3；曲库、搜索、收藏、全屏播放页、后台播放、桌面小组件。

<img src="screenshots/library.jpg" width="320" alt="曲库界面">

## 构建

前置：**JDK 17**、Android SDK（platform 37.2 / build-tools 37.0.0）、
`ANDROID_HOME` 或 `local.properties` 中的 `sdk.dir`。`JAVA_HOME` 必须是完整 JDK。

```bash
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest    # JVM 单测
```

Release 读取 `~/.android/milanmusic-release.keystore`，口令写在
`local.properties`（已 gitignore）：

```properties
KEYSTORE_STORE_PASSWORD=...
KEYSTORE_KEY_PASSWORD=...
```

```bash
./gradlew :app:assembleRelease :app:bundleRelease
```

不要改变 App 行为，除非任务明确要求。

## 仓库契约

```bash
python3 review/check-repo-contract.py --root .
python3 -m unittest discover -s review -p 'test_check_repo_contract.py'
```

检查器在 CI 中执行，覆盖：包名/compileSdk/minSdk/targetSdk、release 构建只含 arm64-v8a、
manifest 必须移除网络权限、主代码不得出现中文字面量、README 本地链接存在、
JVM 用例不少于 300、AGP/Kotlin/Gradle 不低于工具链下限。权限白名单以
`review/check-shipped-permissions.py` 为准；依赖版本以 `gradle/libs.versions.toml`
为准。**不要再把这两份清单抄回文档**。

`review/` 保留历史审查与发布记录，是归档，不是 agent 指令；不要整目录注入上下文。

仓库未附 License，保留所有权利。视频/音频文件不随仓库分发。
