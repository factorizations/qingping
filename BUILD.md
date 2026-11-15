# 本机构建

不需要 GitHub Actions，工作区内已备好完整工具链，可在本机直接出 APK。

## 工具链位置（均在 `D:\AI\去广告\_toolchain\`，不随仓库分发）

| 组件 | 版本 | 路径 |
| --- | --- | --- |
| JDK | Temurin 17.0.20.1 | `jdk17\jdk-17.0.20.1+1` |
| Android SDK | cmdline-tools 12.0 | `sdk\`（platforms/android-35、build-tools/35.0.0、platform-tools） |
| Gradle | 8.9 | `gradle-8.9\` |

## 构建命令

在仓库根目录执行（Git Bash / PowerShell 均可，下面是 bash 写法）：

```bash
export JAVA_HOME="D:\\AI\\去广告\\_toolchain\\jdk17\\jdk-17.0.20.1+1"
export ANDROID_HOME="D:\\AI\\去广告\\_toolchain\\sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

"D:/AI/去广告/_toolchain/gradle-8.9/bin/gradle.bat" --no-daemon --console=plain \
  -Pandroid.overridePathCheck=true assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（约 860 KB）

首次构建约 2 分钟（要下载 AGP、Kotlin 插件），之后增量构建 20 秒左右。

## 单元测试

规则回归用例在 `app/src/test/java/com/qingping/RuleEngineTest.kt`，纯 JVM，不需要真机：

```bash
"D:/AI/去广告/_toolchain/gradle-8.9/bin/gradle.bat" --no-daemon --console=plain testDebugUnitTest
```

**必须从纯 ASCII 路径执行。** 测试 worker 的 classpath 是通过命令行传给子进程的，仓库放在 `D:\AI\去广告` 这种中文目录下会被按系统 ANSI 编码破坏，表现是 `ClassNotFoundException: com.qingping.RuleEngineTest`——注意编译和打包不走这条路，所以 `assembleDebug` 一直正常，容易误判成测试本身有问题。本机验证时把工程复制或链接到 `C:\qp-test` 之类路径再跑；CI 上路径是 ASCII，没这个坑。

## 两个 Windows 环境坑

1. **非 ASCII 路径**：AGP 会直接拒绝中文目录，报 `Your project path contains non-ASCII characters`。加 `-Pandroid.overridePathCheck=true` 可绕过，实测资源处理、Kotlin 编译、打包全链路正常。真正的风险在旧版 AGP + Ninja 的 native 构建，本项目是纯 Kotlin，不受影响。
2. **aapt2 的 `Failed to stat ... android.jar` 警告**：中文路径在 aapt2 日志里会显示成乱码，这条 W 级日志不影响结果，`processDebugResources` 正常通过。

## 校验产物

```bash
BT="D:/AI/去广告/_toolchain/sdk/build-tools/35.0.0"
"$BT/aapt2.exe" dump badging app/build/outputs/apk/debug/app-debug.apk | head -3
"$BT/apksigner.bat" verify --print-certs app/build/outputs/apk/debug/app-debug.apk | head -3
```

签名用的是仓库里的 `qingping.jks`，和云构建产物签名一致（SHA-256 `68cc26ac…9282237`），可以在已有安装上升级覆盖。
