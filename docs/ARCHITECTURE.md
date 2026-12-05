# 架构与决策记录

这份文档解释**为什么这么写**。代码能看出做了什么，看不出放弃了什么。

---

## 1. 第一性原理

桌面端的稳定来自"进程不会随便死"；Android 端的稳定只能来自"死了也无害"。

于是有三个不可让步的设计：

| 结论 | 在代码里的落点 |
|---|---|
| 崩溃时拿不到现场，快照只能"事前推" | `Bridge.saveSnapshot` 由 JS 主动调用；`ProjectStore` 原子写 |
| 故障必须分层隔离 | 双进程：`GuardActivity(:main)` 与 `EditorActivity(:editor)` |
| 环境不可控，只能探测 + 降级 | `MemoryBudget` + `RecoveryPolicy` + `Sb3Preflight` |

---

## 2. 关键决策

### 2.1 为什么自建壳，不用 Capacitor/Cordova

不是因为它们不好，而是因为**稳定性最关键的那一刻，它们的封装挡住了你**：

- 渲染进程死亡后必须 `destroy()` 旧 WebView 并新建实例；
- 必须在 Activity 崩溃边界上做进程级隔离；
- 必须精确控制 `WebViewClient` 的每个回调顺序。

这三件事都需要直接持有 WebView 的生命周期。Capacitor 把 Bridge、WebView、生命周期
都包了一层，伸进去改的成本高于自己写一个壳（本工程原生代码约 1800 行）。

### 2.2 为什么 minSdk = 26

`onRenderProcessGone` 是 API 26 才有的。低于 26 的机器上，渲染进程一死就是
无条件的整应用崩溃，**"不闪退"这个承诺在平台上就不成立**。

与其在旧机器上做一个注定做不到的承诺，不如明确不支持。26 覆盖了 2026 年
几乎所有在用设备。

### 2.3 为什么零第三方依赖

`dependencies {}` 是空的，只有 Android Framework。

- 构建期不需要解析 Maven 依赖 → 构建失败的面少了一大半；
- 上游库的兼容性变化不会传导到我们（这个项目历史上被 jest/pnpm/ESM 折腾过）；
- 产物小，冷启动快。

代价：没有 AppCompat，控件是系统样式；没有 AndroidX 的 `ActivityResult`、
`ViewModel`、`SavedState`，这些都用原生 API 手写（`startActivityForResult`、
`onSaveInstanceState`）。

### 2.4 为什么先不开 R8

本工程有 `@JavascriptInterface` 反射桥。R8 的 keep 规则写错不会导致构建失败，
只会在**运行时**让桥静默失效 —— 这种 bug 极难定位。

策略：先在真机上把功能跑通，确认稳定后再开 R8，并配一条"开着 R8 的构建也要
通过冒烟测试"的流水线。`proguard-rules.pro` 里已经把该有的 keep 规则写好了。

### 2.5 为什么不用 SharedPreferences 存崩溃计数

双进程下 SharedPreferences 每个进程一份内存缓存，`:main` 写的值 `:editor` 读不到。
表现是"安全模式永远不生效"，而且极难复现。

改用 `files/state/app-state.properties` + 原子替换。每次读盘（几百字节，可忽略）。

### 2.6 为什么素材按 `<md5>.<ext>` 命名

`project.json` 里每个造型/声音记的是 `md5ext`（如 `a1b2....png`），
`scratch-vm` 会用 `storage.load(type, md5, ext)` 去取，最终拼成
`<assetHost>/<md5>.<ext>`。所以磁盘文件名**直接沿用 md5ext**：

- `AssetServer` 不需要任何映射表，`/__blob/<md5>.<ext>` 直接就是文件路径；
- vm 不需要自定义 storage helper，只改 `assetHost` 一个字；
- 少一层映射，就少一处"URL 拼错"的出错点。

代价：放弃"按内容去重 / 校验"。同一个素材在 sb3 里本来就只有一个 md5，
去重收益本就不大，而路径确定性更值钱。

文件名有严格校验（stem 里不允许出现 `.`，所以拼不出 `..`），非法名字不会写盘，
会退化成 sha256 命名 —— 保证畸形 sb3 也不会写到意料之外的路径上。

### 2.7 为什么桥脚本由原生注入，而不是改 gui 的构建产物

`AssetServer.htmlWithShim()` 在每个 HTML 的 `</head>` 前插入
`<script src="/bilup-bridge.js">`。

这样 `scratch-gui` 可以完全按原样构建，换版本不用改一行 —— 避免了在外部仓库
里维护一个必须同步的补丁分支。

---

## 3. 打开一个大作品时会发生什么

以一个 150MB、300 造型、20 段音频的作品为例：

```
① 用户选择文件
   └─ GuardActivity 起后台线程（导入期间 UI 不阻塞）

② 流式落到 cache（128KB 缓冲）
   └─ 峰值内存：几百 KB。不是 150MB。
      这是第一道闸门：不做这步，后面全是白搭。

③ 预检 Sb3Preflight（几毫秒）
   ├─ 只读 zip 中央目录 + 每个 PNG 的 24 字节头
   ├─ 算出：位图解码后 ≈ 800MB，音频 PCM ≈ 400MB，峰值 ≈ 1.3GB
   └─ 对比本机预算（如 600MB）→ 压力 2.2

④ RecoveryPolicy.decide → REFUSE
   └─ 弹窗说明 + "仍然尝试"；绝不进入必崩路径

⑤ 用户点"仍然尝试" → SAFE 等级
   └─ URL 带 level=safe，Web 层据此关 WebGL、降分辨率、限克隆数

⑥ 逐条解压 → blobs/<md5ext>
   └─ 单条流式，峰值 = 最大那个素材的大小，而不是全部之和

⑦ 编辑器打开，失败则：
   ├─ onRenderProcessGone → return true → 记事件 → 回守护页
   ├─ 下次打开自动降一级（LITE → SAFE）
   └─ 24 小时无崩溃后计数清零
```

**注意 ④：这就是"体面"和"闪退"的分界线。**
用户能接受"这个作品太大了"，不能接受"点一下就没了"。

---

## 4. 恢复阶梯

| 等级 | 触发 | 行为 |
|---|---|---|
| `NORMAL` | 压力 ≤ 0.9 且无崩溃记录 | 全功能 |
| `LITE` | 压力 0.9~1.6，或连续崩过 1 次 | 渲染分辨率封顶、音频不预载 |
| `SAFE` | 连续崩过 ≥ 3 次 | 关 WebGL、限克隆数（100）、禁项目内扩展 |
| `REFUSE` | 压力 > 1.6 | 弹窗说明 + 可选强开 |

升级只发生在**下次启动**，不在崩溃回调里原地重试 —— 原地重试就是
`崩 → 重开 → 再崩` 的死循环。

---

## 5. 已知的取舍（明确写出来，避免以后当成 bug）

| 取舍 | 代价 | 为什么接受 |
|---|---|---|
| minSdk 26 | 不支持 Android 7 及更早 | 那些机器上做不出"不闪退" |
| 零依赖、无 AppCompat | 控件是系统样式，UI 朴素 | 换来构建链稳定 |
| 先不开 R8 | APK 大 ~15% | 避免反射桥被裁掉的运行时不定期故障 |
| 造型按显示尺寸解码（待 JS 侧接入） | 放大到 400% 会糊 | 糊一点 vs 直接闪退 |
| 音频 LRU（待 JS 侧接入） | 连续播放多段音频时首次有解码延迟 | 全解码必然 OOM |
| 内存预算表是经验值 | 机型适配需要实测校准 | Android 没给"我能用多少内存"的 API |
| 导入时复制一份到 cache | 多占一份磁盘 | SAF 的 URI 不支持随机访问 |

---

## 6. 上线前必须补的三件事

1. **真机校准预算表**：`MemoryBudget.sessionBudgetMb` 的数值是估的。
   用 `adb shell dumpsys meminfo` 在低/中/高三档机器上各测三个标准件作品，按实际
   被 LMK 杀的阈值回填。
2. **造型按显示尺寸解码**：这是当前打开大作品内存占用的最大一块，现在仍按原始
   分辨率解码。要改在 `scratch-render` / `scratch-storage` 的解码路径上。
3. **崩溃事件上报**：`CrashLog` 目前只写本地文件，需要一条上报通道才能看到
   线上的 `load / run / edit` 三段分布 —— 没有这个分布，就没法判断优化该往哪投。

Web 侧接入（读 `?project=`、素材走 blob、只存结构、上报就绪）已由
`scratch-gui/src/lib/bilup-mobile.js` 完成，不在上面的待办里。
