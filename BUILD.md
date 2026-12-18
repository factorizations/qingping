# 本机构建

不需要 GitHub Actions，本地也可以直接出 APK。

## 需要的环境

| 组件 | 版本 | 备注 |
| --- | --- | --- |
| JDK | 17 | 如 Temurin 17 |
| Android SDK | platform 35、build-tools 35.0.0、platform-tools | 路径用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 指定 |
| Gradle | 8.9 | 使用仓库自带的 `./gradlew`，无需单独安装 |

## 构建命令

在仓库根目录执行：

```bash
export JAVA_HOME="$HOME/.local/jdk17"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

./gradlew --no-daemon --console=plain assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

首次构建约 2 分钟（要先下载 AGP、Kotlin 插件），之后增量构建二十秒左右。

### 签名

debug 与 release 都使用仓库根目录的 `qingping.jks` 作为固定签名，可直接覆盖安装升级，不会出现 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。详见 README「签名一致性」。

## 单元测试

规则回归用例在 `app/src/test/java/com/qingping/RuleEngineTest.kt`，纯 JVM，不需要真机：

```bash
./gradlew --no-daemon --console=plain testDebugUnitTest
```

Windows 上的一个坑：测试 worker 的 classpath 通过命令行传给子进程，**仓库放在含中文等非 ASCII 字符的路径下时，classpath 会被按系统 ANSI 编码破坏**，表现是 `ClassNotFoundException`；而编译打包不受影响，容易误判。遇到时把工程放到纯 ASCII 路径（例如 `C:\qp-test`）再跑。

## Windows 环境下的两个坑

1. **非 ASCII 路径**：AGP 会拒绝中文目录，报 `Your project path contains non-ASCII characters`。加 `-Pandroid.overridePathCheck=true` 可绕过（本项目为纯 Kotlin，不涉及该警告真正针对的 native 构建）。
2. **aapt2 的 `Failed to stat ... android.jar` 警告**：中文路径在 aapt2 日志里会显示成乱码，这条 W 级日志不影响结果，`processDebugResources` 正常通过。

## 校验产物

```bash
BT="$ANDROID_HOME/build-tools/35.0.0"
"$BT/aapt2" dump badging app/build/outputs/apk/debug/app-debug.apk | head -3
"$BT/apksigner" verify --print-certs app/build/outputs/apk/debug/app-debug.apk | head -3
```

签名证书指纹由构建时打印（`apksigner verify --print-certs`）。
