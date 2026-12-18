/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.touchhle.android;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * [诊断版] 把崩溃信息/日志落到用户不用 adb 也能拿到的地方：
 * - Java 未捕获异常：写 crash_java.txt
 * - 原生信号（Rust 侧 android_crash.rs）：写 crash_native.txt
 * - touchHLE 日志：Rust log.rs 已写 touchHLE_log.txt / touchHLE_log.prev.txt
 * - SDL 日志：SDL_log.c / SDL_android.c 写 sdl_log.txt
 * - 尽量再抓一份 logcat 到 logcat.txt
 * 每次启动把以上文件 + device_info.txt 复制到公共「下载/MoleWorldLogs/」（Android 10+ 用 MediaStore，无需权限）。
 */
public final class CrashLogManager {
    private static final String TAG = "touchHLE";
    private static final String EXPORT_DIR = "MoleWorldLogs";
    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);

    private CrashLogManager() {}

    public static void install(final Context context) {
        if (!sInstalled.compareAndSet(false, true)) {
            return;
        }
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    writeJavaCrash(appContext, thread, throwable);
                    exportLogsNow(appContext);
                } catch (Throwable ignored) {
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            }
        });
    }

    public static void startLogcatCapture(final Context context) {
        final File dir = getLogDir(context);
        if (dir == null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File current = new File(dir, "logcat.txt");
                File prev = new File(dir, "logcat.prev.txt");
                if (current.isFile() && !current.renameTo(prev)) {
                    // 改名失败就继续覆盖写
                }
                Process process = null;
                try {
                    process = new ProcessBuilder("/system/bin/logcat", "-v", "threadtime")
                            .redirectErrorStream(true)
                            .start();
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                    FileOutputStream out = new FileOutputStream(current, false);
                    String line;
                    long written = 0;
                    long cap = 4L * 1024 * 1024;
                    while ((line = reader.readLine()) != null) {
                        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
                        if (written + bytes.length > cap) {
                            break;
                        }
                        out.write(bytes);
                        written += bytes.length;
                    }
                    out.flush();
                    out.close();
                } catch (Throwable e) {
                    try {
                        FileOutputStream out = new FileOutputStream(new File(dir, "logcat_error.txt"), true);
                        out.write(("logcat capture failed: " + e + "\n").getBytes(StandardCharsets.UTF_8));
                        out.close();
                    } catch (Throwable ignored) {
                    }
                } finally {
                    if (process != null) {
                        process.destroy();
                    }
                }
            }
        }, "MoleLogcat");
        t.setDaemon(true);
        t.start();
    }

    public static void exportLogsAsync(final Context context, final boolean notify) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean exported = false;
                try {
                    exported = exportLogsNow(context.getApplicationContext());
                } catch (Throwable ignored) {
                }
                if (notify && exported) {
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Toast.makeText(context.getApplicationContext(),
                                        "日志已复制到 下载/" + EXPORT_DIR, Toast.LENGTH_SHORT).show();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            }
        }, "MoleLogExport");
        t.setDaemon(true);
        t.start();
    }

    private static File getLogDir(Context context) {
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            dir = context.getFilesDir();
        }
        if (dir != null && !dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static void writeJavaCrash(Context context, Thread thread, Throwable throwable) {
        File dir = getLogDir(context);
        if (dir == null) {
            return;
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("===== JAVA UNCAUGHT EXCEPTION =====");
        pw.println("time=" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()));
        pw.println("thread=" + thread.getName() + " id=" + thread.getId());
        pw.println("build=" + Build.MANUFACTURER + " " + Build.MODEL + " Android " + Build.VERSION.RELEASE
                + " SDK " + Build.VERSION.SDK_INT + " page_size=" + readPageSize());
        pw.println("throwable=" + throwable);
        throwable.printStackTrace(pw);
        pw.println("===== END JAVA UNCAUGHT EXCEPTION =====");
        pw.flush();
        byte[] data = sw.toString().getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(new File(dir, "crash_java.txt"), true)) {
            out.write(data);
            out.flush();
        } catch (Throwable ignored) {
        }
        Log.e(TAG, "Java uncaught exception on " + thread.getName(), throwable);
    }

    private static boolean exportLogsNow(Context context) {
        File dir = getLogDir(context);
        if (dir == null) {
            return false;
        }
        writeDeviceInfo(context, dir);
        boolean exported = false;
        String[] names = {
                "device_info.txt",
                "touchHLE_log.txt",
                "touchHLE_log.prev.txt",
                "sdl_log.txt",
                "logcat.txt",
                "logcat.prev.txt",
                "logcat_error.txt",
                "crash_native.txt",
                "crash_java.txt",
        };
        for (String name : names) {
            File f = new File(dir, name);
            if (!f.isFile()) {
                continue;
            }
            try {
                byte[] data = readAllBytes(f, 8 * 1024 * 1024);
                if (exportFile(context, name, data)) {
                    exported = true;
                }
            } catch (Throwable ignored) {
            }
        }
        // 原生侧兜底路径如果落在 cache 目录，也一并导出。
        File cache = context.getCacheDir();
        if (cache != null) {
            File f = new File(cache, "crash_native.txt");
            if (f.isFile()) {
                try {
                    byte[] data = readAllBytes(f, 8 * 1024 * 1024);
                    if (exportFile(context, "crash_native.txt", data)) {
                        exported = true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return exported;
    }

    private static byte[] readAllBytes(File file, int max) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                int remain = max - out.size();
                if (remain <= 0) {
                    break;
                }
                out.write(buf, 0, Math.min(n, remain));
            }
            return out.toByteArray();
        }
    }

    private static boolean exportFile(Context context, String name, byte[] data) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String relPath = Environment.DIRECTORY_DOWNLOADS + "/" + EXPORT_DIR + "/";
            String selection = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                    + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
            String[] args = new String[]{relPath, name};
            try {
                resolver.delete(collection, selection, args);
            } catch (Throwable ignored) {
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = null;
            try {
                uri = resolver.insert(collection, values);
                if (uri == null) {
                    return false;
                }
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) {
                        return false;
                    }
                    out.write(data);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                return true;
            } catch (Throwable e) {
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                return false;
            }
        }
        // Android 9 及以下：尝试写公共 Downloads（需要存储权限；没有权限就静默失败，原文件仍在应用外部目录）。
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    EXPORT_DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
                out.write(data);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void writeDeviceInfo(Context context, File dir) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("time=" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()));
        pw.println("manufacturer=" + Build.MANUFACTURER);
        pw.println("brand=" + Build.BRAND);
        pw.println("model=" + Build.MODEL);
        pw.println("device=" + Build.DEVICE);
        pw.println("product=" + Build.PRODUCT);
        pw.println("hardware=" + Build.HARDWARE);
        pw.println("display=" + Build.DISPLAY);
        pw.println("fingerprint=" + Build.FINGERPRINT);
        pw.println("android_release=" + Build.VERSION.RELEASE);
        pw.println("sdk_int=" + Build.VERSION.SDK_INT);
        pw.println("security_patch=" + Build.VERSION.SECURITY_PATCH);
        pw.println("supported_abis=" + TextUtils.join(",", Build.SUPPORTED_ABIS));
        pw.println("os_arch=" + System.getProperty("os.arch"));
        pw.println("page_size=" + readPageSize());
        pw.println("cpus=" + Runtime.getRuntime().availableProcessors());
        pw.println("java_max_mem=" + Runtime.getRuntime().maxMemory());
        pw.println("external_files_dir=" + context.getExternalFilesDir(null));
        pw.println("external_storage_state=" + Environment.getExternalStorageState());
        try {
            ApplicationInfo ai = context.getApplicationInfo();
            pw.println("debuggable=" + ((ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0));
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            pw.println("package=" + context.getPackageName());
            pw.println("versionName=" + pi.versionName);
            pw.println("versionCode=" + pi.versionCode);
        } catch (Throwable ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                pw.println("memory_class_mb=" + am.getMemoryClass());
                pw.println("large_memory_class_mb=" + am.getLargeMemoryClass());
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                pw.println("total_mem=" + mi.totalMem);
                pw.println("avail_mem=" + mi.availMem);
                pw.println("low_ram_device=" + am.isLowRamDevice());
            }
        } catch (Throwable ignored) {
        }
        try {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            pw.println("display=" + dm.widthPixels + "x" + dm.heightPixels + " densityDpi=" + dm.densityDpi);
        } catch (Throwable ignored) {
        }
        pw.flush();
        try (FileOutputStream out = new FileOutputStream(new File(dir, "device_info.txt"), false)) {
            out.write(sw.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
        }
    }

    /** 从 /proc/self/auxv 读 AT_PAGESZ（arm64 上每项 2 个 64 位小端整数），失败返回 -1。 */
    private static long readPageSize() {
        try (FileInputStream in = new FileInputStream("/proc/self/auxv")) {
            byte[] buf = new byte[16];
            int n;
            while ((n = in.read(buf)) == 16) {
                long type = leLong(buf, 0);
                long val = leLong(buf, 8);
                if (type == 0) {
                    break;
                }
                if (type == 6) {
                    return val;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static long leLong(byte[] b, int off) {
        return (b[off] & 0xffL)
                | ((b[off + 1] & 0xffL) << 8)
                | ((b[off + 2] & 0xffL) << 16)
                | ((b[off + 3] & 0xffL) << 24)
                | ((b[off + 4] & 0xffL) << 32)
                | ((b[off + 5] & 0xffL) << 40)
                | ((b[off + 6] & 0xffL) << 48)
                | ((b[off + 7] & 0xffL) << 56);
    }
}
