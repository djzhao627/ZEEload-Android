package com.zeeload.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;

/**
 * 极简 ContentProvider：把 App 私有目录里的导出包（日志包 export.zip / 抓包 export capture.zip）
 * 以 content:// 形式临时授权给「分享」目标（微信/QQ/邮件等），
 * 等价于 FileProvider 的最小实现，避免引入 AndroidX。
 */
public class LogProvider extends ContentProvider {

    public static final String AUTHORITY = "com.zeeload.app.logs";
    public static final String NAME = "zeeload-logs.zip";
    public static final String CAPTURE_PATH = "capture.zip";

    public static Uri uri() {
        return Uri.parse("content://" + AUTHORITY + "/" + NAME);
    }

    /** 抓包导出包：content://com.zeeload.app.logs/capture.zip（实际文件 files/capture.zip）。 */
    public static Uri captureUri() {
        return Uri.parse("content://" + AUTHORITY + "/" + CAPTURE_PATH);
    }

    private boolean isCapture(Uri uri) {
        return uri != null && ("/" + CAPTURE_PATH).equals(uri.getPath());
    }

    private File file(Uri uri) {
        if (isCapture(uri)) return new File(getContext().getFilesDir(), "capture.zip");
        return new File(getContext().getFilesDir(), "export.zip");
    }

    private String displayName(Uri uri) {
        if (!isCapture(uri)) return NAME;
        // 抓包导出后会把真实文件名（zeeload-capture-<stamp>.zip）写入 capture-name.txt
        File nf = new File(getContext().getFilesDir(), "capture-name.txt");
        if (nf.isFile()) {
            try (FileInputStream in = new FileInputStream(nf)) {
                byte[] buf = new byte[(int) Math.min(nf.length(), 256)];
                int n = in.read(buf);
                if (n > 0) {
                    String s = new String(buf, 0, n, "UTF-8").trim();
                    if (s.length() > 0 && s.length() < 200 && !s.contains("/") && !s.contains("\n")) return s;
                }
            } catch (Exception ignored) {
            }
        }
        return "zeeload-capture.zip";
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = file(uri);
        if (!f.isFile()) throw new FileNotFoundException(f.getName() + " 不存在");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        File f = file(uri);
        String name = displayName(uri);
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = name;
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        c.addRow(row);
        return c;
    }

    @Override
    public String getType(Uri uri) {
        return "application/zip";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
