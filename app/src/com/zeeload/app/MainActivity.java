package com.zeeload.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极载 ZEEload 平板 App：给 root 平板用的图形前端。
 * 底层仍然是 /data/local/zeeload 那套 chroot + mitmproxy 引擎，
 * App 通过常驻 root shell 驱动它，所以不需要 Termux。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final String ZEELOAD = "/data/local/zeeload/bin/zeeload";
    private static final String ENV_MITM = "/data/local/zeeload/rootfs/opt/zeeload/venv/bin/mitmdump";
    private static final String LOG_TAIL_CMD =
            "f=$(sed -n 's/^OUT_HOST=//p' /data/local/zeeload/run/state 2>/dev/null); "
                    + "[ -n \"$f\" ] && [ -f \"$f/mitm.log\" ] && tail -n 120 \"$f/mitm.log\"";
    // 把 APK 内置的 addon 同步到平板 chroot（仅内容不同时覆盖）；升级 App 即自动升级 addon
    private static final String SYNC_ADDON_CMD =
            "src=/data/data/com.zeeload.app/files/zeekr_log.py; "
                    + "dst=/data/local/zeeload/rootfs/opt/zeeload/addon/zeekr_log.py; "
                    + "if [ -r \"$src\" ] && [ -s \"$src\" ]; then "
                    + "a=$(sha256sum \"$src\" 2>/dev/null | cut -d' ' -f1); "
                    + "b=$(sha256sum \"$dst\" 2>/dev/null | cut -d' ' -f1); "
                    + "if [ \"$a\" != \"$b\" ]; then cat \"$src\" > \"$dst\" && chmod 644 \"$dst\" "
                    + "&& echo ADDON_UPDATED || echo ADDON_SYNC_FAILED; else echo ADDON_SAME; fi; fi";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final RootShell root = new RootShell();

    private View dot;
    private TextView tvStatus, tvHint, tvDetail, tvApkName, tvApkInfo, tvLog;
    private TextView btnPickApk, btnStart, btnStop, btnDiag, btnHelp, btnExport, btnCapture, btnEnv;
    private EditText etPkg, etClient;
    private CheckBox cbOnly;
    private ScrollView logScroll;
    private SharedPreferences sp;

    private boolean rootOk = false;
    private boolean envOk = false;
    private boolean running = false;
    private boolean busy = false;
    private boolean resumed = false;
    private boolean pollQueued = false;
    private boolean pollInFlight = false;

    private File apkFile;
    private String apkName = "";
    private String lastLog = "";

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            pollQueued = false;
            if (!resumed || pollInFlight || busy || !rootOk) return;
            pollInFlight = true;
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    String st = root.exec(ZEELOAD + " status", 10000);
                    if (!resumed) {
                        pollInFlight = false;
                        return;
                    }
                    String lg = "";
                    if (st.contains("会话：运行中")) {
                        lg = root.exec(LOG_TAIL_CMD, 10000);
                    }
                    final String fst = st, flg = lg;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            pollInFlight = false;
                            if (isFinishing() || isDestroyed()) return;
                            if (stLost(fst)) {
                                handleRootLost();
                                return;
                            }
                            if (!busy) applyStatus(fst, flg);
                            schedulePoll(1500);
                        }
                    });
                }
            });
        }
    };

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        dot = findViewById(R.id.dot);
        tvStatus = findViewById(R.id.tvStatus);
        tvHint = findViewById(R.id.tvHint);
        tvDetail = findViewById(R.id.tvDetail);
        tvApkName = findViewById(R.id.tvApkName);
        tvApkInfo = findViewById(R.id.tvApkInfo);
        tvLog = findViewById(R.id.tvLog);
        logScroll = findViewById(R.id.logScroll);
        btnPickApk = findViewById(R.id.btnPickApk);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnDiag = findViewById(R.id.btnDiag);
        btnHelp = findViewById(R.id.btnHelp);
        btnExport = findViewById(R.id.btnExport);
        btnCapture = findViewById(R.id.btnCapture);
        btnEnv = findViewById(R.id.btnEnv);
        etPkg = findViewById(R.id.etPkg);
        etClient = findViewById(R.id.etClient);
        cbOnly = findViewById(R.id.cbOnlyZeekr);

        tvLog.setTextIsSelectable(true);
        tvDetail.setTextIsSelectable(true);

        sp = getSharedPreferences("zeeload", MODE_PRIVATE);
        etPkg.setText(sp.getString("pkg", ""));
        etClient.setText(sp.getString("client", ""));
        cbOnly.setChecked(sp.getBoolean("only", true));

        apkName = sp.getString("apkName", "");
        File candidate = new File(getFilesDir(), "target.apk");
        if (candidate.isFile() && candidate.length() > 100) {
            apkFile = candidate;
            if (apkName.isEmpty()) apkName = "已选择的 APK";
            showApkInfo(candidate.length(), sp.getString("apkSha", ""));
        } else {
            apkFile = null;
            apkName = "";
        }

        btnPickApk.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickApk(); }
        });
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doStart(); }
        });
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doStop(); }
        });
        btnDiag.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doDiag(); }
        });
        btnHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        btnExport.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doExport(); }
        });
        btnCapture.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, CaptureActivity.class));
            }
        });
        btnEnv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, EnvActivity.class));
            }
        });

        updateButtons();
        initRoot();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // 从「环境」页部署完引擎回来：重新检查一次环境是否已就绪
        if (rootOk && !envOk && !busy) recheckEnv();
        schedulePoll(150);
    }

    /** 重新检查引擎是否就绪（从环境页返回时用）。 */
    private void recheckEnv() {
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = root.exec("test -x " + ZEELOAD + " && test -x " + ENV_MITM
                        + " && test -f /data/local/zeeload/rootfs/opt/zeeload/addon/zeekr_log.py && echo ENV_OK", 10000)
                        .contains("ENV_OK");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (ok && !envOk) {
                            envOk = true;
                            lastLog = "";
                        }
                        updateButtons();
                        schedulePoll(100);
                    }
                });
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        ui.removeCallbacks(pollTask);
        pollQueued = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        exec.execute(new Runnable() {
            @Override
            public void run() {
                root.close();
            }
        });
        exec.shutdown();
    }

    // ------------------------------------------------------------------ 初始化 / root

    private void initRoot() {
        rootOk = false;
        envOk = false;
        setDotColor(R.color.status_warn);
        tvStatus.setText("正在请求 root 权限…");
        tvHint.setText("如弹出 Magisk 超级用户请求，请点「允许」。");
        tvDetail.setText("");
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = root.start(40000);
                if (!ok) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setDotColor(R.color.status_err);
                            tvStatus.setText("未获得 root 权限");
                            tvHint.setText("请在 Magisk 的超级用户列表里允许「极载 ZEEload」"
                                    + "（若开启了 SuList 白名单模式，需要把本应用加入白名单），然后重新打开本应用。");
                            tvDetail.setText(root.lastError());
                            updateButtons();
                        }
                    });
                    return;
                }
                String r = root.exec("test -x " + ZEELOAD + " && test -x " + ENV_MITM
                        + " && test -f /data/local/zeeload/rootfs/opt/zeeload/addon/zeekr_log.py && echo ENV_OK", 10000);
                final boolean env = r.contains("ENV_OK");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        rootOk = true;
                        envOk = env;
                        if (!env) {
                            setDotColor(R.color.status_err);
                            tvStatus.setText("运行环境未就绪");
                            tvHint.setText("找不到平板上的 chroot 引擎（mitmproxy / addon）。点标题栏「环境」检测环境并一键部署引擎。");
                        }
                        updateButtons();
                        schedulePoll(100);
                    }
                });
            }
        });
    }

    private void handleRootLost() {
        rootOk = false;
        root.close();
        setDotColor(R.color.status_warn);
        tvStatus.setText("root 会话断开，正在重连…");
        tvHint.setText("");
        updateButtons();
        initRoot();
    }

    private boolean stLost(String st) {
        return st != null && (st.contains("root 会话不可用") || st.contains("root 会话已断开")
                || st.contains("写入 root 会话失败"));
    }

    private void schedulePoll(long delayMs) {
        if (!resumed || !rootOk || pollQueued || pollInFlight || busy) return;
        pollQueued = true;
        ui.postDelayed(pollTask, delayMs);
    }

    // ------------------------------------------------------------------ 状态刷新

    private void applyStatus(String st, String log) {
        running = st != null && st.contains("会话：运行中");
        String detail = "";
        for (String line : st.split("\n")) {
            String t = line.trim();
            if (t.startsWith("会话：") || t.startsWith("热点接口：")) {
                if (detail.length() > 0) detail += "\n";
                detail += t;
            }
        }
        tvDetail.setText(detail);

        if (running) {
            setDotColor(R.color.status_run);
            tvStatus.setText("劫持进行中");
            tvHint.setText(hintFromLog(log));
            updateLog(log == null || log.trim().isEmpty() ? "（已启动，等待 mitmproxy 输出日志…）" : log);
        } else {
            setDotColor(R.color.status_idle);
            tvStatus.setText("空闲");
            if (!envOk) {
                tvHint.setText("运行环境未就绪：点标题栏「环境」检测并一键部署引擎。");
            } else if (detail.contains("未检测到")) {
                tvHint.setText("请先在系统设置里打开「个人热点」，再选 APK 并启动。");
            } else {
                tvHint.setText("选好 APK 后点「启动劫持」；随后让车机连上本平板热点，打开应用商店并点开任意应用详情页。");
            }
            updateLog(log == null ? "" : log);
        }
        updateButtons();
    }

    private String hintFromLog(String log) {
        if (log == null) log = "";
        if (log.contains("unknown ca") || log.contains("TLS handshake failed")) {
            return "检测到车机 TLS 握手失败：车机系统可能已不信任 eMudhra（该版本或已修复），可看日志确认。";
        }
        if (log.contains("商店很可能在用缓存元数据")) {
            return "商店在用缓存的旧元数据，这次下载没有被替换。请在车机上重新进入应用商店详情页刷新，再点更新。";
        }
        if (log.contains("[replace-apk]") && (log.contains("替换下载") || log.contains("替换包哈希"))) {
            return "正在向车机下发目标 APK，等车机商店进度走完即安装完成。";
        }
        if (log.contains("[inject-update]") && log.contains("注入新版本")) {
            return "假更新已注入：去车机应用详情页点「更新 / 安装」。";
        }
        if (log.contains("client connect") || log.contains("server connect")) {
            return "车机已连上代理，等待应用商店请求接口…";
        }
        return "等待车机接入：确认车机已连本平板热点，再打开应用商店点开任意应用详情页。";
    }

    private void updateLog(String log) {
        String text = log == null ? "" : log.trim();
        if (text.equals(lastLog)) return;
        lastLog = text;
        boolean atBottom = true;
        if (logScroll != null && logScroll.getChildAt(0) != null) {
            atBottom = logScroll.getScrollY() + logScroll.getHeight()
                    >= logScroll.getChildAt(0).getHeight() - dp(28);
        }
        tvLog.setText(text.isEmpty() ? "等待启动…" : text);
        if (atBottom) {
            logScroll.post(new Runnable() {
                @Override
                public void run() {
                    logScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private void updateButtons() {
        boolean canStart = rootOk && envOk && apkFile != null && apkFile.isFile() && !busy && !running;
        boolean canStop = rootOk && !busy && running;
        btnStart.setEnabled(canStart);
        btnStart.setAlpha(canStart ? 1f : 0.42f);
        btnStop.setEnabled(canStop);
        btnStop.setAlpha(canStop ? 1f : 0.42f);
        btnPickApk.setEnabled(rootOk && !busy);
        btnPickApk.setAlpha((rootOk && !busy) ? 1f : 0.42f);
        btnDiag.setEnabled(rootOk && !busy);
        btnDiag.setAlpha((rootOk && !busy) ? 1f : 0.42f);
        btnExport.setEnabled(rootOk && !busy);
        btnExport.setAlpha((rootOk && !busy) ? 1f : 0.42f);
    }

    private void setDotColor(int colorRes) {
        GradientDrawable g = (GradientDrawable) dot.getBackground().mutate();
        g.setColor(getResources().getColor(colorRes, getTheme()));
        dot.setBackground(g);
    }

    // ------------------------------------------------------------------ 动作：选 APK / 启动 / 停止 / 诊断

    private void pickApk() {
        if (!rootOk) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PICK);
        } catch (Exception e) {
            toast("没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        final String name = queryName(uri);
        busy = true;
        updateButtons();
        tvApkName.setText("正在读取 APK…");
        tvApkInfo.setText(name + "（复制并计算 SHA-256）");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                long size = 0;
                String sha = "";
                File dst = new File(getFilesDir(), "target.apk");
                File tmp = new File(getFilesDir(), "target.apk.tmp");
                if (tmp.exists()) tmp.delete();
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream os = new FileOutputStream(tmp)) {
                    if (in == null) throw new IOException("无法打开所选文件");
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    boolean pk = false;
                    while ((n = in.read(buf)) > 0) {
                        if (size == 0 && n >= 2) pk = buf[0] == 'P' && buf[1] == 'K';
                        os.write(buf, 0, n);
                        md.update(buf, 0, n);
                        size += n;
                        if (size > 3L * 1024 * 1024 * 1024) throw new IOException("文件过大（>3GB）");
                    }
                    if (!pk || size < 100) throw new IOException("这不是有效的 APK 文件（文件头不是 PK）");
                    sha = hex(md.digest());
                } catch (Exception e) {
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                if (err == null) {
                    if (dst.exists() && !dst.delete()) err = "无法覆盖旧的目标文件";
                }
                if (err == null && !tmp.renameTo(dst)) err = "保存 APK 失败";
                if (err != null && tmp.exists()) tmp.delete();

                final String ferr = err, fsha = sha;
                final long fsize = size;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (ferr != null) {
                            toast("读取 APK 失败：" + ferr);
                            restoreApkInfo();
                        } else {
                            apkFile = new File(getFilesDir(), "target.apk");
                            apkName = name.isEmpty() ? "target.apk" : name;
                            sp.edit().putString("apkName", apkName).putString("apkSha", fsha).apply();
                            showApkInfo(fsize, fsha);
                            toast("已选择：" + apkName);
                            updateButtons();
                            // 若会话正在运行，换 APK 必须停掉旧会话重新启动才生效
                            checkRunningAndMaybeRestart();
                            return;
                        }
                    }
                });
            }
        });
    }

    private void restoreApkInfo() {
        if (apkFile != null && apkFile.isFile()) {
            showApkInfo(apkFile.length(), sp.getString("apkSha", ""));
        } else {
            tvApkName.setText("尚未选择 APK");
            tvApkInfo.setText("点下面的按钮，从平板存储里选一个 .apk 文件。");
        }
    }

    private void showApkInfo(long size, String sha) {
        tvApkName.setText(apkName);
        String mb = String.format(Locale.US, "%.1f MB", size / 1048576.0);
        String info = "大小 " + mb;
        if (sha != null && !sha.isEmpty()) {
            info += " · SHA-256 " + (sha.length() > 16 ? sha.substring(0, 16) + "…" : sha);
        }
        tvApkInfo.setText(info);
    }

    private void doStart() {
        if (!rootOk || !envOk) return;
        if (apkFile == null || !apkFile.isFile()) {
            toast("请先选择目标 APK");
            return;
        }
        String ip = etClient.getText().toString().trim();
        if (!ip.isEmpty() && !isValidIpv4(ip)) {
            toast("车机 IP 格式不对，应类似 192.168.198.177");
            return;
        }
        String pkg = etPkg.getText().toString().trim();
        if (pkg.isEmpty()) pkg = "ALL";
        if (!pkg.matches("[A-Za-z0-9._-]+")) {
            toast("包名只能包含字母、数字、点、下划线和连字符");
            return;
        }
        sp.edit().putString("pkg", etPkg.getText().toString().trim())
                .putString("client", ip)
                .putBoolean("only", cbOnly.isChecked())
                .apply();

        StringBuilder cmd = new StringBuilder(ZEELOAD)
                .append(" start '").append(apkFile.getAbsolutePath()).append("'")
                .append(" --pkg '").append(pkg).append("'");
        if (!ip.isEmpty()) cmd.append(" --client '").append(ip).append("'");
        if (cbOnly.isChecked()) cmd.append(" --only-zeekr");
        final String c = cmd.toString();

        busy = true;
        setDotColor(R.color.status_warn);
        tvStatus.setText("正在启动…");
        tvHint.setText("正在校验 APK、启动 mitmproxy 并下发转发规则，请稍候。");
        updateButtons();

        exec.execute(new Runnable() {
            @Override
            public void run() {
                syncAddonAsset();
                String sync = root.exec(SYNC_ADDON_CMD, 15000);
                String pre = sync.contains("ADDON_SYNC_FAILED")
                        ? "[warn] 内置 addon 同步失败，本次沿用平板上的旧版 addon\n" : "";
                final String out = pre + root.exec(c, 90000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        boolean ok = out.contains("[ok] mitmproxy 已监听") && !out.contains("错误：")
                                && !out.contains("超时") && !out.contains("会话已断开") && !out.contains("启动失败");
                        if (!ok) {
                            setDotColor(R.color.status_err);
                            tvStatus.setText("启动失败");
                            tvHint.setText(firstError(out));
                            lastLog = "";
                            updateLog(out);
                            showDialog("启动失败", out);
                            updateButtons();
                            schedulePoll(400);
                        } else {
                            running = true;
                            setDotColor(R.color.status_run);
                            tvStatus.setText("劫持进行中");
                            tvHint.setText("等待车机接入：确认车机已连本平板热点，再打开应用商店点开任意应用详情页。");
                            lastLog = "";
                            updateLog("（已启动，等待 mitmproxy 输出日志…）");
                            updateButtons();
                            schedulePoll(300);
                        }
                    }
                });
            }
        });
    }

    /** 选完新 APK 后查一次真实会话状态；若在运行就停掉并用新 APK 重启（不依赖可能过期的本地 running 标志）。 */
    private void checkRunningAndMaybeRestart() {
        busy = true;
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String st = root.exec(ZEELOAD + " status", 10000);
                final boolean live = st != null && st.contains("会话：运行中");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (live) {
                            restartForNewApk();
                        } else {
                            schedulePoll(100);
                        }
                    }
                });
            }
        });
    }

    /** 劫持运行中更换了目标 APK：停掉旧会话，再用新 APK 重新启动。 */
    /** 把 APK 内置的 addon 释放到私有目录，随后由 root 同步到 chroot。 */
    private void syncAddonAsset() {
        File dst = new File(getFilesDir(), "zeekr_log.py");
        try (InputStream in = getAssets().open("zeekr_log.py");
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (Exception ignored) {
        }
    }

    private void restartForNewApk() {
        if (!rootOk) return;
        busy = true;
        running = false;
        setDotColor(R.color.status_warn);
        tvStatus.setText("正在切换 APK…");
        tvHint.setText("已更换目标 APK，正在停止旧会话并用新 APK 重新启动劫持。");
        lastLog = "";
        updateLog("（正在重启会话以应用新 APK…）");
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                root.exec(ZEELOAD + " stop", 30000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (isFinishing() || isDestroyed()) return;
                        doStart();
                    }
                });
            }
        });
    }

    private void doStop() {
        if (!rootOk || busy) return;
        busy = true;
        setDotColor(R.color.status_warn);
        tvStatus.setText("正在停止…");
        tvHint.setText("正在卸载转发规则、停止 mitmproxy 并归档日志。");
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " stop", 30000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        running = false;
                        if (out.contains("错误：")) {
                            showDialog("停止时出错", out);
                        } else {
                            toast("已停止，网络已恢复");
                        }
                        schedulePoll(300);
                    }
                });
            }
        });
    }

    private void doDiag() {
        if (!rootOk || busy) return;
        busy = true;
        btnDiag.setAlpha(0.42f);
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " diag", 20000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        showDialog("诊断信息", out);
                        updateButtons();
                        schedulePoll(100);
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ 使用说明 / 导出日志

    private void showHelp() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(4), p, p);

        addHelpCard(box, "它能做什么",
                "用这台已 root 的平板替代电脑，给车机安装任意 APK：\n"
                        + "平板开热点 → 车机连上 → 车机应用商店的 HTTPS 流量被引到本机解密 → "
                        + "把「某个已安装应用的更新」改写成目标 APK（版本号更大、哈希换成目标 APK 的）→ "
                        + "商店校验通过，就把目标 APK 当更新装上。\n\n"
                        + "限制：只能装新包，不能覆盖 / 升级车机上已有的同名应用；"
                        + "要求车机系统仍信任 eMudhra 证书链。");

        addHelpCard(box, "开始前准备",
                "1. 本应用已获得 root（Magisk 授权；若开了 SuList 白名单模式，要让「极载 ZEEload」在名单里）。\n"
                        + "2. 点标题栏「环境」做一次环境检测：会逐项检查 root / 架构 / 系统版本 / 引擎 / mitmproxy / iptables / 热点 / 上游 / 空间；"
                        + "如果引擎还没部署，页面上可以直接「在线下载并部署」或「从本地导入引擎包」。\n"
                        + "3. 平板已打开「个人热点」，并且自己能上网（Wi-Fi 中继或移动数据）。\n"
                        + "4. 目标 APK 已放在平板存储里（如 Download 目录）。\n"
                        + "5. 车机连上平板热点（热点名见系统设置）。");

        addHelpCard(box, "环境检测与部署引擎（标题栏「环境」）",
                "「环境」页逐项检测并给出处理办法：\n"
                        + "· root：未授权 → 到 Magisk / KernelSU 超级用户列表允许本应用（SuList 模式加入白名单），再点「重新检测」。\n"
                        + "· 引擎文件 / mitmproxy / addon：未部署 → 点「在线下载并部署」（从 GitHub Releases 下载约 76 MB，解压后约 260 MB，"
                        + "写入 /data/local/zeeload），或把 zeeload-engine-arm64.tar.gz 拷到平板后点「从本地导入引擎包」。\n"
                        + "· CPU 架构 / 系统版本：需要 arm64 设备 + Android 8.0 及以上，不满足无法使用。\n"
                        + "· iptables nat：不可用说明设备 ROM 不支持透明重定向，软件无法绕过。\n"
                        + "· 热点接口 / 上游网络 / 存储空间：只是警告或空间不足提示，按页面上「不合格时怎么办」处理即可。\n"
                        + "· 全部通过后回主页即可侧载，或进「抓包」页抓包；改完系统设置后记得回来点「重新检测」。");

        addHelpCard(box, "操作步骤",
                "① 点「选择 APK 文件」，在文件选择器里选目标 .apk，等显示大小与 SHA-256。\n"
                        + "② 选项：注入包名留空 = ALL；车机 IP 留空 = 劫持热点内全部设备"
                        + "（建议填车机 IP，可在「诊断信息」的邻居表里看到）；「仅解密极氪域名」保持勾选。\n"
                        + "③ 点「启动劫持」，状态变绿显示「劫持进行中」。\n"
                        + "④ 车机打开应用商店，点开任意一个应用的详情页（让商店实时拉一次元数据）。\n"
                        + "⑤ 本页日志出现 [inject-update] … 注入新版本 后，在车机详情页点「更新 / 安装」。\n"
                        + "⑥ 日志出现 [replace-apk] … 替换下载，等进度走完即安装完成。\n"
                        + "⑦ 回到本应用点「停止并恢复」，规则与进程自动清理，网络复原。\n\n"
                        + "换 APK：运行中也可以直接点「选择 APK 文件」，选完会自动停掉旧会话并用新 APK 重启劫持；"
                        + "重启后要回车机重新进入应用商店详情页刷新（不要停留在旧详情页直接点更新），再点「更新 / 安装」。");

        addHelpCard(box, "日志关键字",
                "client connect —— 车机已经连上代理，流量进来了。\n"
                        + "[inject-update] 注入新版本 —— 假更新已写入商店接口响应。\n"
                        + "[replace-apk] 替换下载 —— 正在把目标 APK 下发给车机。\n"
                        + "TLS handshake failed / unknown ca —— 车机不信任证书链，通常是系统已修复，这条路走不通。\n"
                        + "一直没有 zeekrlife 流量 —— 车机没连热点，或商店没发请求。");

        addHelpCard(box, "常见问题",
                "· 提示「未获得 root 权限」：Magisk → 超级用户，把「极载 ZEEload」打开"
                        + "（SuList 模式需加入白名单），必要时重启平板再打开本应用。\n"
                        + "· 提示「未检测到热点」：先去系统设置打开个人热点，再回来点启动。\n"
                        + "· 日志一直「等待车机接入」：确认车机连的是平板热点、车机 IP 填对或留空，"
                        + "再在车机上打开应用商店进详情页。\n"
                        + "· 车机连上了但没有 [inject-update]：注入包名留空（ALL）试试，或换一个应用详情页 / 下拉刷新。\n"
                        + "· 换了 APK 装不上 / 装的还是旧包：运行中换 APK 会自动重启劫持；等状态重新变绿后，"
                        + "务必在车机上重新进入详情页刷新一次再点更新（旧详情页里还是旧哈希）。\n"
                        + "· 安装失败或卡在下载：可能 APK 不是合法安装包或与车机不匹配；点「导出日志」发给我看。");

        addHelpCard(box, "抓包模式（标题栏「抓包」）",
                "点右上角「抓包」进入独立抓包页：记录车机所有请求与响应（HTTPS 全量解密 + HTTP 80），不修改任何流量。\n"
                        + "· 与侧载劫持互斥：两者不能同时运行。抓包进行中回本页点「启动劫持」会自动停掉抓包；"
                        + "劫持进行中开始抓包会提示先停止。\n"
                        + "· 抓包页操作：开始抓包 / 暂停 / 继续 / 停止；列表实时刷新，点任意一条看请求头、响应头与正文预览；"
                        + "可按域名 / 路径 / 方法 / 状态码筛选（空格隔开多个关键词）。\n"
                        + "· 导出：点「导出抓包」生成 zip（含 capture.har、capture.jsonl、bodies/、ws.jsonl），"
                        + "保存在 /sdcard/zeeload/capture-export/，弹窗可直接分享；HAR 可拖进电脑 Chrome DevTools 查看。\n"
                        + "· 抓不到的情况：UDP/QUIC 与证书固定（pinning）的 App、非 443/80 端口的流量；"
                        + "单个正文最多保存 2MB（超出截断，记录里标 truncated）。\n"
                        + "· 抓包数据可能包含登录令牌、Cookie、个人信息，分享前请确认对象。");

        addHelpCard(box, "出问题怎么把日志给 buddy",
                "1. 点「导出日志」（运行日志标题栏，或本弹窗左下角）。\n"
                        + "2. 会自动打包：诊断信息、当前与最近几次 mitmproxy 日志、设备与网络状态、"
                        + "iptables 规则、引擎脚本、最近 logcat。\n"
                        + "3. 文件保存在：\n   /sdcard/zeeload/export/zeeload-logs-<时间>.zip\n"
                        + "   弹窗里可直接点「分享」，用微信 / QQ / 邮件发出去；\n"
                        + "   或到 文件管理 → 内部存储 → zeeload → export 里找到。\n"
                        + "4. 在 WorkBuddy 对话里把这个 zip 上传给 buddy，再补一句：车机型号 / 系统版本、"
                        + "卡在哪一步、日志最后几行。\n\n"
                        + "日志里只有运行信息与本机网络信息，不含账号密码，分享前可以先打开看一眼。\n"
                        + "如果连 root 都没拿到、无法导出：把这个界面截图发给 buddy 即可。");

        sv.addView(box);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("使用说明")
                .setView(sv)
                .setPositiveButton("知道了", null)
                .setNeutralButton("导出日志", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { doExport(); }
                })
                .create();
        d.show();
        Window win = d.getWindow();
        if (win != null) {
            int w = Math.min(dp(640), (int) (getResources().getDisplayMetrics().widthPixels * 0.68f));
            win.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void addHelpCard(LinearLayout box, String title, String body) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_help_card);
        int pad = dp(14);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(getResources().getColor(R.color.primary, getTheme()));
        card.addView(t);

        TextView b = new TextView(this);
        b.setText(body);
        b.setTextSize(13);
        b.setTextColor(getResources().getColor(R.color.text_primary, getTheme()));
        b.setLineSpacing(dp(3), 1f);
        b.setTextIsSelectable(true);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(6);
        b.setLayoutParams(blp);
        card.addView(b);
        box.addView(card);
    }

    private void doExport() {
        if (!rootOk) {
            toast("需要 root 权限才能导出日志");
            return;
        }
        if (busy) return;
        busy = true;
        updateButtons();
        toast("正在收集日志…");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                String out = root.exec(ZEELOAD + " export", 60000);
                String path = null;
                for (String line : out.split("\n")) {
                    int i = line.indexOf("日志包已生成：");
                    if (i >= 0) {
                        path = line.substring(i + "日志包已生成：".length()).trim();
                        break;
                    }
                }
                boolean copied = false;
                if (path != null && !path.isEmpty()) {
                    // 复制到 App 私有目录，供「分享」用 content:// 临时授权给其他应用
                    String dst = getFilesDir().getAbsolutePath() + "/export.zip";
                    int uid = android.os.Process.myUid();
                    String cmd = "cp '" + path + "' '" + dst + "' && chown " + uid + ":" + uid + " '" + dst
                            + "' && chmod 600 '" + dst + "' && (restorecon '" + dst + "' 2>/dev/null || true)"
                            + " && echo ZL_COPY_OK";
                    String r = root.exec(cmd, 20000);
                    File pf = new File(getFilesDir(), "export.zip");
                    copied = r.contains("ZL_COPY_OK") && pf.isFile() && pf.length() > 0 && pf.canRead();
                }
                final String fpath = path;
                final boolean fcopied = copied;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        updateButtons();
                        if (fpath == null || fpath.isEmpty()) {
                            showDialog("导出失败", out);
                            return;
                        }
                        showExportDone(fpath, fcopied);
                        schedulePoll(100);
                    }
                });
            }
        });
    }

    private void showExportDone(final String path, final boolean canShare) {
        if (isFinishing()) return;
        String msg = "日志包已生成：\n" + path + "\n\n"
                + "把它发回给 buddy：在 WorkBuddy 对话里直接上传这个文件，"
                + "再说明卡在哪一步（车机型号 / 系统版本、做了什么、日志最后几行）。";
        if (!canShare) {
            msg += "\n\n当前无法调用系统分享，可到 文件管理 → 内部存储 → zeeload → export 里找到该文件。";
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("日志已导出")
                .setMessage(msg);
        if (canShare) {
            b.setPositiveButton("分享", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) { shareLog(); }
            }).setNegativeButton("关闭", null);
        } else {
            b.setPositiveButton("好", null);
        }
        b.show();
    }

    private void shareLog() {
        File f = new File(getFilesDir(), "export.zip");
        if (!f.isFile() || f.length() == 0) {
            toast("找不到日志包，请重新导出");
            return;
        }
        Intent it = new Intent(Intent.ACTION_SEND);
        it.setType("application/zip");
        it.putExtra(Intent.EXTRA_STREAM, LogProvider.uri());
        it.putExtra(Intent.EXTRA_SUBJECT, "极载 ZEEload 日志");
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(it, "把日志发给 buddy"));
        } catch (Exception e) {
            toast("没有可用的分享目标，可到 /sdcard/zeeload/export 手动取文件");
        }
    }

    // ------------------------------------------------------------------ 工具

    private String firstError(String out) {
        if (out != null) {
            for (String line : out.split("\n")) {
                String t = line.trim();
                if (t.startsWith("错误：")) return t.substring(3);
            }
        }
        if (out != null && out.contains("No such file or directory")) {
            return "引擎脚本缺失或不可执行，请检查 /data/local/zeeload。";
        }
        return "启动失败，详见弹窗输出。";
    }

    private boolean isValidIpv4(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++) {
                if (!Character.isDigit(p.charAt(i))) return false;
            }
            int v = Integer.parseInt(p);
            if (v < 0 || v > 255) return false;
        }
        return true;
    }

    private String queryName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) name = c.getString(i);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            String s = uri.getLastPathSegment();
            name = (s == null || s.isEmpty()) ? "target.apk" : s.substring(s.lastIndexOf('/') + 1);
        }
        return name;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void showDialog(String title, String text) {
        if (isFinishing()) return;
        TextView tv = new TextView(this);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(11);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFF16211C);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(dp(3), 1f);
        int pad = dp(16);
        tv.setPadding(pad, dp(12), pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
