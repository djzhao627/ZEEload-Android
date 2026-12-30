package com.zeeload.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抓包页：独立于侧载劫持的「抓包模式」。
 * 底层：/data/local/zeeload/bin/zeeload capture ...（独立端口 18081 / 独立 state / 独立数据目录）
 * 页面只负责：启停/暂停/继续、展示 requests.jsonl 里的请求列表、查看详情与正文、导出分享、历史记录。
 */
public class CaptureActivity extends Activity {

    private static final String ZEELOAD = "/data/local/zeeload/bin/zeeload";
    private static final String ENV_MITM = "/data/local/zeeload/rootfs/opt/zeeload/venv/bin/mitmdump";
    private static final String CAP_ADDON = "/data/local/zeeload/rootfs/opt/zeeload/addon/capture_log.py";
    private static final String CAP_ROOT = "/data/local/zeeload/rootfs/opt/zeeload/capture";
    private static final int MAX_ITEMS = 3000;
    private static final int TAIL_LIMIT = 200;
    private static final int BODY_PREVIEW_BYTES = 6000;

    private static final Pattern P_STAMP = Pattern.compile("stamp=([0-9]{8}-[0-9]{6})");
    private static final Pattern P_COUNT = Pattern.compile("已抓取：([0-9]+)");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final RootShell root = new RootShell();

    private View dot;
    private TextView tvCapStatus, tvCapHint, tvCapStats, tvCapEmpty, btnBack, btnCapLog;
    private TextView btnCapStart, btnCapPause, btnCapStop, btnCapExport, btnCapHistory;
    private EditText etCapClient, etCapFilter;
    private CheckBox cbCapHttp;
    private ListView lvFlows;
    private FlowAdapter adapter;
    private SharedPreferences sp;

    private boolean rootOk = false;
    private boolean envOk = false;
    private boolean busy = false;
    private boolean resumed = false;
    private boolean pollQueued = false;
    private boolean pollInFlight = false;
    private boolean running = false;
    private boolean paused = false;

    private volatile String currentStamp = "";
    private volatile boolean wantTail = false;
    private volatile int shownLines = 0;

    private String lastStamp = "";
    private String filterText = "";
    private StatusInfo lastInfo = null;

    private final List<FlowItem> allItems = new ArrayList<>();
    private final List<FlowItem> shown = new ArrayList<>();

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_capture);

        dot = findViewById(R.id.dot);
        tvCapStatus = findViewById(R.id.tvCapStatus);
        tvCapHint = findViewById(R.id.tvCapHint);
        tvCapStats = findViewById(R.id.tvCapStats);
        tvCapEmpty = findViewById(R.id.tvCapEmpty);
        btnBack = findViewById(R.id.btnBack);
        btnCapLog = findViewById(R.id.btnCapLog);
        btnCapStart = findViewById(R.id.btnCapStart);
        btnCapPause = findViewById(R.id.btnCapPause);
        btnCapStop = findViewById(R.id.btnCapStop);
        btnCapExport = findViewById(R.id.btnCapExport);
        btnCapHistory = findViewById(R.id.btnCapHistory);
        etCapClient = findViewById(R.id.etCapClient);
        etCapFilter = findViewById(R.id.etCapFilter);
        cbCapHttp = findViewById(R.id.cbCapHttp);
        lvFlows = findViewById(R.id.lvFlows);

        sp = getSharedPreferences("zeeload", MODE_PRIVATE);
        etCapClient.setText(sp.getString("cap_client", sp.getString("client", "")));
        cbCapHttp.setChecked(sp.getBoolean("cap_http", true));

        adapter = new FlowAdapter();
        lvFlows.setAdapter(adapter);
        lvFlows.setEmptyView(tvCapEmpty);
        lvFlows.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < shown.size()) {
                    loadDetail(shown.get(position));
                }
            }
        });

        etCapFilter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                filterText = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                applyFilter(false);
            }
        });

        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        btnCapLog.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showProxyLog(); }
        });
        btnCapStart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doStart(); }
        });
        btnCapPause.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doPauseToggle(); }
        });
        btnCapStop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doStop(); }
        });
        btnCapExport.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doExport(""); }
        });
        btnCapHistory.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHistory(); }
        });

        updateButtons();
        initRoot();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        schedulePoll(150);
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

    // ------------------------------------------------------------------ root / 同步内置组件

    private void initRoot() {
        rootOk = false;
        envOk = false;
        setDotColor(R.color.status_warn);
        tvCapStatus.setText("正在请求 root 权限…");
        tvCapHint.setText("如弹出 Magisk 超级用户请求，请点「允许」。");
        tvCapStats.setText("");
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
                            tvCapStatus.setText("未获得 root 权限");
                            tvCapHint.setText("请在 Magisk 超级用户列表里允许「极载 ZEEload」，然后重新打开本页面。");
                            tvCapStats.setText(root.lastError());
                            updateButtons();
                        }
                    });
                    return;
                }
                syncAssets();
                String r = root.exec(syncCmd() + "; test -x " + ZEELOAD + " && test -x " + ENV_MITM
                        + " && test -f " + CAP_ADDON + " && echo ENV_OK", 25000);
                final boolean env = r.contains("ENV_OK");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        rootOk = true;
                        envOk = env;
                        if (!env) {
                            setDotColor(R.color.status_err);
                            tvCapStatus.setText("运行环境未就绪");
                            tvCapHint.setText("找不到平板上的 chroot 引擎（mitmproxy / 抓包 addon）。请回主页点标题栏「环境」检测并一键部署引擎。");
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
        tvCapStatus.setText("root 会话断开，正在重连…");
        tvCapHint.setText("");
        updateButtons();
        initRoot();
    }

    private boolean stLost(String st) {
        return st != null && (st.contains("root 会话不可用") || st.contains("root 会话已断开")
                || st.contains("写入 root 会话失败"));
    }

    /** 把 APK 内置的 capture_log.py 与引擎脚本释放到私有目录。 */
    private void syncAssets() {
        copyAsset("capture_log.py", "capture_log.py");
        copyAsset("zeeload.sh", "zeeload.sh");
    }

    private void copyAsset(String asset, String name) {
        File dst = new File(getFilesDir(), name);
        try (InputStream in = getAssets().open(asset); OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (Exception ignored) {
        }
    }

    /** 仅当内容不同才覆盖 chroot 里的抓包 addon 与引擎脚本（装新 APK 即自动升级）。 */
    private String syncCmd() {
        String fd = getFilesDir().getAbsolutePath();
        StringBuilder sb = new StringBuilder();
        sb.append(syncOne(fd + "/capture_log.py", CAP_ADDON, "644", "ADDON"));
        sb.append("; ");
        sb.append(syncOne(fd + "/zeeload.sh", ZEELOAD, "755", "ENGINE"));
        return sb.toString();
    }

    private static String syncOne(String src, String dst, String mode, String tag) {
        return "if [ -r '" + src + "' ] && [ -s '" + src + "' ]; then "
                + "a=$(sha256sum '" + src + "' 2>/dev/null | cut -d' ' -f1); "
                + "b=$(sha256sum '" + dst + "' 2>/dev/null | cut -d' ' -f1); "
                + "if [ \"$a\" != \"$b\" ]; then cat '" + src + "' > '" + dst + "' && chmod " + mode + " '" + dst + "' "
                + "&& echo " + tag + "_UPDATED || echo " + tag + "_SYNC_FAILED; fi; fi";
    }

    // ------------------------------------------------------------------ 轮询

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            pollQueued = false;
            if (!resumed || pollInFlight || busy || !rootOk) return;
            pollInFlight = true;
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    final String st = root.exec(ZEELOAD + " capture status", 10000);
                    final StatusInfo info = parseStatus(st);
                    final String fetchStamp = currentStamp;
                    String tailOut = "";
                    boolean fetched = false;
                    if (!fetchStamp.isEmpty() && fetchStamp.equals(info.stamp) && (info.running || wantTail)) {
                        tailOut = root.exec(tailCmd(fetchStamp, shownLines), 10000);
                        fetched = true;
                    }
                    final String ftail = tailOut;
                    final boolean ffetched = fetched;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            pollInFlight = false;
                            if (isFinishing() || isDestroyed()) return;
                            if (stLost(st)) {
                                handleRootLost();
                                return;
                            }
                            if (!busy) {
                                boolean stampChanged = applyStatus(info);
                                if (!stampChanged) consumeTail(info, ffetched, ftail);
                            }
                            schedulePoll(300);
                        }
                    });
                }
            });
        }
    };

    private void schedulePoll(long delayMs) {
        if (!resumed || !rootOk || pollQueued || pollInFlight || busy) return;
        pollQueued = true;
        ui.postDelayed(pollTask, delayMs);
    }

    private String tailCmd(String stamp, int fromLine) {
        if (!stamp.matches("[0-9]{8}-[0-9]{6}")) return "true";
        int from = Math.max(0, fromLine) + 1;
        return "f=" + CAP_ROOT + "/" + stamp + "/requests.jsonl; [ -f \"$f\" ] && tail -n +" + from
                + " \"$f\" | head -n " + TAIL_LIMIT;
    }

    private static StatusInfo parseStatus(String st) {
        StatusInfo si = new StatusInfo();
        if (st == null) return si;
        for (String line : st.split("\n")) {
            String t = line.trim();
            if (t.startsWith("抓包会话：")) {
                si.running = t.contains("运行中") || t.contains("已暂停");
                si.paused = t.contains("已暂停");
                si.stamp = stampOf(t);
            } else if (t.startsWith("上次会话：")) {
                if (si.stamp.isEmpty()) si.stamp = stampOf(t);
                int k = t.indexOf("已抓取：");
                if (k >= 0) {
                    si.hasStats = true;
                    si.statsLine = t.substring(k);
                }
            } else if (t.startsWith("已抓取：")) {
                si.hasStats = true;
                si.statsLine = t;
            }
        }
        if (si.hasStats) {
            Matcher m = P_COUNT.matcher(si.statsLine);
            if (m.find()) {
                try {
                    si.total = Long.parseLong(m.group(1));
                } catch (Exception ignored) {
                }
            }
        }
        return si;
    }

    private static String stampOf(String text) {
        Matcher m = P_STAMP.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    /** 刷新界面状态；返回是否切换了抓包会话（切换时清空列表，等下一轮拉取）。 */
    private boolean applyStatus(StatusInfo info) {
        running = info.running;
        paused = info.paused;
        lastInfo = info;
        if (!info.stamp.isEmpty()) lastStamp = info.stamp;

        boolean stampChanged = false;
        if (!info.stamp.isEmpty() && !info.stamp.equals(currentStamp)) {
            currentStamp = info.stamp;
            resetList(info.total);
            stampChanged = true;
        }

        if (running && paused) {
            setDotColor(R.color.status_warn);
            tvCapStatus.setText("抓包已暂停");
            tvCapHint.setText("记录已暂停：代理仍在运行，车机网络不受影响；点「继续」恢复记录。");
        } else if (running) {
            setDotColor(R.color.status_run);
            tvCapStatus.setText("抓包进行中");
            tvCapHint.setText("车机连上本平板热点后，正常使用各应用即可；列表实时刷新，点任意一条看请求/响应详情。");
        } else {
            setDotColor(R.color.status_idle);
            tvCapStatus.setText("空闲");
            if (!rootOk) {
                tvCapHint.setText("");
            } else if (!envOk) {
                tvCapHint.setText("运行环境未就绪：请回主页点标题栏「环境」检测并一键部署引擎。");
            } else {
                tvCapHint.setText("点「开始抓包」，再让车机连上本平板热点并正常使用应用。抓包与侧载劫持互斥。");
            }
        }
        btnCapPause.setText(paused ? "继续" : "暂停");
        updateStats();
        updateButtons();
        return stampChanged;
    }

    private void resetList(long total) {
        allItems.clear();
        shown.clear();
        adapter.notifyDataSetChanged();
        shownLines = total > TAIL_LIMIT ? (int) (total - TAIL_LIMIT) : 0;
        wantTail = true;
        updateStats();
    }

    private void consumeTail(StatusInfo info, boolean fetched, String tailOut) {
        if (!fetched) return;
        boolean added = false;
        if (tailOut != null && !tailOut.isEmpty()) {
            // 只有正在抓包时才跟随末尾滚动；查看历史会话时保持从顶部开始
            boolean atBottom = info.running;
            if (atBottom && !shown.isEmpty()) {
                int lastVisible = lvFlows.getLastVisiblePosition();
                atBottom = lastVisible >= shown.size() - 2;
            }
            int counted = 0;
            for (String line : tailOut.split("\n")) {
                if (line.isEmpty()) continue;
                counted++;
                FlowItem it = parseFlow(line, currentStamp);
                if (it != null) {
                    allItems.add(it);
                    added = true;
                }
            }
            shownLines += counted;
            if (allItems.size() > MAX_ITEMS) {
                allItems.subList(0, allItems.size() - MAX_ITEMS).clear();
            }
            if (added) {
                applyFilter(atBottom);
            }
        }
        if (!info.running) wantTail = false;
        updateStats();
    }

    private static FlowItem parseFlow(String line, String stamp) {
        try {
            JSONObject o = new JSONObject(line);
            FlowItem it = new FlowItem();
            it.stamp = stamp;
            it.raw = o;
            it.id = o.optInt("id", 0);
            it.t = o.optDouble("t", 0);
            it.method = o.optString("method", "");
            it.host = o.optString("host", "");
            it.path = o.optString("path", "");
            it.url = o.optString("url", "");
            it.hasStatus = o.has("status") && !o.isNull("status");
            it.status = o.optInt("status", 0);
            it.error = o.optString("error", "");
            it.durationMs = o.optDouble("duration_ms", 0);
            it.client = o.optString("client", "");
            it.reqBodySize = o.optLong("req_body_size", 0);
            it.respBodySize = o.optLong("resp_body_size", 0);
            it.reqBodyTrunc = o.optBoolean("req_body_truncated", false);
            it.respBodyTrunc = o.optBoolean("resp_body_truncated", false);
            it.reqBodyFile = o.isNull("req_body_file") ? "" : o.optString("req_body_file", "");
            it.respBodyFile = o.isNull("resp_body_file") ? "" : o.optString("resp_body_file", "");
            return it;
        } catch (Exception e) {
            return null;
        }
    }

    private void applyFilter(boolean scrollToBottom) {
        shown.clear();
        String[] tokens = filterText.isEmpty() ? new String[0] : filterText.split("\\s+");
        for (FlowItem it : allItems) {
            if (tokens.length == 0 || it.matches(tokens)) shown.add(it);
        }
        adapter.notifyDataSetChanged();
        updateStats();
        if (scrollToBottom && !shown.isEmpty() && filterText.isEmpty()) {
            lvFlows.post(new Runnable() {
                @Override
                public void run() {
                    lvFlows.setSelection(shown.size() - 1);
                }
            });
        }
    }

    private void updateStats() {
        StringBuilder sb = new StringBuilder();
        if (lastInfo != null && !lastInfo.stamp.isEmpty()) {
            sb.append("会话 ").append(lastInfo.stamp);
        }
        if (lastInfo != null && lastInfo.hasStats) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(lastInfo.statsLine);
        }
        if (!filterText.isEmpty()) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append("筛选命中 ").append(shown.size()).append(" 条");
        } else if (lastInfo != null && lastInfo.total > 0 && allItems.size() < lastInfo.total) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append("界面显示最近 ").append(allItems.size()).append(" 条（导出含全部）");
        }
        tvCapStats.setText(sb.toString());
    }

    // ------------------------------------------------------------------ 按钮状态

    private void updateButtons() {
        boolean capStart = rootOk && envOk && !busy && !running;
        boolean capPause = rootOk && !busy && running;
        boolean canExport = rootOk && !busy && (!currentStamp.isEmpty() || !lastStamp.isEmpty());
        boolean canHistory = rootOk && !busy;
        boolean canLog = rootOk && !busy;
        setEnabled(btnCapStart, capStart);
        setEnabled(btnCapPause, capPause);
        setEnabled(btnCapStop, capPause);
        setEnabled(btnCapExport, canExport);
        setEnabled(btnCapHistory, canHistory);
        setEnabled(btnCapLog, canLog);
        btnBack.setAlpha(1f);
    }

    private void setEnabled(TextView v, boolean on) {
        v.setEnabled(on);
        v.setAlpha(on ? 1f : 0.42f);
    }

    private void setDotColor(int colorRes) {
        GradientDrawable g = (GradientDrawable) dot.getBackground().mutate();
        g.setColor(getResources().getColor(colorRes, getTheme()));
        dot.setBackground(g);
    }

    // ------------------------------------------------------------------ 动作：开始 / 暂停 / 停止

    private void doStart() {
        if (!rootOk || !envOk || busy) return;
        String ip = etCapClient.getText().toString().trim();
        if (!ip.isEmpty() && !isValidIpv4(ip)) {
            toast("车机 IP 格式不对，应类似 192.168.198.177");
            return;
        }
        sp.edit().putString("cap_client", ip).putBoolean("cap_http", cbCapHttp.isChecked()).apply();
        StringBuilder cmd = new StringBuilder(ZEELOAD).append(" capture start");
        if (!ip.isEmpty()) cmd.append(" --client '").append(ip).append("'");
        if (!cbCapHttp.isChecked()) cmd.append(" --no-http");
        final String c = cmd.toString();

        busy = true;
        setDotColor(R.color.status_warn);
        tvCapStatus.setText("正在启动抓包…");
        tvCapHint.setText("正在同步抓包组件、启动 mitmproxy 并下发转发规则，请稍候。");
        updateButtons();

        exec.execute(new Runnable() {
            @Override
            public void run() {
                syncAssets();
                String sync = root.exec(syncCmd(), 20000);
                String pre = (sync.contains("ADDON_SYNC_FAILED") || sync.contains("ENGINE_SYNC_FAILED"))
                        ? "[warn] 内置抓包组件同步失败，本次沿用平板上的旧版本\n" : "";
                final String out = pre + root.exec(c, 90000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        boolean ok = out.contains("[ok] 抓包代理已监听") && !out.contains("错误：")
                                && !out.contains("超时") && !out.contains("会话已断开") && !out.contains("启动失败");
                        if (!ok) {
                            setDotColor(R.color.status_err);
                            tvCapStatus.setText("启动抓包失败");
                            tvCapHint.setText(firstError(out));
                            showDialog("启动抓包失败", out);
                        } else {
                            running = true;
                            paused = false;
                            wantTail = true;
                            setDotColor(R.color.status_run);
                            tvCapStatus.setText("抓包进行中");
                            tvCapHint.setText("车机连上本平板热点后，正常使用各应用即可；列表实时刷新，点任意一条看详情。");
                            updateButtons();
                        }
                        schedulePoll(300);
                    }
                });
            }
        });
    }

    private void doPauseToggle() {
        if (!rootOk || busy || !running) return;
        final boolean toResume = paused;
        busy = true;
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " capture " + (toResume ? "resume" : "pause"), 15000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (out.contains("错误：")) {
                            toast(firstError(out));
                        } else {
                            paused = !toResume;
                            toast(paused ? "已暂停记录（网络不中断）" : "已继续记录");
                        }
                        updateButtons();
                        schedulePoll(150);
                    }
                });
            }
        });
    }

    private void doStop() {
        if (!rootOk || busy || !running) return;
        busy = true;
        setDotColor(R.color.status_warn);
        tvCapStatus.setText("正在停止抓包…");
        tvCapHint.setText("正在停止抓包代理、卸载转发规则并恢复网络。");
        updateButtons();
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " capture stop", 30000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (out.contains("错误：")) {
                            showDialog("停止抓包时出错", out);
                        } else {
                            toast("抓包已停止，网络已恢复；数据仍保留，可继续查看或导出");
                        }
                        wantTail = true;
                        updateButtons();
                        schedulePoll(200);
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ 详情

    private void loadDetail(final FlowItem f) {
        toast("正在读取详情…");
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String reqText = readBodyText(f.stamp, f.reqBodyFile);
                final String respText = readBodyText(f.stamp, f.respBodyFile);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        showDetailDialog(f, reqText, respText);
                    }
                });
            }
        });
    }

    /** 通过引擎读取正文文件并解码为文本；二进制返回提示文字。 */
    private String readBodyText(String stamp, String rel) {
        if (stamp == null || rel == null || rel.isEmpty()) return null;
        if (!rel.startsWith("bodies/") || rel.contains("..")) return null;
        String out = root.exec(ZEELOAD + " capture body '" + stamp + "' '" + rel + "' " + BODY_PREVIEW_BYTES, 20000);
        if (out == null) return null;
        if (out.contains("错误：")) return null;
        StringBuilder b64 = new StringBuilder();
        for (int i = 0; i < out.length(); i++) {
            char ch = out.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '+' || ch == '/' || ch == '=') {
                b64.append(ch);
            }
        }
        if (b64.length() == 0) return "";
        byte[] data;
        try {
            data = Base64.decode(b64.toString(), Base64.DEFAULT);
        } catch (Exception e) {
            return null;
        }
        if (data.length == 0) return "";
        String s = new String(data, StandardCharsets.UTF_8);
        int n = Math.min(s.length(), 2000);
        int bad = 0;
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (ch == 0 || (ch < 9) || (ch > 13 && ch < 32)) bad++;
        }
        if (bad > Math.max(2, n / 20)) {
            return "[二进制数据 " + humanSize(data.length) + "，不在界面展示；完整内容见导出包]";
        }
        return s;
    }

    private void showDetailDialog(final FlowItem f, String reqText, String respText) {
        if (isFinishing()) return;
        StringBuilder sb = new StringBuilder();
        sb.append("#").append(f.id).append("  ").append(f.method).append("  ").append(f.url).append("\n");
        if (f.hasStatus) {
            sb.append("状态 ").append(f.status).append(" ").append(f.raw.optString("reason", "")).append("\n");
        } else {
            sb.append("请求失败：").append(f.error).append("\n");
        }
        sb.append("时间 ").append(fmtTime(f.t)).append("   耗时 ").append(fmtMillis(f.durationMs));
        if (!f.client.isEmpty()) sb.append("   来源 ").append(f.client);
        sb.append("\n");

        sb.append("\n── 请求头 ──\n").append(headersText(f.raw.optJSONArray("req_headers")));
        if (f.reqBodySize > 0) {
            sb.append("\n── 请求体（").append(humanSize(f.reqBodySize));
            if (f.reqBodyTrunc) sb.append("，超出上限已截断");
            sb.append("）──\n");
            if (!f.reqBodyFile.isEmpty()) {
                sb.append(reqText == null ? "（读取失败）" : clip(reqText, 8000));
                if (f.reqBodySize > BODY_PREVIEW_BYTES) sb.append("\n…（仅预览前 6 KB，完整正文见导出包）");
            } else {
                sb.append("（未保存正文）");
            }
        }

        sb.append("\n\n── 响应头 ──\n").append(headersText(f.raw.optJSONArray("resp_headers")));
        if (f.respBodySize > 0) {
            sb.append("\n── 响应体（").append(humanSize(f.respBodySize));
            if (f.respBodyTrunc) sb.append("，超出上限已截断");
            sb.append("）──\n");
            if (!f.respBodyFile.isEmpty()) {
                sb.append(respText == null ? "（读取失败）" : clip(respText, 8000));
                if (f.respBodySize > BODY_PREVIEW_BYTES) sb.append("\n…（仅预览前 6 KB，完整正文见导出包）");
            } else {
                sb.append("（未保存正文）");
            }
        }
        if (!f.error.isEmpty() && f.hasStatus) sb.append("\n错误信息：").append(f.error);

        final String full = sb.toString();
        TextView tv = new TextView(this);
        tv.setText(full);
        tv.setTextSize(11);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFF16211C);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(dp(2), 1f);
        int pad = dp(14);
        tv.setPadding(pad, dp(10), pad, pad);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("请求详情")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("抓包详情", full));
                        toast("已复制到剪贴板");
                    }
                })
                .create();
        d.show();
        Window win = d.getWindow();
        if (win != null) {
            int w = Math.min(dp(680), (int) (getResources().getDisplayMetrics().widthPixels * 0.84f));
            win.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private static String headersText(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "（无）";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONArray p = arr.optJSONArray(i);
            if (p == null || p.length() < 2) continue;
            if (sb.length() > 0) sb.append("\n");
            sb.append(p.optString(0)).append(": ").append(p.optString(1));
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ------------------------------------------------------------------ 导出 / 历史 / 日志

    private void doExport(final String wantedStamp) {
        if (!rootOk || busy) return;
        busy = true;
        updateButtons();
        toast("正在打包抓包数据…");
        final String stamp = wantedStamp == null ? "" : wantedStamp;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                String cmd = ZEELOAD + " capture export" + (stamp.isEmpty() ? "" : " '" + stamp + "'");
                String out = root.exec(cmd, 180000);
                String path = null;
                for (String line : out.split("\n")) {
                    int i = line.indexOf("抓包导出包已生成：");
                    if (i >= 0) {
                        path = line.substring(i + "抓包导出包已生成：".length()).trim();
                        break;
                    }
                }
                boolean copied = false;
                if (path != null && !path.isEmpty()) {
                    String dst = getFilesDir().getAbsolutePath() + "/capture.zip";
                    int uid = android.os.Process.myUid();
                    String c = "cp '" + path + "' '" + dst + "' && chown " + uid + ":" + uid + " '" + dst
                            + "' && chmod 600 '" + dst + "' && (restorecon '" + dst + "' 2>/dev/null || true)"
                            + " && echo ZL_COPY_OK";
                    String r = root.exec(c, 30000);
                    File pf = new File(getFilesDir(), "capture.zip");
                    copied = r.contains("ZL_COPY_OK") && pf.isFile() && pf.length() > 0 && pf.canRead();
                    // 记录展示用文件名
                    try (FileOutputStream fos = new FileOutputStream(new File(getFilesDir(), "capture-name.txt"))) {
                        int slash = path.lastIndexOf('/');
                        String base = slash >= 0 ? path.substring(slash + 1) : path;
                        fos.write(base.getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {
                    }
                }
                final String fpath = path;
                final boolean fcopied = copied;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        updateButtons();
                        if (fpath == null || fpath.isEmpty()) {
                            showDialog("导出抓包失败", out);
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
        String msg = "抓包数据已导出：\n" + path + "\n\n"
                + "压缩包内含：\n"
                + "· capture.har —— 可导入 Chrome DevTools（F12 → Network → 导入 HAR）\n"
                + "· capture.jsonl —— 原始记录（一行一个请求，含完整头信息）\n"
                + "· bodies/ —— 请求与响应正文\n"
                + "· ws.jsonl —— WebSocket 消息\n"
                + "· README.txt / meta.txt\n\n"
                + "也可以在 文件管理 → 内部存储 → zeeload → capture-export 里找到。";
        if (!canShare) {
            msg += "\n\n当前无法调用系统分享，请到上述目录手动取文件。";
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("抓包已导出").setMessage(msg);
        if (canShare) {
            b.setPositiveButton("分享", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) { shareCapture(); }
            }).setNegativeButton("关闭", null);
        } else {
            b.setPositiveButton("好", null);
        }
        b.show();
    }

    private void shareCapture() {
        File f = new File(getFilesDir(), "capture.zip");
        if (!f.isFile() || f.length() == 0) {
            toast("找不到抓包导出包，请重新导出");
            return;
        }
        Intent it = new Intent(Intent.ACTION_SEND);
        it.setType("application/zip");
        it.putExtra(Intent.EXTRA_STREAM, LogProvider.captureUri());
        it.putExtra(Intent.EXTRA_SUBJECT, "极载 ZEEload 抓包数据");
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(it, "分享抓包数据"));
        } catch (Exception e) {
            toast("没有可用的分享目标，可到 /sdcard/zeeload/capture-export 手动取文件");
        }
    }

    private void showHistory() {
        if (!rootOk || busy) return;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " capture list", 15000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        final List<String> stamps = new ArrayList<>();
                        final List<String> labels = new ArrayList<>();
                        if (out != null) {
                            for (String line : out.split("\n")) {
                                String t = line.trim();
                                if (t.isEmpty() || !t.matches("^[0-9]{8}-[0-9]{6}\\t.*")) continue;
                                String[] parts = t.split("\t");
                                stamps.add(parts[0]);
                                StringBuilder sb = new StringBuilder(parts[0]);
                                for (int i = 1; i < parts.length; i++) sb.append("  ·  ").append(parts[i]);
                                labels.add(sb.toString());
                            }
                        }
                        if (labels.isEmpty()) {
                            toast("还没有历史抓包记录");
                            return;
                        }
                        String[] arr = labels.toArray(new String[0]);
                        new AlertDialog.Builder(CaptureActivity.this)
                                .setTitle("历史抓包（点一项导出）")
                                .setItems(arr, new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog, int which) {
                                        doExport(stamps.get(which));
                                    }
                                })
                                .setNegativeButton("关闭", null)
                                .show();
                    }
                });
            }
        });
    }

    private void showProxyLog() {
        if (!rootOk || busy) return;
        exec.execute(new Runnable() {
            @Override
            public void run() {
                final String out = root.exec(ZEELOAD + " capture log 120", 15000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        showDialog("抓包代理日志", out);
                    }
                });
            }
        });
    }

    // ------------------------------------------------------------------ 列表适配器 / 模型

    private static final class FlowItem {
        String stamp = "";
        JSONObject raw;
        int id;
        double t;
        String method = "", host = "", path = "", url = "", error = "", client = "";
        boolean hasStatus;
        int status;
        double durationMs;
        long reqBodySize, respBodySize;
        boolean reqBodyTrunc, respBodyTrunc;
        String reqBodyFile = "", respBodyFile = "";

        String statusText() {
            return hasStatus ? String.valueOf(status) : "ERR";
        }

        String haystack() {
            return (method + " " + host + " " + path + " " + url + " " + statusText() + " " + error
                    + " " + client).toLowerCase(Locale.US);
        }

        boolean matches(String[] tokens) {
            String h = haystack();
            for (String tk : tokens) {
                if (!h.contains(tk)) return false;
            }
            return true;
        }

        String topLine() {
            return "#" + id + "  " + statusText() + "  " + method + "  " + (host.isEmpty() ? url : host);
        }

        String subLine() {
            StringBuilder sb = new StringBuilder();
            sb.append(path == null || path.isEmpty() ? "/" : path);
            sb.append("  ·  ").append(humanSize(respBodySize));
            if (durationMs > 0) sb.append("  ·  ").append(fmtMillis(durationMs));
            if (t > 0) sb.append("  ·  ").append(fmtTime(t));
            if (!client.isEmpty()) sb.append("  ·  ").append(client);
            if (!error.isEmpty() && !hasStatus) sb.append("  ·  ").append(error);
            return sb.toString();
        }
    }

    private static final class StatusInfo {
        boolean running, paused, hasStats;
        String stamp = "", statsLine = "";
        long total;
    }

    private final class FlowAdapter extends BaseAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(CaptureActivity.this);

        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return shown.get(position).id; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            if (convertView == null) {
                convertView = inflater.inflate(R.layout.item_flow, parent, false);
                vh = new ViewHolder();
                vh.top = convertView.findViewById(R.id.tvFlowTop);
                vh.sub = convertView.findViewById(R.id.tvFlowSub);
                convertView.setTag(vh);
            } else {
                vh = (ViewHolder) convertView.getTag();
            }
            FlowItem f = shown.get(position);
            vh.top.setText(f.topLine());
            vh.sub.setText(f.subLine());
            int colorRes;
            if (!f.hasStatus || f.status >= 400) colorRes = R.color.danger;
            else if (f.status >= 200 && f.status < 400) colorRes = R.color.primary;
            else colorRes = R.color.text_primary;
            vh.top.setTextColor(getResources().getColor(colorRes, getTheme()));
            return convertView;
        }
    }

    private static final class ViewHolder {
        TextView top, sub;
    }

    // ------------------------------------------------------------------ 工具

    private static String fmtTime(double epochSec) {
        if (epochSec <= 0) return "";
        try {
            return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date((long) (epochSec * 1000)));
        } catch (Exception e) {
            return "";
        }
    }

    private static String fmtMillis(double ms) {
        if (ms < 1) return "<1 ms";
        if (ms < 1000) return Math.round(ms) + " ms";
        return String.format(Locale.US, "%.2f s", ms / 1000.0);
    }

    private static String humanSize(long n) {
        if (n < 1024) return n + " B";
        double v = n / 1024.0;
        if (v < 1024) return String.format(Locale.US, "%.1f KB", v);
        v /= 1024.0;
        if (v < 1024) return String.format(Locale.US, "%.2f MB", v);
        v /= 1024.0;
        return String.format(Locale.US, "%.2f GB", v);
    }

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
