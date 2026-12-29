package com.zeeload.app;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 一个常驻的 root shell（通过 Magisk 的 su）。
 * 所有命令都串行执行，用 echo 标记切分每条命令的输出。
 */
final class RootShell {

    private static final String MARK_BEGIN = "__ZL_B__";
    private static final String MARK_END = "__ZL_E__";
    private static final String MARK_EOF = "__ZL_EOF__";

    private Process process;
    private BufferedWriter writer;
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private volatile boolean alive = false;
    private volatile String lastError = "";

    String lastError() {
        return lastError;
    }

    /** 启动 root shell 并验证身份。首次调用时 Magisk 可能会弹出授权框。 */
    synchronized boolean start(long timeoutMs) {
        if (alive) return true;
        lastError = "";
        // Android 应用的 PATH 里找不到 su，必须用绝对路径；兼容不同 Magisk 版本的安装位置
        String[] candidates = {"/system/bin/su", "/debug_ramdisk/su", "/sbin/su", "su"};
        StringBuilder errs = new StringBuilder();
        for (String c : candidates) {
            try {
                process = new ProcessBuilder(c).redirectErrorStream(true).start();
                break;
            } catch (Exception e) {
                if (errs.length() > 0) errs.append("; ");
                errs.append(c).append(" -> ").append(e.getMessage());
            }
        }
        if (process == null) {
            lastError = "无法启动 su：" + errs;
            return false;
        }
        writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        queue.offer(line);
                    }
                } catch (Exception ignored) {
                } finally {
                    queue.offer(MARK_EOF);
                }
            }
        }, "zeeload-root-reader");
        reader.setDaemon(true);
        reader.start();
        alive = true;
        String id = exec("id -u", Math.max(4000, timeoutMs));
        if (!"0".equals(id.trim())) {
            lastError = "su 输出：" + id.replace("\n", " | ").trim();
            close();
            return false;
        }
        return true;
    }

    synchronized boolean isAlive() {
        return alive;
    }

    /** 执行一条命令，返回合并了 stdout/stderr 的输出文本。 */
    synchronized String exec(String cmd, long timeoutMs) {
        if (!alive || writer == null) return "错误：root 会话不可用";
        queue.clear();
        try {
            writer.write("echo " + MARK_BEGIN + "; " + cmd + " 2>&1; echo " + MARK_END + "$?\n");
            writer.flush();
        } catch (IOException e) {
            close();
            return "错误：写入 root 会话失败";
        }
        StringBuilder sb = new StringBuilder();
        boolean started = false;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                sb.append("\n[命令执行超时]");
                break;
            }
            String line;
            try {
                line = queue.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (line == null) {
                sb.append("\n[命令执行超时]");
                break;
            }
            if (line.contains(MARK_EOF)) {
                sb.append("\n[root 会话已断开，可能未授权 root]");
                alive = false;
                break;
            }
            if (line.contains(MARK_END)) {
                break;
            }
            int bi = line.indexOf(MARK_BEGIN);
            if (bi >= 0) {
                started = true;
                line = line.substring(bi + MARK_BEGIN.length());
                if (line.isEmpty()) continue;
            }
            if (!started) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    synchronized void close() {
        alive = false;
        try {
            if (writer != null) writer.close();
        } catch (Exception ignored) {
        }
        try {
            if (process != null) process.destroy();
        } catch (Exception ignored) {
        }
        writer = null;
        process = null;
        queue.offer(MARK_EOF);
    }
}
