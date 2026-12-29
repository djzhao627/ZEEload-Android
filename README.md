# 极载 ZEEload · Android(root) 版

把 [lsyhsxn/ZEELoad](https://github.com/lsyhsxn/ZEELoad) 的「透明劫持 + eMudhra 解密 + 注入假更新 + 流式替换 APK」整套流程搬到一台已 root 的安卓平板（当前目标设备：联想拯救者 Y700 `TB-9707F`，Android 13 / arm64，Magisk Delta 27001）。

## 下载

- **App**：本仓库 [Releases](https://github.com/djzhao627/ZEEload-Android/releases) 提供 `zeeload-app.apk`（当前 v1.2，debug 签名，minSdk 26 / targetSdk 34）。
- **源码**：本仓库包含主控脚本 `bin/zeeload`、addon `addon/zeekr_log.py` 与 App 源码 `app/`。
- App 是图形前端，**不含** chroot 引擎；平板上需要先有 `/data/local/zeeload`（Ubuntu chroot + mitmproxy 12.3 + 依赖，见下方「平板上的实际部署」）。

## 平板上的实际部署

| 位置 | 内容 |
|---|---|
| `/data/local/zeeload/rootfs` | Ubuntu 24.04 arm64（chroot，glibc 2.39），已装 Python 3.12.3 |
| `…/rootfs/opt/zeeload/venv` | mitmproxy **12.3.2**（`--emudhra` 从 12.3 起提供）+ mitmproxy-rs 0.12.16（aarch64） |
| `…/rootfs/opt/zeeload/addon/zeekr_log.py` | 上游 addon + 本地补丁（注入 / 替换 / 记录；1.2 加会话版本号递增与文件缓存 mtime 校验） |
| `…/rootfs/opt/zeeload/mitm-config` | mitmproxy confdir |
| `…/rootfs/opt/zeeload/out/<时间戳>/` | 每次会话的 `mitm.log`、`requests.jsonl`、`downloads/` |
| `/data/local/zeeload/bin/zeeload` | 主控脚本（root）：检测热点接口、起 mitmproxy、加/删 iptables、归档日志 |
| `/sdcard/zeeload/logs/<时间戳>/` | 每次 `stop` 后归档的日志副本（Termux 可直接读） |
| `$PREFIX/bin/zeeload`（Termux） | 可选入口包装：`exec su -c "/data/local/zeeload/bin/zeeload …"`（现在不需要 Termux，用 App 即可） |
| `com.zeeload.app`（平板桌面「极载 ZEEload」） | 图形前端 App：选 APK、启动/停止、看状态与实时日志；通过常驻 root shell 驱动上面这套脚本 |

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

### 出问题怎么反馈日志（App 1.1+）

- 点「导出日志」（运行日志标题栏，或「使用说明」弹窗左下角），或者命令行 `zeeload export`。
- 自动打包到 `/sdcard/zeeload/export/zeeload-logs-<时间>.zip`，内容包括：
  `diag.txt`（设备/网络/热点/iptables/会话）、`meta.txt`（state、App 选项、脚本与 addon 的 SHA-256）、
  `current-mitm.log`（运行中会话的完整日志）、`logs/<时间戳>/`（最近 6 次归档日志）、
  `logcat.txt`（过滤后的系统日志）、`engine/`（当前脚本与 addon）。
- 弹窗里可直接点「分享」，通过系统分享面板把 zip 发给微信 / QQ / 邮件等；
  也可在 文件管理 → 内部存储 → zeeload → export 里手动取。
- 把 zip 发回给 buddy（WorkBuddy 对话里直接上传），并说明车机型号/系统版本、卡在哪一步、日志最后几行。

### 备用：命令行 / Termux（可选）

```bash
zeeload start /sdcard/Download/xxx.apk        # 后台启动
zeeload log -f                                # 跟随日志
zeeload stop                                  # 停止并恢复网络
zeeload status / diag                         # 状态 / 一键诊断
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

## App 构建

源码在 `app/`（纯 Android SDK 构建，无 Gradle/AndroidX 依赖）：

```bash
./build_app.sh          # 产物：zeeload-app.apk（debug 签名，minSdk 26 / targetSdk 34）
adb install -r zeeload-app.apk
```

App 通过常驻 root shell 调 `/data/local/zeeload/bin/zeeload`，自身不包含引擎；引擎仍在 `/data/local/zeeload`。
已验证：安装 → 选 APK → 读取校验 → 启动（规则/进程/日志实时显示）→ 状态提示随日志变化 → 停止（规则/端口清理、日志归档）全流程通过。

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
- 这套东西只用于你自己的车；车机 OTA / 商店更新后需要重新验证。

## 致谢与来源

- 原理与设计来自上游 [lsyhsxn/ZEELoad](https://github.com/lsyhsxn/ZEELoad)（透明劫持 + eMudhra + 注入假更新 + 流式替换 APK）。
- `addon/zeekr_log.py` 基于上游 `addons/zeekr_log.py` 修改（仅增加会话版本号递增与文件缓存 `(mtime, size)` 校验）；其余脚本与 App 为本仓库针对 Android root 平板重写。
- 上游参考副本（`ref/`）不随本仓库分发。
- 仅用于你自己的车辆与设备；使用前请确认符合当地法律法规与车机软件许可。
