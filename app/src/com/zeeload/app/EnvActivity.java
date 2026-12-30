package com.zeeload.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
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
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 环境检测页：检查 root / 架构 / 系统版本 / 引擎文件 / mitmproxy / iptables nat / 热点 / 上游 / 空间，
 * 引擎缺失时可在线下载（GitHub Releases）或从本地导入引擎包，用 root 解压部署到 /data/local/zeeload。
 */
public class EnvActivity extends Activity {

    private static final int REQ_PICK_ENGINE = 2001;
    private static final String ZEELOAD = EngineEnv.ZEELOAD;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final RootShell root = new RootShell();

    private View dot;
    private TextView tvEnvStatus, tvEnvSummary, tvEnvHint, tvChecksEmpty, tvGuide;
    private TextView btnBack, btnRecheck, btnDeployOnline, btnDeployLocal, tvDeployDesc, tvDeployProgress;
    private ProgressBar pbDeploy;
    private LinearLayout cardDeploy, llChecks;

    private boolean resumed = false;
    private boolean started = false;
    private boolean rootOk = false;
    private boolean busy = false;
    private volatile boolean downloading = false;

    /** 一条检测结果：level 0=OK 1=WARN 2=FAIL */
    private static final class Check {
        final int level;
        final String text;

        Check(int level, String text) {
            this.level = level;
            this.text = text;
        }
    }

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_env);

        dot = findViewById(R.id.dot);
        tvEnvStatus = findViewById(R.id.tvEnvStatus);
        tvEnvSummary = findViewById(R.id.tvEnvSummary);
        tvEnvHint = findViewById(R.id.tvEnvHint);
        tvChecksEmpty = findViewById(R.id.tvChecksEmpty);
        tvGuide = findViewById(R.id.tvGuide);
        btnBack = findViewById(R.id.btnBack);
        btnRecheck = findViewById(R.id.btnRecheck);
        btnDeployOnline = findViewById(R.id.btnDeployOnline);
        btnDeployLocal = findViewById(R.id.btnDeployLocal);
        tvDeployDesc = findViewById(R.id.tvDeployDesc);
        tvDeployProgress = findViewById(R.id.tvDeployProgress);
        pbDeploy = findViewById(R.id.pbDeploy);
        cardDeploy = findViewById(R.id.cardDeploy);
        llChecks = findViewById(R.id.llChecks);

        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        btnRecheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onRecheck(); }
        });
        btnDeployOnline.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmOnline(); }
        });
        btnDeployLocal.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickLocal(); }
        });

        updateButtons();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (!busy && !downloading) {
            if (!started || !rootOk) {
                started = true;
                initRoot();
            } else {
                runCheck();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        exec.execute(new Runnable() {
            @Override public void run() {
                root.close();
            }
        });
        exec.shutdown();
    }

    // ------------------------------------------------------------------ root 与检测

    private void onRecheck() {
        if (busy || downloading) return;
        if (!rootOk) {
            initRoot();
        } else {
            runCheck();
        }
    }

    private void initRoot() {
        rootOk = false;
        busy = true;
        setDotColor(R.color.status_warn);
        tvEnvStatus.setText("正在请求 root 权限…");
        tvEnvSummary.setText("");
        tvEnvHint.setText("如弹出 Magisk 超级用户请求，请点「允许」。");
        tvChecksEmpty.setVisibility(View.VISIBLE);
        tvChecksEmpty.setText("正在等待 root 授权…");
        llChecks.removeAllViews();
        cardDeploy.setVisibility(View.GONE);
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = root.start(40000);
                if (!ok) {
                    final String err = root.lastError();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            busy = false;
                            showRootFail(err == null ? "" : err);
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        rootOk = true;
                        runCheck();
                    }
                });
            }
        });
    }

    /** 同步内置脚本/addon 到平板（引擎未部署时也能保证 envcheck 脚本存在）并执行环境检测。 */
    private void runCheck() {
        busy = true;
        tvEnvHint.setText("正在检测…");
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                EngineEnv.copyAssets(EnvActivity.this);
                root.exec(EngineEnv.syncCmd(EnvActivity.this), 20000);
                final String out = root.exec(ZEELOAD + " envcheck", 30000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        busy = false;
                        if (stLost(out)) {
                            rootOk = false;
                            showRootFail("root 会话已断开");
                            return;
                        }
                        applyCheck(out);
                    }
                });
            }
        });
    }

    private void applyCheck(String out) {
        List<Check> items = new ArrayList<>();
        String raw = out == null ? "" : out;
        for (String line : raw.split("\n")) {
            String t = line.trim();
            if (t.startsWith("[OK] ")) {
                items.add(new Check(0, t.substring(5)));
            } else if (t.startsWith("[WARN] ")) {
                items.add(new Check(1, t.substring(7)));
            } else if (t.startsWith("[FAIL] ")) {
                items.add(new Check(2, t.substring(7)));
            }
        }
        if (items.isEmpty()) {
            items.add(new Check(2, "环境检测脚本没有返回结果：请确认 /data/local/zeeload 可写、引擎已部署，或点「在线下载并部署」重新部署引擎"));
        }

        boolean hasRootFail = false, hasArchFail = false, hasSysFail = false;
        boolean engineMissing = false, hasNatFail = false, hasSpaceFail = false;
        boolean hasHotWarn = false, hasUpWarn = false;
        int ok = 0, warn = 0, fail = 0;

        llChecks.removeAllViews();
        for (Check c : items) {
            addCheckRow(c);
            if (c.level == 0) {
                ok++;
            } else if (c.level == 1) {
                warn++;
                if (c.text.contains("热点接口")) hasHotWarn = true;
                if (c.text.contains("上游网络")) hasUpWarn = true;
            } else {
                fail++;
                if (c.text.contains("root 权限")) hasRootFail = true;
                else if (c.text.contains("CPU 架构")) hasArchFail = true;
                else if (c.text.contains("系统版本")) hasSysFail = true;
                else if (c.text.contains("引擎文件") || c.text.contains("mitmproxy：") || c.text.contains("addon：")) engineMissing = true;
                else if (c.text.contains("iptables")) hasNatFail = true;
                else if (c.text.contains("存储空间")) hasSpaceFail = true;
            }
        }

        tvChecksEmpty.setVisibility(View.GONE);

        if (fail == 0) {
            setDotColor(R.color.status_run);
            tvEnvStatus.setText("环境就绪");
            tvEnvSummary.setText("通过 " + ok + " · 警告 " + warn);
            tvEnvHint.setText(warn > 0
                    ? "有 " + warn + " 项警告，不影响基本使用；按下方指引处理更稳妥。"
                    : "全部检测项通过：可以回主页启动侧载劫持，或进入「抓包」页开始抓包。");
            pbDeploy.setVisibility(View.GONE);
            tvDeployProgress.setVisibility(View.GONE);
        } else {
            setDotColor(R.color.status_err);
            tvEnvStatus.setText("环境未就绪");
            tvEnvSummary.setText("通过 " + ok + " · 警告 " + warn + " · 失败 " + fail);
            tvEnvHint.setText("有 " + fail + " 项未通过，请按下方「不合格时怎么办」处理后点右上角「重新检测」。");
        }

        boolean canDeploy = engineMissing && !hasArchFail && rootOk;
        cardDeploy.setVisibility(canDeploy ? View.VISIBLE : View.GONE);
        if (canDeploy) {
            tvDeployDesc.setText("引擎包含 Ubuntu 24.04 chroot + Python 3.12 + mitmproxy 12.3（支持 --emudhra），是 App 真正干活的后端。\n"
                    + "下载约 76 MB，解压后约 260 MB，写入 " + EngineEnv.BASE + "；需要 root、arm64 和约 300 MB 可用空间。");
        }

        StringBuilder guide = new StringBuilder();
        if (hasRootFail) {
            guide.append("· root 未授权：在 Magisk / KernelSU 的超级用户列表里允许「极载 ZEEload」；Magisk Delta 的 SuList 白名单模式需先把本应用加入白名单。然后点右上角「重新检测」。\n");
        }
        if (hasArchFail) {
            guide.append("· CPU 架构不符：本引擎包只支持 arm64（aarch64）设备，这台设备无法使用。\n");
        }
        if (hasSysFail) {
            guide.append("· 系统版本过低：需要 Android 8.0 及以上。\n");
        }
        if (engineMissing) {
            guide.append("· 引擎未部署：点上方「在线下载并部署」（从 GitHub Releases 下载约 76 MB），或把 zeeload-engine-arm64.tar.gz 拷到平板后点「从本地导入引擎包」。部署会自动解压、同步脚本并重新检测。\n");
        }
        if (hasNatFail) {
            guide.append("· iptables nat 不可用：设备内核或 ROM 不支持透明重定向（REDIRECT），无法通过软件解决。\n");
        }
        if (hasHotWarn) {
            guide.append("· 热点未开启：到系统设置打开「个人热点」，让车机连上本平板热点后再使用。\n");
        }
        if (hasUpWarn) {
            guide.append("· 上游网络异常：保持平板 Wi-Fi 或移动数据可上网；建议「Wi-Fi 上网 + 热点」同时开。\n");
        }
        if (hasSpaceFail) {
            guide.append("· 存储空间不足：清理 /data 空间（至少留 300 MB，抓包另算）后再试。\n");
        }
        if (guide.length() == 0) {
            guide.append("· 当前没有需要处理的项目。\n");
        }
        guide.append("· 改完设置后点右上角「重新检测」；通过后回主页即可侧载，或进「抓包」页抓包。\n");
        tvGuide.setText(guide.toString());
        updateButtons();
    }

    private void showRootFail(String detail) {
        setDotColor(R.color.status_err);
        tvEnvStatus.setText("未获得 root 权限");
        tvEnvSummary.setText("");
        tvEnvHint.setText("请在 Magisk / KernelSU 的超级用户列表里允许「极载 ZEEload」（SuList 白名单模式需先把本应用加入白名单），然后点「重新检测」。");
        llChecks.removeAllViews();
        addCheckRow(new Check(2, "root 权限：未获得 —— 无法部署引擎，也无法启动侧载/抓包"));
        tvChecksEmpty.setVisibility(View.VISIBLE);
        tvChecksEmpty.setText(detail.isEmpty() ? "su 没有返回 uid=0。" : "su 输出：" + detail);
        cardDeploy.setVisibility(View.GONE);
        pbDeploy.setVisibility(View.GONE);
        tvDeployProgress.setVisibility(View.GONE);
        tvGuide.setText("· root 未授权：在 Magisk / KernelSU 的超级用户列表里允许「极载 ZEEload」；Magisk Delta 的 SuList 白名单模式需先把本应用加入白名单。\n"
                + "· 授权后点右上角「重新检测」。通过后若提示引擎未部署，再点「在线下载并部署」或「从本地导入引擎包」。\n");
        updateButtons();
    }

    private void addCheckRow(Check c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(5), 0, dp(5));

        TextView tag = new TextView(this);
        tag.setText(c.level == 0 ? "OK" : (c.level == 1 ? "警告" : "失败"));
        tag.setTextSize(12);
        tag.setTypeface(Typeface.DEFAULT_BOLD);
        int colorRes = c.level == 0 ? R.color.status_run : (c.level == 1 ? R.color.status_warn : R.color.status_err);
        tag.setTextColor(getColor(colorRes));
        row.addView(tag, new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView msg = new TextView(this);
        msg.setText(c.text);
        msg.setTextSize(13);
        msg.setTextColor(getColor(R.color.text_primary));
        msg.setLineSpacing(dp(2), 1f);
        row.addView(msg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        llChecks.addView(row);
    }

    private void updateButtons() {
        boolean running = busy || downloading;
        btnRecheck.setEnabled(!running);
        btnRecheck.setAlpha(!running ? 1f : 0.42f);
        boolean canDeploy = rootOk && !running;
        btnDeployOnline.setEnabled(canDeploy);
        btnDeployOnline.setAlpha(canDeploy ? 1f : 0.42f);
        btnDeployLocal.setEnabled(canDeploy);
        btnDeployLocal.setAlpha(canDeploy ? 1f : 0.42f);
    }

    private void setDotColor(int colorRes) {
        GradientDrawable g = (GradientDrawable) dot.getBackground().mutate();
        g.setColor(getColor(colorRes));
        dot.setBackground(g);
    }

    // ------------------------------------------------------------------ 部署引擎：入口

    private void confirmOnline() {
        if (!rootOk || busy || downloading) return;
        new AlertDialog.Builder(this)
                .setTitle("部署引擎")
                .setMessage("在线下载：从 GitHub Releases 下载引擎包（约 76 MB），保存到本机后解压到 " + EngineEnv.BASE
                        + "（解压后约 260 MB）。\n\n下载和解压期间请不要退出本页。若平板访问 GitHub 较慢或失败，可选「本地导入」：在电脑上下载 "
                        + EngineEnv.ENGINE_FILE + "，拷到平板后再导入。")
                .setPositiveButton("在线下载", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { startOnline(); }
                })
                .setNeutralButton("本地导入", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { pickLocal(); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickLocal() {
        if (!rootOk || busy || downloading) return;
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        try {
            startActivityForResult(it, REQ_PICK_ENGINE);
        } catch (Exception e) {
            toast("没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ENGINE || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (!rootOk || busy || downloading) return;
        final Uri uri = data.getData();
        final String name = queryName(uri);
        busy = true;
        downloading = true;
        updateButtons();
        showProgress(true, true, 0, "正在读取所选文件：" + name);
        exec.execute(new Runnable() {
            @Override
            public void run() {
                File dst = new File(getCacheDir(), EngineEnv.ENGINE_FILE);
                if (dst.exists()) dst.delete();
                String err = null;
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream os = new FileOutputStream(dst)) {
                    if (in == null) throw new IOException("无法打开所选文件");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long got = 0;
                    long lastPost = 0;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        got += n;
                        if (got > 800L * 1024 * 1024) throw new IOException("文件过大（>800MB）");
                        long now = System.currentTimeMillis();
                        if (now - lastPost > 400) {
                            lastPost = now;
                            postProgress(got, -1, "正在读取文件");
                        }
                    }
                    if (got < 5L * 1024 * 1024) throw new IOException("文件太小（" + got + " 字节），不是有效的引擎包");
                } catch (Exception e) {
                    err = msgOf(e);
                }
                if (err != null) {
                    dst.delete();
                    final String fe = err;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            failDeployUi("读取失败", "读取所选引擎包失败：" + fe + "\n\n请确认选的是 " + EngineEnv.ENGINE_FILE + "（.tar.gz）。");
                        }
                    });
                    return;
                }
                deployExtract(dst);
            }
        });
    }

    // ------------------------------------------------------------------ 部署引擎：在线下载 -> 解压 -> 校验

    private void startOnline() {
        if (!rootOk || busy || downloading) return;
        busy = true;
        downloading = true;
        updateButtons();
        showProgress(true, true, 0, "正在连接 GitHub Releases…");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                File dst = new File(getCacheDir(), EngineEnv.ENGINE_FILE);
                if (dst.exists()) dst.delete();
                String err = null;
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(EngineEnv.ENGINE_URL);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(30000);
                    conn.setReadTimeout(60000);
                    conn.setRequestProperty("User-Agent", "ZEELoad-App/1.4");
                    int code = conn.getResponseCode();
                    if (code != HttpURLConnection.HTTP_OK) throw new IOException("服务器返回 HTTP " + code);
                    long total = conn.getContentLengthLong();
                    try (InputStream in = conn.getInputStream(); OutputStream os = new FileOutputStream(dst)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        long got = 0;
                        long lastPost = 0;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                            got += n;
                            if (got > 800L * 1024 * 1024) throw new IOException("文件过大（>800MB）");
                            long now = System.currentTimeMillis();
                            if (now - lastPost > 400) {
                                lastPost = now;
                                postProgress(got, total, "正在下载");
                            }
                        }
                        postProgress(got, total > 0 ? total : got, "下载完成");
                        if (got < 5L * 1024 * 1024) throw new IOException("下载内容过小（" + got + " 字节），可能被网络中断");
                        if (total > 0 && got < total) throw new IOException("下载不完整（" + got + "/" + total + " 字节）");
                    }
                } catch (Exception e) {
                    err = msgOf(e);
                } finally {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Exception ignored) { }
                    }
                }
                if (err != null) {
                    dst.delete();
                    final String fe = err;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            failDeployUi("下载失败", "从 GitHub 下载引擎包失败：" + fe
                                    + "\n\n可以稍后重试「在线下载」，或改用「从本地导入引擎包」。");
                        }
                    });
                    return;
                }
                deployExtract(dst);
            }
        });
    }

    /** 在后台线程执行：校验文件头 -> root tar 解压到 /data/local/zeeload -> 同步内置组件 -> 复检。 */
    private void deployExtract(final File f) {
        if (!isGzip(f)) {
            f.delete();
            ui.post(new Runnable() {
                @Override public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    failDeployUi("引擎包无效", "所选文件不是有效的引擎包：应为 gzip 压缩的 tar（" + EngineEnv.ENGINE_FILE + "）。");
                }
            });
            return;
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                showProgress(true, true, 0, "正在解压引擎（约 260 MB，通常 10～60 秒）…");
            }
        });
        String cmd = "mkdir -p '" + EngineEnv.BASE + "' && tar -xzf '" + f.getAbsolutePath() + "' -C '"
                + EngineEnv.BASE + "' && echo ZL_EXTRACT_OK || echo ZL_EXTRACT_FAIL";
        String ex = root.exec(cmd, 300000);
        if (!ex.contains("ZL_EXTRACT_OK") || ex.contains("[命令执行超时]")) {
            f.delete();
            final String tail = tail(ex);
            ui.post(new Runnable() {
                @Override public void run() {
                    if (isFinishing() || isDestroyed()) return;
                    failDeployUi("解压失败", "引擎包解压失败（可能是存储空间不足或引擎包损坏）：\n\n" + tail);
                }
            });
            return;
        }
        EngineEnv.copyAssets(EnvActivity.this);
        root.exec(EngineEnv.syncCmd(EnvActivity.this), 30000);
        String chk = root.exec("chmod 755 '" + ZEELOAD + "' 2>/dev/null; test -x '" + ZEELOAD
                + "' && test -x '" + EngineEnv.MITM + "' && test -f '" + EngineEnv.ZEEK_ADDON
                + "' && test -f '" + EngineEnv.CAP_ADDON + "' && echo ZL_DEPLOY_OK", 15000);
        f.delete();
        final boolean ok = chk.contains("ZL_DEPLOY_OK");
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (!ok) {
                    failDeployUi("部署未完成", "引擎文件已解压，但校验未通过（脚本或 mitmproxy 不可执行）。请点「重新检测」查看详情，或重新部署。");
                    return;
                }
                downloading = false;
                busy = false;
                showProgress(true, false, 100, "引擎部署完成，正在重新检测…");
                toast("引擎已部署完成");
                runCheck();
            }
        });
    }

    // ------------------------------------------------------------------ 进度 / 失败处理

    private void showProgress(boolean visible, boolean indeterminate, int pct, String text) {
        pbDeploy.setVisibility(visible ? View.VISIBLE : View.GONE);
        tvDeployProgress.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        pbDeploy.setIndeterminate(indeterminate);
        if (!indeterminate) pbDeploy.setProgress(pct);
        tvDeployProgress.setText(text);
    }

    /** 后台线程调用：刷新下载/读取进度。total <= 0 表示未知总大小。 */
    private void postProgress(final long got, final long total, final String label) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                pbDeploy.setVisibility(View.VISIBLE);
                tvDeployProgress.setVisibility(View.VISIBLE);
                if (total > 0) {
                    int pct = (int) Math.min(100L, got * 100L / total);
                    pbDeploy.setIndeterminate(false);
                    pbDeploy.setProgress(pct);
                    tvDeployProgress.setText(label + " " + pct + "% · " + mb(got) + " / " + mb(total));
                } else {
                    pbDeploy.setIndeterminate(true);
                    tvDeployProgress.setText(label + " " + mb(got) + "…");
                }
            }
        });
    }

    private void failDeployUi(String title, String message) {
        downloading = false;
        busy = false;
        pbDeploy.setVisibility(View.GONE);
        tvDeployProgress.setVisibility(View.GONE);
        updateButtons();
        showDialog(title, message);
    }

    // ------------------------------------------------------------------ 工具

    private static boolean isGzip(File f) {
        try (InputStream in = new FileInputStream(f)) {
            int a = in.read();
            int b = in.read();
            return a == 0x1f && b == 0x8b;
        } catch (Exception e) {
            return false;
        }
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
            name = (s == null || s.isEmpty()) ? "engine.tar.gz" : s.substring(s.lastIndexOf('/') + 1);
        }
        return name;
    }

    private static String msgOf(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.toString() : m;
    }

    private static String tail(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= 1200 ? t : t.substring(t.length() - 1200);
    }

    private static String mb(long b) {
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    private boolean stLost(String st) {
        return st != null && (st.contains("root 会话不可用") || st.contains("root 会话已断开")
                || st.contains("写入 root 会话失败"));
    }

    private void showDialog(String title, String text) {
        if (isFinishing() || isDestroyed()) return;
        TextView tv = new TextView(this);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(12);
        tv.setTextColor(0xFF16211C);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(dp(3), 1f);
        int pad = dp(16);
        tv.setPadding(pad, dp(12), pad, pad);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(tv)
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
