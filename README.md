# 极载 ZEEload · Android(root) 版

把 [lsyhsxn/ZEELoad](https://github.com/lsyhsxn/ZEELoad) 的「透明劫持 + eMudhra 解密 + 注入假更新 + 流式替换 APK」整套流程搬到一台已 root 的安卓平板（当前目标设备：联想拯救者 Y700 `TB-9707F`，Android 13 / arm64，Magisk Delta 27001）。

## 下载

- **App**：本仓库 [Releases](https://github.com/djzhao627/ZEEload-Android/releases) 提供 `zeeload-app.apk`（当前 v1.4，debug 签名，minSdk 26 / targetSdk 34）。
- **引擎包**：Release [engine-1.4](https://github.com/djzhao627/ZEEload-Android/releases/tag/engine-1.4) 提供 `zeeload-engine-arm64.tar.gz`（约 76 MB，解压后约 260 MB：Ubuntu 24.04 chroot + Python 3.12 + mitmproxy 12.3.2 + addon + 主控脚本）。
- **源码**：本仓库包含主控脚本 `bin/zeeload`、addon `addon/zeekr_log.py`（侧载注入）、`addon/capture_log.py`（抓包）与 App 源码 `app/`。
- **第三方工具（转载）**：Release [cabin-1.4.6](https://github.com/djzhao627/ZEEload-Android/releases/tag/cabin-1.4.6) 提供别人开发的「极装助手-Cabin」`jizhuang-zhushou-Cabin-1.4.6.apk`（包名 `com.jizhuang.cabin`，v1.4.6，SHA-256 `e63b12ff…`）；**不是本项目代码，未做审计**，仅方便下载。
- **首次使用**：装好 App 后点标题栏「环境」→「在线下载并部署」（或把引擎包拷到平板后「从本地导入」），App 会用 root 把引擎解压到 `/data/local/zeeload` 并自动检测；前提是设备已 root 且为 arm64（见下方「环境检测与一键部署」）。

## 平板上的实际部署

| 位置 | 内容 |
|---|---|
| `/data/local/zeeload/rootfs` | Ubuntu 24.04 arm64（chroot，glibc 2.39），已装 Python 3.12.3 |
| `…/rootfs/opt/zeeload/venv` | mitmproxy **12.3.2**（`--emudhra` 从 12.3 起提供）+ mitmproxy-rs 0.12.16（aarch64） |
| `…/rootfs/opt/zeeload/addon/zeekr_log.py` | 上游 addon + 本地补丁（注入 / 替换 / 记录；1.2 加会话版本号递增与文件缓存 mtime 校验） |
| `…/rootfs/opt/zeeload/addon/capture_log.py` | 抓包 addon（记录全部请求/响应到 `requests.jsonl` + `bodies/`，支持暂停与 WebSocket） |
| `…/rootfs/opt/zeeload/mitm-config` | mitmproxy confdir |
| `…/rootfs/opt/zeeload/out/<时间戳>/` | 每次侧载会话的 `mitm.log`、`requests.jsonl`、`downloads/` |
| `…/rootfs/opt/zeeload/capture/<时间戳>/` | 每次抓包会话的 `requests.jsonl`、`bodies/`、`ws.jsonl`、`mitm.log`（停止后保留，供查看/导出） |
| `/sdcard/zeeload/capture-export/` | App「导出抓包」生成的 zip（含 `capture.har`） |
| `/data/local/zeeload/bin/zeeload` | 主控脚本（root）：检测热点接口、起 mitmproxy、加/删 iptables、归档日志 |
| `/sdcard/zeeload/logs/<时间戳>/` | 每次 `stop` 后归档的日志副本（Termux 可直接读） |
| `$PREFIX/bin/zeeload`（Termux） | 可选入口包装：`exec su -c "/data/local/zeeload/bin/zeeload …"`（现在不需要 Termux，用 App 即可） |
| `com.zeeload.app`（平板桌面「极载 ZEEload」） | 图形前端 App：侧载主页（选 APK、启动/停止、实时日志、使用说明、导出日志）+ 独立「抓包」页；通过常驻 root shell 驱动上面这套脚本 |

> **Magisk 注意**：这台平板启用了 Magisk Delta 的 **SuList 白名单模式**，不在名单里的应用既不会弹授权框、也看不到 `su`。
> 已经把 `com.zeeload.app` 加进 SuList（并写入 `policies` uid 10248 = 允许），所以 App 拿到 root 不需要弹窗。
> 如果以后卸载重装 App 后提示「未获得 root 权限」，去 Magisk → 超级用户，把「极载 ZEEload」的开关打开即可（必要时重启一次）。

## 与电脑版的对应关系

| 环节 | macOS | Windows | 本实现（Android） |
|---|---|---|---|
| 让车机走本机 | 互联网共享（bridge） | 移动热点 + ICS | 平板「个人热点」(wlan1) + Wi-Fi 上游 (wlan0)，系统自带 tethering 转发 |
| 443 劫持 | `pf rdr` | WinDivert 改目的地址 + SNI 分流器 | `iptables -t nat -I PREROUTING -i wlan1 -p tcp --dport 443 -j REDIRECT --to-ports 18080` |
| 透明代理 | mitmproxy `--mode transparent` | regular + CONNECT shim | mitmproxy `--mode transparent`（Linux `SO_ORIGINAL_DST`） |
| 证书链 | `--emudhra` | `emudhra=true` | `--emudhra` |
| 注入/替换 | `addons/zeekr_log.py` | 同左 | 同左 + 两处补丁：会话版本号单调递增、替换 APK 缓存按 `(mtime,size)` 校验 |
| QUIC | — | 丢 UDP 443 | `iptables -I FORWARD -i wlan1 -p udp --dport 443 -j REJECT` |
| 清理 | `pfctl -F` | 关句柄 | `zeeload stop` 精确 `-D` 规则 + 杀 mitmproxy |

## 用法（App，推荐：不需要 Termux）

0. 首次使用：点标题栏「环境」，确认检测通过；若提示引擎缺失，点「在线下载并部署」或「从本地导入引擎包」。
1. 在平板设置里打开「个人热点」，保持 Wi-Fi 连着能上网的路由器（Y700 支持 Wi-Fi 上网 + 热点并发：wlan0 上行、wlan1 热点）。
2. 点桌面图标「极载 ZEEload」：
   - 点「选择 APK 文件」，在系统文件选择器里选目标 `.apk`（App 会复制到私有目录并显示大小、SHA-256）；
   - 「注入包名」留空 = `ALL`；「车机 IP」留空 = 劫持热点内全部设备，热点上还有别的设备时建议填车机 IP；
   - 「仅解密极氪域名」默认勾选（对应 `--only-zeekr`，车机其他 App 不受影响）；
   - 点「启动劫持」，状态变绿「劫持进行中」后，日志会实时滚动 mitmproxy 输出，提示栏会自动告诉你下一步。
3. 车机连上平板热点 `Y700`，打开应用商店 → 点开任意应用详情页；
4. 等日志出现 `[inject-update] … 注入新版本` → 提示变「假更新已注入：去车机应用详情页点更新/安装」；
5. 点更新后日志出现 `[replace-apk] … 替换下载`，进度走完即安装完成；
6. 点「停止并恢复」，卸载 iptables 规则、停 mitmproxy、归档日志到 `/sdcard/zeeload/logs/<时间戳>/`。
   换 APK：运行中直接点「选择 APK 文件」即可，App 会自动停掉旧会话并用新 APK 重启劫持；
   等状态重新变绿后，**回车机重新进入应用商店详情页刷新一次**（旧详情页/旧详情缓存里还是旧哈希），再点「更新 / 安装」。
7. 「诊断信息」按钮 = `zeeload diag` 输出（设备/网络/组件/规则/会话尾部日志）。
8. 标题栏「使用说明」按钮：App 内置的分步指导（能做什么 / 准备 / 操作步骤 / 日志关键字 / 常见问题 / 怎么反馈日志）。

App 卸载或杀掉不影响已启动的后台会话；重新打开 App 会读取 state 文件显示「劫持进行中」，仍可点停止。

### 环境检测与一键部署（App 1.4+，标题栏「环境」）

新设备 / 重装后不用手工拷 260 MB 的 chroot，在 App 里就能完成准备：

- **入口**：主页标题栏「环境」→ 环境检测页。未部署引擎时主页状态会直接提示「运行环境未就绪：点标题栏「环境」检测并一键部署引擎」。
- **检测项（12 项）**：root 权限（`su` 是否可用、uid=0）、CPU 架构（aarch64）、系统版本（≥ Android 8）、引擎文件（chroot 与 `mitmdump` 是否存在）、mitmproxy 版本（需 12.3+ 才支持 `--emudhra`）、两个 addon 是否就绪、iptables nat 表（能否做 443 透明重定向）、热点接口（未开启为 WARN，不影响检测）、上游网络、`/data` 剩余空间（部署需 ≥300 MB）、当前会话状态、引擎脚本版本。
  每项给出 `OK / 警告 / 失败` 与原因，底部有「不合格时怎么办」的逐项处理指引；右上角「重新检测」。
- **一键部署**（引擎文件失败时出现「部署引擎」卡片）：
  - **在线下载并部署**：从 GitHub Releases（`engine-1.4`）下载 `zeeload-engine-arm64.tar.gz` 到 App 缓存（约 76 MB，显示进度），校验后 root 解压到 `/data/local/zeeload`，随后自动同步 APK 内置的 addon/脚本并重新检测；
  - **从本地导入引擎包**：平板不能直连 GitHub 时，在电脑下载 `zeeload-engine-arm64.tar.gz` 拷到平板，用系统文件选择器选中即可，同样自动解压并部署；
  - 部署要求设备已 root、arm64、`/data` 剩余 ≥300 MB；解压后缓存自动清理。
- **命令行等价**：`zeeload envcheck`（有 FAIL 时退出码 1，便于脚本判断）。

> 安全说明：引擎运行 chroot 时，`/dev` 不再 bind 真实 `/dev`，而是独立的 64 KB tmpfs + 只绑定 `null/zero/full/random/urandom/tty` 六个节点；会话停止时自动卸载 chroot 的 `proc/sys/dev`。即使对 `rootfs` 执行 `rm -rf` 也不会波及平板的 `/dev`。

### 出问题怎么反馈日志（App 1.1+）

- 点「导出日志」（运行日志标题栏，或「使用说明」弹窗左下角），或者命令行 `zeeload export`。
- 自动打包到 `/sdcard/zeeload/export/zeeload-logs-<时间>.zip`，内容包括：
  `diag.txt`（设备/网络/热点/iptables/会话）、`meta.txt`（state、App 选项、脚本与 addon 的 SHA-256）、
  `current-mitm.log`（运行中会话的完整日志）、`logs/<时间戳>/`（最近 6 次归档日志）、
  `logcat.txt`（过滤后的系统日志）、`engine/`（当前脚本与 addon）。
- 弹窗里可直接点「分享」，通过系统分享面板把 zip 发给微信 / QQ / 邮件等；
  也可在 文件管理 → 内部存储 → zeeload → export 里手动取。
- 把 zip 发回给 buddy（WorkBuddy 对话里直接上传），并说明车机型号/系统版本、卡在哪一步、日志最后几行。

### 抓包模式（App 1.3+，标题栏「抓包」）

独立于侧载劫持的「抓包模式」：不修改任何流量，只记录经过热点代理的全部 HTTP(S) 请求与响应。

- **入口**：主页标题栏「抓包」→ 抓包页。
- **操作**：`开始抓包` / `暂停`（记录暂停，但代理与网络不中断，车机无感）/ `继续` / `停止`；
  下方列表实时刷新，点任意一条打开**请求详情**（URL、状态、耗时、来源 IP、请求头/响应头、请求体与响应体文本预览，可复制）；
  筛选框支持 `域名 / 路径 / 方法 / 状态码`，空格分隔多个关键词为「同时满足」。
- **抓什么**：热点内设备的 TCP 443（HTTPS，`--emudhra` 全量解密所有域名）与 TCP 80（明文 HTTP，可在页面取消勾选）；
  每条记录保存请求/响应头、状态、耗时、客户端 IP，以及请求/响应正文（每个最多 2MB，超出截断并标 `truncated`）；
  另记录 WebSocket 消息到 `ws.jsonl`（文本保留前 2KB 预览）。
- **抓不到什么**：UDP/QUIC（抓包模式默认 REJECT UDP/443，逼 App 回退 TCP；`--keep-quic` 可关）、
  证书固定（pinning）的 App（日志会显示 TLS handshake failed）、非 443/80 端口的 TCP、DNS 查询本身；
  只记录经过该热点的流量，车机切走流量（自带 4G 等）抓不到。
- **存储**：实时写入 `/data/local/zeeload/rootfs/opt/zeeload/capture/<时间戳>/`（`requests.jsonl` + `bodies/`）；
  停止后保留，页面会显示上次会话并可从历史记录再次导出。
- **导出**：`导出抓包（zip / HAR）` 或历史记录里点一项，生成 `/sdcard/zeeload/capture-export/zeeload-capture-<时间戳>.zip`，
  内含 `capture.har`（标准 HAR 1.2，可拖进电脑 Chrome DevTools → Network 导入）、`capture.jsonl`、`bodies/`、`ws.jsonl`、
  `meta.txt`、`README.txt`、引擎脚本快照；弹窗可直接「分享」。
- **互斥**：抓包与侧载劫持都要接管热点 443，不能同时运行——抓包进行中回主页点「启动劫持」会自动停掉抓包；
  劫持进行中在抓包页点「开始抓包」会提示先停止并恢复。
- **隐私**：抓包数据可能包含登录令牌、Cookie、个人信息，分享前请确认对象并自行脱敏。

命令行等价用法：

```bash
zeeload capture start [--client 192.168.198.177] [--no-http] [--body-limit 2048]  # 开始抓包
zeeload capture pause / resume                     # 暂停 / 继续记录
zeeload capture status                             # 状态、规则、已抓条数与大小
zeeload capture log 80                             # 抓包代理日志（mitmproxy 输出）
zeeload capture list                               # 历史抓包会话
zeeload capture body <stamp> bodies/000001-response.bin 4096   # 读取正文（base64，App 详情页用）
zeeload capture export [stamp]                     # 导出 zip（含 HAR）
zeeload capture stop                               # 停止并恢复网络（数据保留）
```

### 备用：命令行 / Termux（可选）

```bash
zeeload start /sdcard/Download/xxx.apk        # 后台启动
zeeload log -f                                # 跟随日志
zeeload stop                                  # 停止并恢复网络
zeeload status / diag                         # 状态 / 一键诊断
zeeload envcheck                              # 环境检测（12 项，FAIL 时退出码 1）
zeeload export                                # 收集诊断+日志打成 zip 到 /sdcard/zeeload/export/
```

可选参数：`--pkg <已安装包名>`（只伪装某个应用有新版本，默认 ALL）、`--client <车机IP>`（只劫持该 IP，热点上还有别的设备时建议加）、`--only-zeekr`（只解密 `*.zeekrlife.com`）、`--keep-quic`、`--port`、`--iface`、`--save-flows`。`zeeload run <apk>` 为前台模式，Ctrl-C 自动清理。

车机侧操作不变：

1. 车机连上平板热点 `Y700`；
2. 打开应用商店 → 点开任意一个应用的详情页（触发实时 `app/detail` 元数据）；
3. 日志出现 `[inject-update] … 已武装` 后，点「更新 / 安装」；
4. 日志出现 `[replace-apk] 以 current.apk 替换下载`，进度走完即安装完成。

## 已验证

- chroot 内 `mitmdump --version` → 12.3.2 / Python 3.12.3 / Linux aarch64。
- `--emudhra` 签出的叶子证书签发者为 `CN=EM OV TLS CA - G3C,O=eMudhra Inc,C=US`。
- 用 `veth + netns` 在平板内搭了模拟车机客户端（`192.168.250.2`），完整跑通：
  - `PREROUTING REDIRECT` 命中（计数器 +1）→ mitmproxy 透明模式收到连接并读出了原始目的地址；
  - 上游经 wlan0 → 路由器（DNS 返回 fake-IP，透明代理解析 SNI）成功访问 `https://snc-api-gw.zeekrlife.com/`，拿到真实 API Gateway 的 404 JSON；
  - 不信任证书的客户端（curl）如实报 `unknown ca`，说明链是 eMudhra 签发而非自签。
- 真实热点接口 `wlan1 (192.168.198.49)`、上游 `wlan0 (192.168.31.171)` 上做过加规则 / 启停 / 清理回归，`stop` 后 `PREROUTING`、`FORWARD`、进程全部恢复原状。
- 抓包模式（1.3）：
  - addon 本地源站实测：UTF-8/gzip 小响应正确存解码后正文；chunked 响应完整保存；3MB 响应流式截断到 2MB 并标 `truncated`；gzip 压缩的 2.8MB 响应保存解压后前 2MB；`PAUSED` 文件存在时流量正常 200 但不再记录，移除后恢复记录。
  - 平板 `veth + netns` 模拟车机（`192.168.250.2`）走 `zeeload capture start` 全链路：HTTPS（eMudhra 解密）与 HTTP 80 均被抓到，`requests.jsonl` 含来源 IP、状态、耗时、正文；`capture pause/resume/stop` 正常；`capture export` 生成 zip，`capture.har` 通过 JSON 解析校验（3 条成功记录，正文可读）。
  - 互斥回归：抓包中执行 `zeeload start` 自动停抓包并成功起劫持；劫持中 `capture start` 明确报错；两者 `stop` 后无残留规则/进程。
  - App 1.3 在平板上：主页「抓包」入口 → 抓包页；开始/暂停/继续/停止、实时列表、筛选（ERR 命中 1 条）、请求详情（头+正文预览）、导出分享、历史记录、代理日志全部实测通过；测试数据已清理。
- 环境检测与一键部署（1.4）：
  - `zeeload envcheck` 正常环境输出「通过 11 项 · 警告 1 项 · 失败 0 项」（热点未开时 WARN）；删除 `/data/local/zeeload` 后输出「通过 9 · 警告 1 · 失败 1」（引擎文件缺失），退出码 1。
  - 引擎包在平板上解压到全新目录后 `mitmdump --version` 可运行；随后由 App 的「从本地导入引擎包」完整部署：解压 → 自动同步脚本/addon → 重新检测全绿 → 抓包启停正常。
  - App 1.4「在线下载并部署」实测：平板直连 GitHub 下载 76 MB 引擎包 → 自动解压到 `/data/local/zeeload`（257 MB）→ 环境页「环境就绪 · 通过 11 · 警告 1（热点未开）」。
  - 全新引擎回归：`capture start`（wlan0 模拟）→ `rootfs/dev` 为 tmpfs（仅 null/zero/full/random/urandom/tty）且 `/dev` 仍 300 项；`capture stop` 后无残留挂载/规则；`start` 侧载劫持可正常起 18080，互斥提示正常，`stop` 后清理干净。

## App 构建

源码在 `app/`（纯 Android SDK 构建，无 Gradle/AndroidX 依赖）：

```bash
./build_app.sh          # 产物：zeeload-app.apk（debug 签名，minSdk 26 / targetSdk 34）
adb install -r zeeload-app.apk
```

App 通过常驻 root shell 调 `/data/local/zeeload/bin/zeeload`，自身不包含引擎；引擎仍在 `/data/local/zeeload`。
已验证：安装 → 选 APK → 读取校验 → 启动（规则/进程/日志实时显示）→ 状态提示随日志变化 → 停止（规则/端口清理、日志归档）全流程通过。

1.4 版新增「环境」页与引擎一键部署（侧载 / 抓包流程不变）：
- 引擎 `bin/zeeload` 新增 `envcheck` 子命令（12 项检测，输出 `[OK]/[WARN]/[FAIL]` 与小结，FAIL 退出码 1）；`cmd_start` / `cap_start` 的 chroot 挂载改为安全方式：`rootfs/dev` 用独立 tmpfs + 仅绑定 `null/zero/full/random/urandom/tty`，不再 bind 真实 `/dev`；会话停止时调用 `cleanup_mounts` 卸载 `proc/sys/dev`。
- 新 `EngineEnv`（检测解析 / assets 释放 / 在线下载 / 本地导入 / root 解压部署 / 空间检查）与 `EnvActivity`（状态卡、部署卡、12 项清单、不合格处理指引、重新检测）；`AndroidManifest` 增加 `INTERNET` 权限与 `.EnvActivity`。
- `MainActivity` 标题栏加「环境」；主页与抓包页在环境未就绪时提示并可直接跳到环境页。
- 引擎包 `zeeload-engine-arm64.tar.gz`（76 MB）发布在 Release `engine-1.4`，App 内 `EngineEnv.ENGINE_URL` 指向该资源。

1.3 版新增「抓包」页面（侧载流程保持不变）：
- 引擎 `bin/zeeload` 新增 `capture start/stop/pause/resume/status/log/list/body/export`：独立端口 18081、独立 state（`run/capture.state`）、独立数据目录（`opt/zeeload/capture/<stamp>`）；热点 TCP/443+80 REDIRECT、UDP/443 REJECT；`export` 打包 `capture.har + capture.jsonl + bodies/ + ws.jsonl + meta/README` 到 `/sdcard/zeeload/capture-export/`。
- 新 addon `addon/capture_log.py`（不改 `zeekr_log.py`）：记录全部 HTTP(S) 请求/响应头与正文（每正文上限 2MB，大响应/未知长度响应流式截取前缀；小响应读解码后内容）、错误请求（`error` 字段）、WebSocket 消息；`PAUSED` 文件控制暂停记录（代理不停）。
- App：主页标题栏加「抓包」→ 新 `CaptureActivity`：状态/开始/暂停继续/停止、车机 IP/HTTP 开关、实时列表（每 1.2s 增量 tail requests.jsonl）、客户端筛选、详情弹窗（正文经 `capture body` base64 读取，二进制提示）、导出并分享（`LogProvider` 增加 `capture.zip` 路径与真实文件名）、历史会话、代理日志。
- 升级方式：`capture_log.py` 与 `bin/zeeload` 也打进 APK assets，抓包页启动时会按 sha 比对自动同步到平板，装上新 APK 即可，不需要手工拷贝。
- 兼容：现有侧载 `start/stop/status/log/diag/export` 与 `zeekr_log.py` 均未改动逻辑；仅劫持 `start` 增加「若抓包会话在运行则先停掉」的互斥处理。

1.2 版修复「启动劫持后再换 APK 装不上」：
- App：运行中换 APK 后自动 `stop` 旧会话并用新 APK 重新 `start`（旧会话的哈希/版本号/APK 副本都是启动时写死的，不重启不会生效）；使用说明里补充换 APK 与刷新详情页提示。
- addon：`apkVersion` 由按 sha 哈希派生改为**每次会话从持久计数器取递增值**（`.inject_version`，基准 2100000000），换 APK 重启后版本号一定比上次大，避免商店判「已是最新」或安装器按降级拒绝；替换 APK 的字节缓存按 `(mtime, size)` 失效，同路径换文件后不再读到旧字节。
- `bin/zeeload`：启动时端口被占用会等待旧进程退出最多 2.4 秒（配合换 APK 的 stop→start）。
- 同步升级：addon 已作为 asset 打进 APK，每次点「启动劫持」前 App 会用 root 把内置 addon 与平板 chroot 里的比对（不同才覆盖）；装上新 APK 即可自动升级 addon，不需要手工拷贝 `/data/local/zeeload/...`。旧会话运行中不会热更新，下一次启动生效。

1.1 版新增「使用说明」弹窗与「导出日志」：
- `bin/zeeload` 加 `export` 子命令：用 chroot 里的 python3 `zipfile` 打包（失败退回 `tar.gz`），输出 `/sdcard/zeeload/export/zeeload-logs-<时间>.zip`。
- App 侧 `LogProvider`（`content://com.zeeload.app.logs/zeeload-logs.zip`，exported=false + grantUriPermissions）把私有目录里的 `export.zip` 临时授权给系统分享面板，等价于 FileProvider 的最小实现（不引 AndroidX）。
- 已验证：空闲时 / 会话运行中各导出一次，zip 内容完整（运行中会话含 `current-mitm.log` 与 state）；分享面板正常弹出并识别到 1 个文件；无权限报错日志。

## 实测状态

- 真车安装已跑通（用户 2026-12-29 实测）：7.2.5 车机仍信任 eMudhra 链，劫持 → 假更新 → 替换下载 → 安装成功。
- 换 APK 的修复（1.2）待真车复测；如仍装不上，点「导出日志」把 zip 发回来。
- 抓包模式（1.3）已在平板用模拟客户端验证 HTTP/HTTPS/暂停/继续/导出/HAR；真实车机流量抓取待实测（车机连热点后在抓包页点开始即可）。
- 环境页与一键部署（1.4）已在平板实测通过（在线下载 / 本地导入 / 全新引擎回归）；别的设备上首次使用前建议先过一遍「环境」页。
- 这套东西只用于你自己的车；车机 OTA / 商店更新后需要重新验证。

## 致谢与来源

- 原理与设计来自上游 [lsyhsxn/ZEELoad](https://github.com/lsyhsxn/ZEELoad)（透明劫持 + eMudhra + 注入假更新 + 流式替换 APK）。
- `addon/zeekr_log.py` 基于上游 `addons/zeekr_log.py` 修改（仅增加会话版本号递增与文件缓存 `(mtime, size)` 校验）；其余脚本与 App 为本仓库针对 Android root 平板重写。
- 上游参考副本（`ref/`）不随本仓库分发。
- 仅用于你自己的车辆与设备；使用前请确认符合当地法律法规与车机软件许可。
