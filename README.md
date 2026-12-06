# OpenCode 安卓容器

把 **CLI 版 OpenCode** 装进一个自带 Linux 环境的安卓 App。免 root、离线可用，支持**多标签页并行任务**，并把 OpenCode 依赖的 `Ctrl+X` leader 组合键做成屏幕上的**一键快捷键**——手机软键盘打不出来的组合，点一下就行。

- 交付物：`OpenCodeContainer-1.7.3.apk`（131 MB，已签名，versionCode 13，可直接安装）
- 源码：本目录（Android Studio 工程 + 无 Gradle 的命令行构建脚本）
- 容器内 OpenCode 版本：**2.4.4**（arm64 musl 单文件，已内置，无需联网安装）

> **关于 2.x 的发布渠道**：OpenCode 2.x 不再发布到 npm（`opencode-ai` 停在 1.19.6），改为在 **GitHub Releases**（`anomalyco/opencode`）直接分发二进制。2.2.0 起为 2.x 系列，当前最新 **2.4.4**。本 App 内置 2.4.4，并按 GitHub Releases 做升级通道。

---

## 一、为什么是"容器 + 快捷键"

OpenCode 是 TUI 程序，日常操作大量依赖组合键：

| 动作 | 原生按键 | 手机软键盘 |
|---|---|---|
| 新会话 | `Ctrl+X` 然后 `N` | ✗ 打不出来 |
| 模型列表 | `Ctrl+X` 然后 `M` | ✗ |
| 切换 Agent | `Shift+Tab` | ✗ |
| 输入框内换行 | `Ctrl+J` | ✗ |
| 中断回答 | `Esc` | 通常没有独立键 |

所以这个 App 做了两件事：

1. **容器**：内置 Alpine rootfs + 静态 proot，App 私有目录里跑真正的 `sh`、`git`、`rg`、`opencode`，不碰系统、不需要 root。
2. **快捷键层**：终端下方常驻两条键条，把 leader 组合压成一个按钮；`Ctrl`/`Alt` 点开是组合键面板；宏内容长按可改。

---

## 二、安装与首次运行

**要求**：Android 7.0+（minSdk 24），**arm64** 设备，约 400 MB 可用空间。

1. 安装 `OpenCodeContainer-1.7.3.apk`（需允许"未知来源"）。
2. 首次启动会自动解压运行时：Alpine rootfs（6 MB）+ OpenCode 引擎（245 MB）。进度显示在屏幕上，一般 1–2 分钟，**只需一次**。
3. 进入终端后：

```sh
oc-setup              # 可选：apk add git curl less tzdata
opencode auth login   # 配置模型服务商与 API Key
opencode              # 启动，或点键条上的 ▶ opencode
oc-help               # 随时查看快捷键
```

项目文件放在 `/root`（即 App 私有目录，持久保存）。平板上的文件用顶部 `⇄` 按钮导入，落进容器内 `/sdcard/`（见 §3.4）。

---

## 三、快捷键

### 3.1 屏幕键条（第二行：OpenCode 动作宏）

| 按钮 | 实际发送 | 作用 |
|---|---|---|
| `▶ opencode` | `opencode\r` | 启动 CLI |
| `⏎ 提交` | `\r` | 提交输入 |
| `⇧Tab Agent` | `ESC [ Z` | 切换 Agent（build ⇄ plan） |
| `^C 清空` | `0x03` | 清空输入框 / 中断 |
| `^X n 新会话` | `0x18 n` | 新建会话 |
| `^X m 模型` | `0x18 m` | 模型列表 |
| `^X a Agent 列表` | `0x18 a` | Agent 列表 |
| `^X l 会话列表` | `0x18 l` | 列出所有会话 |
| `^X u 撤销` | `0x18 u` | 撤销上一轮 |
| `^X c 压缩上下文` | `0x18 c` | compact 会话 |
| `^X q 退出` | `0x18 q` | 退出 App |
| `^P 命令面板` | `0x10` | 命令面板 |
| `^O 最近会话` | `0x0f` | 最近会话 / 项目列表 |
| `^B 后台运行` | `0x02` | 把阻塞任务转到后台 |
| `^X t 终端` | `0x18 t` | 打开/关闭终端面板 |
| `^X f 会话内搜索` | `0x18 f` | 在当前会话里查找 |
| `^J 输入内换行` | `0x0a` | 多行输入 |
| `@ 引用文件` | `@` | 触发文件补全 |
| `^V 粘贴` | 读剪贴板 | 粘贴文本 |

> 键位取自 OpenCode 2.x 官方 keybinds 文档（`leader` 仍为 `ctrl+x`）。上述 `^P`/`^X m`/`^X l`/`Shift+Tab` 已在 2.4.4 的 TUI 里实测触发对应面板。长按任意宏按钮可改标签与发送内容，支持 `\x18`、`\e`、`\r`、`\n` 转义；`＋` 可新增，菜单里可恢复默认。

### 3.2 屏幕键条（第一行：终端基础键）

`Esc` `Tab` `Ctrl` `Alt` `←` `↑` `↓` `→` `Home` `End` `PgUp` `PgDn` `/` `|` `-` `~` `\` `^C` `⏎` `中文输入`

- **Ctrl / Alt**：弹出 6 列组合键面板，点 `^C` 就是 `0x03`，点 `^X` 就是 `0x18`。手机上没有的组合键由此补齐。
- **中文输入**：弹出系统输入框，整段文字（含中文）一次性送入终端，绕过 WebView 输入法的兼容问题。

### 3.3 外接物理键盘

| 按键 | 行为 |
|---|---|
| `Alt+1` … `Alt+9` | 触发第 N 个宏按钮 |
| `Ctrl+字母` | 直接透传为控制字符（`Ctrl+C` → `0x03`） |
| `Ctrl+Shift+C` | 复制终端选区 |
| `Ctrl+Shift+V` | 粘贴 |
| 其余组合 | 交给 xterm，`Alt+键` 按 Meta 发送 `ESC+键` |

---

### 3.4 平板与容器之间传文件

双向互传：平板 → 容器导入文件，容器 → 平板导出文件**和整个项目文件夹**。不需要数据线、不需要 Wi-Fi、不需要存储权限。

| 操作 | 效果 |
|---|---|
| 点顶部 `⇄` | 弹出「导入 / 导出」菜单 |
| 导入 | 系统文件选择器，可多选；复制到容器内 `/sdcard/` |
| 导出 | 先列出**自动识别的项目**，也可浏览 `/sdcard`、`/root` 导出单文件或整个文件夹 |
| 长按 `⇄` | 跳过菜单，直接进入导出 |

**导出 AI 写完的项目**（1.5 改进）：

- 点 `⇄` → 导出，第一项就是「📦 最近的项目与文件夹」：扫描 `/root`、`/sdcard`、当前标签的 `/tmp` 三层。**只要目录里有文件就会列出来**，不要求 `.git`、`package.json` 之类的标记——AI 随手建个 `main.py` 的样例也能看到；带标记的会额外注明类型。
- 点项目 → 「⬇ 打包为 ZIP」，选平板上保存的位置即可。边打包边写入目标文件，不占额外临时空间；`.git` 一并打包，提交历史不丢。
- 自动跳过 `node_modules`、`.git`、`.cache`、`.local`、`venv`、`target`、`build` 等目录，不会被依赖树淹没；嵌套的子包（monorepo）也会被单独识别。
- 实在找不到：用「🕒 最近修改的文件」，它按修改时间列出全容器最新的 25 个文件（含所在目录），可以直接导出单文件或跳到他所在文件夹。
- 想自己翻目录也行：选「浏览 /root」逐层进入，任意文件夹都能「打包整个文件夹」。
- ZIP 内以文件夹名作顶层目录，解压后就是完整结构；打包时跳过符号链接与设备文件，空目录会保留；进度实时显示文件数与体积，点击屏幕可取消。
- 单个文件仍可直接导出，适合只取一个日志或产物。

- 走的是 Android 的存储访问框架（SAF），App 只拿到你选中目标位置的写入授权，不会申请「访问所有文件」权限。
- 导入完成会显示文件名与大小；同名文件自动改名为 `名字 (1).扩展名`，不会覆盖。
- 容器内直接 `ls /sdcard`、`cat /sdcard/xxx`；在 opencode 里引用用绝对路径 `/sdcard/文件名`。

### 3.5 多标签页

顶部标题栏下面是一排标签，每个标签是**独立进程**：各自的 `wtermd → proot → sh`，互不干扰。

| 操作 | 效果 |
|---|---|
| 点 `＋` | 新建标签页（最多 6 个） |
| 点标签 | 切换，后台标签继续运行、继续收输出 |
| 长按标签 | 重命名 / 关闭 / 新建 |
| 菜单 ⋮ | 新建 / 重命名 / 关闭当前标签 |

- **共享**：`/root`（代码、opencode 登录态、会话记录）和 `/sdcard`（平板传来的文件）所有标签共用，切过去就能接着干。
- **隔离**：`/tmp` 每标签一份，bun 运行时缓存、临时文件不会互相踩。
- **物理键盘**：`Ctrl+Tab` / `Ctrl+Shift+Tab` 左右切标签。
- 每个标签可以单独退出、单独重启；某个标签里 `exit` 不影响其他标签。

典型用法：标签 1 跑 `opencode` 做重构，标签 2 跑 `pnpm dev` 看日志，标签 3 用 `git` 提交。

> 内存：每个标签是一个 proot + shell，跑 opencode 时约多占 100–200 MB。6 个标签在 8 GB 平板上没问题，4 GB 机型建议不超过 3 个。

### 3.6 配置中心（API Key / AGENTS.md / Agent）

菜单 `⋮` → **⚙ 配置中心**，不用进终端敲命令，直接改文件。所有写入都落在 App 私有目录，通过 proot 的 `/root` 绑定即时对容器生效。

| 入口 | 作用 | 写入位置 |
|---|---|---|
| 🔑 API Key | 为 Anthropic / OpenAI / Google / OpenRouter / DeepSeek / xAI / Groq 填 Key，可更换、删除；也可添加任意 OpenAI 兼容服务（baseURL + 模型） | `providers.<id>.settings.apiKey` |
| 🤖 默认模型 | 设置 `provider/model`，留空则清除 | `model` |
| 📝 全局 AGENTS.md | 对所有项目生效的规则 | `~/.config/opencode/AGENTS.md` |
| 📝 项目 AGENTS.md | 只对选中项目生效，自动列出识别到的项目 | `<项目>/AGENTS.md` |
| 🧩 自定义 Agent | 新建 / 编辑 / 删除 `agents/*.md`（带 frontmatter 模板） | `~/.config/opencode/agents/` |
| 🧾 原始 opencode.json | 直接编辑文本，保存前校验 JSON；JSONC 允许保存但会提示 | `~/.config/opencode/opencode.json` |

- 首次填 Key 后如果 `model` 为空，会弹窗问要不要写入推荐模型（不会静默改）。推荐值只是示例、会预填进输入框，**可改成你引擎实际支持的 `provider/model` 或留空跳过**——不同引擎版本的模型目录不同，硬写一个不存在的 ID 会让启动报 model not found。
- 修改后需要**重启 opencode**（退出 TUI 重新运行，或关掉标签页新建）。
- 保存是原子的（先写 `.tmp` 再改名），中途断电不会留下半截配置。
- 遇到用户手写的 JSONC（带 `//` 注释）时，结构化编辑会拒绝执行并提示改用「原始 opencode.json」，不会覆盖或丢失注释以外的字段。
- Key 以明文保存在 App 私有目录（其他应用无法读取，但 root 设备可读）。

> **1.6.2 修复**：此前版本启动 wtermd 时漏传 `-home`，宿主 `home/` 并未真正挂载到容器 `/root`，导致配置中心写入的文件容器内读不到、导出的 `/root` 也扫错了目录。1.6.2 已补上 `-home` 挂载；升级后首次启动会把旧版遗留在 `rootfs/root` 下的会话、登录凭据、项目**无覆盖合并**进 `home/`（已有新文件优先保留），不会丢数据。

### 3.7 后台运行

切到别的应用、锁屏，或者把平板放在一边跑长任务，AI 会继续写代码 —— 不会因为界面不可见被系统冻结。

实现方式：`wtermd / proot / opencode` 都是本应用进程的子进程，所以切后台时启动一个**前台服务**（`OcKeepAliveService`）把进程钉住，并按需持有一个 `PARTIAL_WAKE_LOCK` 防止 CPU 休眠。

| 项 | 说明 |
|---|---|
| 触发 | 界面不可见（Home / 切换应用 / 锁屏）且至少有一个会话在跑 |
| 通知 | 常驻「OpenCode 正在后台运行 · N 个会话运行中」，点通知回到 App，点「停止全部」一次性结束所有标签 |
| 唤醒锁 | 默认开启；「后台运行设置」里可关（关掉后长任务在深度休眠时可能变慢） |
| 输出 | 后台期间不再往 WebView 刷，先缓存在内存（每会话上限 4 MB），回到 App 时补齐；超出上限会丢弃较早内容并插入一行提示 |
| 设置入口 | 菜单 `⋮` → **📌 后台运行设置**，可开关保活、开关唤醒锁、跳转系统「电池优化」 |

> **国产 ROM 注意**：小米 / 华为 / OPPO / vivo 等系统还会额外限制后台。请在系统设置里允许本应用「后台运行 / 自启动」，并在「电池优化」里设为**不优化**（设置面板里有直达按钮），否则仍可能被清掉。
>
> 从最近任务里划掉本应用会主动结束所有会话（避免下次打开出现重复进程）；想让它一直跑，请**不要划掉任务卡片**，直接从通知返回即可。

## 四、架构

```
┌───────────────────────────────────────────────────┐
│ MainActivity (Java)                               │
│  ├─ 标签栏 / 键条 / 宏面板                         │
│  └─ WebView + xterm.js × N（各自独立 terminal）    │
│         ▲ evaluateJavascript(id, …) │ JS Bridge    │
│         └───────────────────────────┘              │
│            │ 每标签一条 stdin/stdout (NDJSON)       │
│    ┌───────┼────────┬─────────┐                    │
│    ▼       ▼        ▼         ▼                    │
│  wtermd  wtermd   wtermd   wtermd   （各分配 pty） │
│    │       │        │         │                    │
│    ▼       ▼        ▼         ▼                    │
│  proot   proot    proot    proot                   │
│    │       │        │         │                    │
│    ▼       ▼        ▼         ▼                    │
│  Alpine rootfs（共享）  /root、/sdcard 共享          │
│  /tmp 每标签独立                                    │
└───────────────────────────────────────────────────┘
```

设计要点：

- **不用端口、不用 localhost**：wtermd 与 App 通过管道传 NDJSON（`{"t":"in","d":"base64"}` / `{"t":"out",...}`），避免 WebSocket、明文 HTTP 与端口冲突。
- **wtermd 是纯 Go 静态二进制**：直接 `ioctl` 操作 `/dev/ptmx`、`/dev/pts/N`，无 CGO、无 NDK 依赖。
- **proot 而非 chroot**：不需要 root；`-0` 伪造 root 身份，`--link2symlink` 让 `apk` 正常安装。
- **targetSdk = 28**：Android 10+ 禁止 `execve()` 应用数据目录下的文件（W^X），targetSdk ≤ 28 才放行。这是 Termux 长期采用的路线。
- **rootfs 预置**：`ripgrep`、CA 证书、`libstdc++`、`libgcc_s`（OpenCode 的 musl 二进制仍然依赖这两个 C++ 运行库，缺了会直接报 `libstdc++.so.6 not found`）。

磁盘布局（`/data/data/com.Nyxwaldx.opencode/files/`）：

```
bin/       proot, proot-loader, libtalloc.so.2,
           libandroid-shmem.so, wtermd, opencode(245MB)
rootfs/    Alpine 3.20 aarch64（可直接改，持久）
share/     绑定到容器内 /sdcard（平板导入的文件）
home/      绑定到容器内 /root（所有标签共享）
tmp/s1/    每个标签一份：proot/ = PROOT_TMP_DIR，guest/ = 绑定到 /tmp
```

---

## 五、从源码构建

### 方式 A：Android Studio

用 Android Studio（Koala 及以上）打开本目录，等待 Gradle 同步后 Build APK。工程已配置 `namespace`、`minSdk 24`、`targetSdk 28`、`noCompress 'gz','so','tar'`。

### 方式 B：命令行（无需 Gradle，本 APK 即由此产出）

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk   # 需 build-tools;34.0.0 + platforms;android-34
bash tools/fetch_engine.sh 2.4.4               # 从 GitHub Releases 下载引擎（约 123 MB）
bash tools/build_apk.sh
# 产物：./OpenCodeContainer-1.7.3.apk
```

> 源码压缩包里**不含** 123 MB 的 `opencode.gz`（超资料库上传上限，也没必要重复存）。首次构建前跑一次 `fetch_engine.sh` 即可；换版本就传版本号。

脚本流程：`aapt2 compile` → `aapt2 link`（打包 assets）→ `javac` → `d8` → 塞入 `classes.dex` → `zipalign` → `apksigner`。

> 签名密钥默认在 `keystore/oc-release.jks`（已列入 `.gitignore`）。**请务必备份**：一旦丢失，新版本只能用新密钥签名，已安装的旧版本将无法覆盖升级，必须卸载重装。

### 升级容器内的 OpenCode

**方式一（推荐）：App 内升级**

菜单 `⋮` → **检查 OpenCode 更新…** → 查询 GitHub Releases 最新 tag → 确认后由 App 用系统 HTTPS 下载约 123 MB 的 `opencode-linux-arm64-musl.tar.gz`、解压并原地替换，终端自动重启。

这条路径不依赖容器内的 `curl`/`ssl_client`，因此不受 Alpine busybox 的 TLS 限制。

**方式二：容器内脚本**

```sh
oc-update            # 查询 GitHub Releases，比较版本，下载并替换
```

需要容器内可用 `curl`（先跑一次 `oc-setup`）。容器里的 `/opt/oc/bin` 绑定到 App 私有的 `bin/` 目录，所以脚本替换的是真正的持久化二进制，重启不丢。

**方式三：替换内置包**

换掉 `app/src/main/assets/opencode.gz` 后重新构建 APK。

---

## 六、已知限制

| 项 | 说明 |
|---|---|
| CPU 架构 | 仅 arm64-v8a。x86_64/armv7 需替换 proot、wtermd、opencode 三份二进制 |
| 首次启动 | 需解压 245 MB，约 1–2 分钟；此后秒开 |
| targetSdk 28 | 部分新系统会提示"为旧版 Android 构建"，属预期 |
| proot 兼容性 | 少数 Android 14/15 机型对 ptrace 有额外限制，若无法启动请用"诊断信息"排查 |
| 卷屏 | 全屏 TUI 里想回看历史，直接单指上下滑动即可（纵滑自动转成滚轮事件）；也可用 `PgUp`/`PgDn` 按钮 |
| 多标签 | 最多 6 个；每个标签一个 proot 进程，跑 opencode 时约多占 100–200 MB |
| 并发 opencode | 多个标签同时跑 opencode 时共用同一份会话数据库（WAL 模式）。已实测可同时启动，但同一会话内不要双开修改 |
| 升级 | 需联网；升级时容器会先停止，正在运行的任务会中断 |
| 后台运行 | 切后台/锁屏后由前台服务保活，通知栏常驻；国产 ROM 需额外允许「后台运行 / 自启动」，否则仍可能被清掉。从最近任务划掉应用会结束会话 |
| 后台服务 | 2.x 默认启动本地后台服务（`opencode service`）。proot 下若报 `exited with code 127`，改用 `opencode --standalone` |
| 文件体积 | 导入/导出是流式复制，不占内存；但数 GB 的文件会耗时较久，建议单次不超过 2 GB |
| 导入目录 | 只落在 `/sdcard/` 一层，不保留平板上选中的子目录结构 |
| 虚拟化/分身 | **不支持** VirtualPlay、双开助手、平行空间这类应用级虚拟化环境：它们会重定向应用数据目录，并禁止或阻塞执行其中的 `proot` / `wtermd`，表现为一直停在「准备容器」或终端页面空白。1.7.3 起页面资源改为内联加载，绕开了 file:// 资产访问；但若环境禁止执行本地程序，仍需安装到系统本体；需要虚拟机请用能提供完整 Android 系统的方案（如 VMOS） |

### 排查

- App 内 **菜单 → 诊断信息**：显示数据目录、UID、虚拟化特征、proot 能否执行、rootfs 与 opencode 状态，可一键复制。
- 启动失败时会弹出详情，含系统返回的原始错误；「准备容器」超过 30 秒无进展会自动提示。
- `adb logcat -s OCContainer OCMain OCWeb`

---

## 七、说明

- 本 App 不含 root 提权，不改系统分区；proot 是**用户态路径重定向**，不是安全沙箱，容器内程序仍以 App 的 uid 运行。
- API Key 等凭据保存在容器内 `/root/.local/share/opencode/`，随 App 数据一同清除（菜单「重置容器」会删除全部数据）。
- 重置分三档，按需选择：**清空 /root**（秒级，保留系统与已装软件）、**重装系统**（保留 245 MB 的 OpenCode 引擎）、**彻底重装**（连引擎一起重解）；删除阶段会显示实时项数，不会看起来像卡死。
- APK 使用自签名调试证书，仅适合自用/内部分发；上架应用商店需替换签名并满足各商店的 targetSdk 要求。
