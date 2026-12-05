# Bilup Android

Bilup 的 Android 客户端：**自建 WebView 壳**，跑 `scratch-gui` 的构建产物。

设计目标只有一句话：

> **打开大作品不闪退，编辑它也不出事。**

为此整个工程围绕一个事实构建：Android 会随时杀掉你的进程，包括 WebView 的渲染进程。
所以稳定性不来自"防住崩溃"，而来自"崩溃之后应用还活着，且作品没丢"。

---

## 快速开始

```bash
# 1. 静态校验（不需要 Android SDK）
bash scripts/verify.sh

# 2. 构建（需要 Android SDK；本地不建 Web 产物）
./gradlew assembleDebug            # 产物里只有占位首页，用于验证原生壳
./gradlew assembleRelease          # 未注入密钥时产出未签名包

# 3. 完整产物（需要 Node/pnpm，会 clone scratch-gui）
bash scripts/build-web.sh
./gradlew assembleRelease
```

在浏览器里能直接跑 `app/src/main/assets/www/index.html` 做桥的联调。

---

## 目录

```
app/src/main/
  AndroidManifest.xml          双进程声明（:main 守护 / :editor 编辑器）
  java/org/bilup/app/
    BilupApp.java              Application：日志、进程识别、全局崩溃兜底
    GuardActivity.java         守护页/首页（不含任何 WebView 引用）
    EditorActivity.java        编辑器（承载 WebView，随时准备去死）
    core/
      BilupProcess.java        我在哪个进程
      BilupLog.java            文件日志（512KB 轮转）
      CrashLog.java            结构化崩溃事件 + 连续崩溃计数（带 24h 衰减）
      AppState.java            跨进程键值（文件 + 原子写，不用 SharedPreferences）
      MemoryBudget.java        内存预算与 PSS 采样
      RecoveryPolicy.java      崩溃次数 → 打开等级（NORMAL/LITE/SAFE/REFUSE）
    storage/
      AtomicFiles.java         tmp → fsync → rename
      Sb3Preflight.java        读 zip 中央目录 + PNG 头，估算解码后内存
      ProjectStore.java        导入（流式解压 + 内容寻址）、快照、GC
    web/
      AssetServer.java         虚拟 https 源：页面 / 素材 / 作品结构 + 注入桥脚本
      BilupWebViewClient.java  路由 + onRenderProcessGone 接管
      HeartbeatWatchdog.java   主线程卡死检测（独立线程，心跳来自页面主线程）
      Bridge.java              JS ↔ 原生 的 8 个方法
  assets/www/
    index.html                 占位页（CI 会用 scratch-gui 的构建产物覆盖）
    bilup-bridge.js            常驻桥脚本（原生注入，不依赖 gui 构建）
```

---

## 两条必须守住的红线

**1. `GuardActivity` 里不能出现 `WebView`。**
守护进程存在的唯一意义是"编辑器进程炸了它还在"。一旦它加载了 WebView
（哪怕只是 import 引起的类加载把 native 库带进来），这个设计就失效了。
`scripts/verify.sh` 会检查这一点。

**2. `onRenderProcessGone` 必须 `return true`。**
返回 `false` 是系统默认行为，含义是"我不处理"，系统会把宿主 App 一起杀掉 ——
用户看到的就是闪退。这一行是"不闪退"的全部技术前提。

---

## CI / 发布

| 工作流 | 触发 | 做什么 |
|---|---|---|
| `CI` | push / PR / 手动 | 静态校验 → 构建 scratch-gui → 打进 assets → `assembleDebug` → 上传可用的 APK |
| `Release` | 打 tag `v*` / 手动 | 同上 + 签名 `assembleRelease` → 发布 GitHub Release |

CI 出来的 APK **是可用的**（含完整编辑器），只是用 debug 签名。它会在打包后断言
`assets/www/editor.html` 确实存在 —— 否则说明前端没打进去，直接让流水线红掉，
免得又产出一个只有占位页的空包。

### 必须配置的 Secrets

两套名字都认，任选其一（gradle 侧按 `BILUP_*` → 旧名 的顺序回退）：

| 新名 | 旧名（仓库里已有） | 说明 |
|---|---|---|
| `BILUP_KEYSTORE_BASE64` | `KEYSTORE_FILE` | release keystore 的 base64 文本 |
| `BILUP_KEYSTORE_PASSWORD` | `KEYSTORE_PASSWORD` | keystore 密码 |
| `BILUP_KEY_ALIAS` | `KEY_ALIAS` | 密钥别名 |
| `BILUP_KEY_PASSWORD` | `KEY_PASSWORD` | 密钥密码（通常同上） |
| `BILUP_GIT_TOKEN` | —— | 可选，`scratch-gui` 为私有仓库时才需要（当前是公开的） |

> base64 里带换行或 BOM 都可以，gradle 会先清洗再解码；解码后小于 512 字节会
> 直接报错，避免把一段无效文本当成密钥、直到签名阶段才失败。

> **签名密钥必须沿用旧的 `org.bilup.app` 那一套**（旧仓库备份在
> `E:\Bilup\_archive\capacitor-legacy-20261205`）。换了 key，老用户无法覆盖安装，
> 只能卸载重装 —— 本地作品会一起没掉。

发版流程：

```bash
git tag v2.1.0 && git push origin v2.1.0
```

`versionCode` 由版本号算出（`major*10000 + minor*100 + patch`），保证单调递增。

---

## Web 侧接入（已完成）

`scratch-gui` 那边新增了一个文件：**`src/lib/bilup-mobile.js`**，并在
`src/playground/editor.jsx` 里 `import` 了一行。它在浏览器/桌面里完全不生效
（`window.BilupNative` 不存在就直接返回），只做四件事：

| 契约 | 实现 |
|---|---|
| 读 `?project=<id>&level=` | `URLSearchParams` |
| 作品结构 | `fetch('/__project/<id>/project.json')` → `vm.loadProject(object)`（不经过 JSZip） |
| 素材 | `storage.setAssetHost(origin + '/__blob')` → `<md5>.<ext>`，与 sb3 的 md5ext 完全一致 |
| 自动保存 | `vm.toJSON()` 只存结构；新素材走 `Bilup.saveBlob()` 单独上传 |

自动保存的三个触发点：`PROJECT_CHANGED`、`targetsUpdate`（3 秒防抖），
以及"用户动过手就 15 秒落一次盘"的兜底 —— 因为拖一个积木可能两个事件都不发。
运行中不做快照（内存最紧张的时刻再叠一次序列化最容易压垮）。

### 仍然是待办

1. **造型按显示尺寸解码**：现在仍按原始分辨率解码，这是打开大作品内存占用的大头。
   要改在 `scratch-render` / `scratch-storage` 的解码路径上，不在本仓库。
2. **克隆体上限**：`scratch-vm` 没有内建上限，需要一个可控的钩子。
3. **真机校准预算表**：`MemoryBudget.sessionBudgetMb` 的数值是估的，要用
   `adb shell dumpsys meminfo` 在低/中/高三档机器上实测回填。
4. **崩溃事件上报**：`CrashLog` 目前只写本地文件。

---

## 许可

GPL-3.0（与上游 scratch-gui 一致）。
