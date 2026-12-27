# HeyboxAI 开发速查（精简防过期版）

> 只记录稳定不变的工程约定与红线；具体模块结构与实现请直接阅读源码，不在此重复枚举。

## 1. 基础信息
- **类型**：LSPosed / libxposed API 102 模块（无桌面图标，运行在小黑盒主进程内）
- **模块包名**：`io.github.yilink1.heyboxai`
- **目标宿主**：`com.max.xiaoheihe`
- **入口类**：`io.github.yilink1.heyboxai.hook.HeyboxHookModule`
- **产物路径**：`app/build/outputs/apk/release/app-release.apk`（开启 R8 混淆与资源裁剪）

## 2. 硬性设计红线
1. **禁止使用 Emoji**：UI 文案、按钮、Toast、提示词、状态栏均不使用 Emoji。
2. **纯原生 Android View**：宿主内所有弹窗/控件严禁依赖 AppCompat / Material 资源，并关闭 OEM Force Dark（`isForceDarkAllowed = false`）。
3. **固定范围档位**：`仅看主楼 / 前 5 / 10 / 20 / 50 / 100 楼 / 全帖讨论`。
4. **纯本地配置**：配置与历史均存储在宿主本地（`SharedPreferences` + 私有目录），不使用跨进程 `ContentProvider`。
5. **跨版本防御**：宿主反射不得仅依赖单字母混淆名；涉及宿主行为改动优先以真机 `logcat` 为准，不做脱离日志的盲猜式大重构。

## 3. 常用命令

```powershell
# 运行纯 JVM 单元测试
.\gradlew.bat :app:testDebugUnitTest

# 构建 Release APK（含 R8）
.\gradlew.bat :app:assembleRelease

# 安装到真机并查看模块日志
adb install -r .\app\build\outputs\apk\release\app-release.apk
adb logcat -d | Select-String "HeyboxAI"
```

> 若遇 Kotlin 增量缓存异常，先执行 `.\gradlew.bat --stop` 并删除 `app/build/kotlin` 后重编；装包后需强杀小黑盒重启生效。
