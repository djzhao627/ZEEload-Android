package com.zeeload.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 引擎相关常量与公共动作：把 APK 内置的引擎脚本 / addon 释放并同步到平板。
 * 引擎本体（Ubuntu chroot + mitmproxy 12.3 的 venv）不随 APK 分发，
 * 由「环境检测」页在线下载或本地导入引擎包后解压到 /data/local/zeeload。
 */
final class EngineEnv {

    static final String BASE = "/data/local/zeeload";
    static final String ROOTFS = BASE + "/rootfs";
    static final String ZEELOAD = BASE + "/bin/zeeload";
    static final String ADDON_DIR = ROOTFS + "/opt/zeeload/addon";
    static final String ZEEK_ADDON = ADDON_DIR + "/zeekr_log.py";
    static final String CAP_ADDON = ADDON_DIR + "/capture_log.py";
    static final String MITM = ROOTFS + "/opt/zeeload/venv/bin/mitmdump";

    /** 引擎包在 GitHub Release 的下载地址（引擎包有独立 tag：engine-1.4）。 */
    static final String ENGINE_URL =
            "https://github.com/djzhao627/ZEEload-Android/releases/download/engine-1.4/zeeload-engine-arm64.tar.gz";
    static final String ENGINE_FILE = "zeeload-engine-arm64.tar.gz";

    private EngineEnv() {
    }

    /** 把 APK 内置的 zeekr_log.py / capture_log.py / zeeload.sh 释放到 App 私有目录。 */
    static void copyAssets(Context ctx) {
        copy(ctx, "zeekr_log.py", "zeekr_log.py");
        copy(ctx, "capture_log.py", "capture_log.py");
        copy(ctx, "zeeload.sh", "zeeload.sh");
    }

    private static void copy(Context ctx, String asset, String name) {
        File dst = new File(ctx.getFilesDir(), name);
        try (InputStream in = ctx.getAssets().open(asset);
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (Exception ignored) {
        }
    }

    /**
     * 生成一条 root 命令：确保目录存在，并仅在内容不同时把内置组件覆盖到 chroot（装新 APK 即自动升级）。
     * 输出标记：ADDON_UPDATED / ADDON_SAME / ADDON_SYNC_FAILED / ENGINE_UPDATED / ENGINE_SAME / ENGINE_SYNC_FAILED。
     */
    static String syncCmd(Context ctx) {
        String fd = ctx.getFilesDir().getAbsolutePath();
        StringBuilder sb = new StringBuilder();
        sb.append("mkdir -p '").append(BASE).append("/bin' '").append(ADDON_DIR)
                .append("' '").append(ROOTFS).append("/opt/zeeload/out' '")
                .append(ROOTFS).append("/opt/zeeload/apk' '")
                .append(ROOTFS).append("/opt/zeeload/mitm-config' 2>/dev/null; ");
        sb.append(syncOne(fd + "/zeekr_log.py", ZEEK_ADDON, "644", "ADDON"));
        sb.append("; ");
        sb.append(syncOne(fd + "/capture_log.py", CAP_ADDON, "644", "CAPADDON"));
        sb.append("; ");
        sb.append(syncOne(fd + "/zeeload.sh", ZEELOAD, "755", "ENGINE"));
        return sb.toString();
    }

    private static String syncOne(String src, String dst, String mode, String tag) {
        return "if [ -r '" + src + "' ] && [ -s '" + src + "' ]; then "
                + "a=$(sha256sum '" + src + "' 2>/dev/null | cut -d' ' -f1); "
                + "b=$(sha256sum '" + dst + "' 2>/dev/null | cut -d' ' -f1); "
                + "if [ \"$a\" != \"$b\" ]; then cat '" + src + "' > '" + dst + "' && chmod " + mode + " '" + dst + "' "
                + "&& echo " + tag + "_UPDATED || echo " + tag + "_SYNC_FAILED; else echo " + tag + "_SAME; fi; fi";
    }
}
