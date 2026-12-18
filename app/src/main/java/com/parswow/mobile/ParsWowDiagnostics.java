package com.parswow.mobile;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Stores a small, private diagnostic trail for Pars-WoW.
 *
 * The log is kept in the app's internal files directory, so no storage permission
 * is required. On Android 11+, the report also includes Android's historical
 * process-exit details and native crash trace when the OS makes them available.
 */
public final class ParsWowDiagnostics {
    private static final String TAG = "ParsWowDiagnostics";
    private static final String LOG_NAME = "parswow-diagnostics.log";
    private static final String OLD_LOG_NAME = "parswow-diagnostics-old.log";
    private static final long MAX_LOG_BYTES = 1024L * 1024L;
    private static final int MAX_TRACE_BYTES = 256 * 1024;
    private static final Object LOCK = new Object();

    private static volatile Context appContext;
    private static volatile boolean installed;

    private ParsWowDiagnostics() { }

    public static void install(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            appContext = context.getApplicationContext();
            if (installed) return;
            installed = true;
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    record(appContext, "UNCAUGHT EXCEPTION on thread " + thread.getName(), error);
                }
                catch (Throwable ignored) { }
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
                else {
                    Process.killProcess(Process.myPid());
                    System.exit(10);
                }
            });
            record(appContext, "Pars-WoW diagnostics initialized");
        }
    }

    public static void record(Context context, String message) {
        record(context, message, null);
    }

    public static void record(Context context, String message, Throwable error) {
        Context target = context != null ? context.getApplicationContext() : appContext;
        if (target == null) return;

        StringBuilder entry = new StringBuilder();
        entry.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()));
        entry.append(" [").append(Thread.currentThread().getName()).append("] ");
        entry.append(message == null ? "(no message)" : message);
        if (error != null) {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            entry.append('\n').append(trace);
        }
        entry.append('\n');

        Log.i(TAG, message == null ? "(no message)" : message, error);
        synchronized (LOCK) {
            try {
                File file = new File(target.getFilesDir(), LOG_NAME);
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    File old = new File(target.getFilesDir(), OLD_LOG_NAME);
                    if (old.exists()) old.delete();
                    file.renameTo(old);
                }
                try (FileOutputStream output = new FileOutputStream(file, true)) {
                    output.write(entry.toString().getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }
            }
            catch (Throwable writeFailure) {
                Log.e(TAG, "Could not write diagnostic log", writeFailure);
            }
        }
    }

    public static String createReport(Context context) {
        Context target = context != null ? context.getApplicationContext() : appContext;
        StringBuilder report = new StringBuilder(32 * 1024);
        report.append("Pars-WoW Android Diagnostics\n");
        report.append("Generated: ").append(new Date()).append('\n');

        if (target == null) {
            report.append("\nApplication context is unavailable.\n");
            return report.toString();
        }

        report.append("Package: ").append(target.getPackageName()).append('\n');
        report.append("Device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        report.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        report.append("Supported ABIs: ");
        if (Build.SUPPORTED_ABIS != null) {
            for (int i = 0; i < Build.SUPPORTED_ABIS.length; i++) {
                if (i > 0) report.append(", ");
                report.append(Build.SUPPORTED_ABIS[i]);
            }
        }
        report.append('\n');

        try {
            PackageInfo info = target.getPackageManager().getPackageInfo(target.getPackageName(), 0);
            report.append("App version: ").append(info.versionName);
            if (Build.VERSION.SDK_INT >= 28) report.append(" (").append(info.getLongVersionCode()).append(')');
            else report.append(" (").append(info.versionCode).append(')');
            report.append('\n');
        }
        catch (Throwable error) {
            report.append("App version: unavailable (").append(error).append(")\n");
        }

        report.append("\n========== PREVIOUS PROCESS EXIT REASONS ==========\n");
        appendHistoricalExits(target, report);

        report.append("\n========== CURRENT DIAGNOSTIC LOG ==========\n");
        appendLogFile(target, LOG_NAME, report);
        report.append("\n========== PREVIOUS DIAGNOSTIC LOG ==========\n");
        appendLogFile(target, OLD_LOG_NAME, report);

        report.append("\n========== END OF REPORT ==========\n");
        return report.toString();
    }

    private static void appendHistoricalExits(Context context, StringBuilder report) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            report.append("Historical process exit details require Android 11 or newer.\n");
            return;
        }
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) {
                report.append("ActivityManager unavailable.\n");
                return;
            }
            List<ApplicationExitInfo> exits =
                    manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 8);
            if (exits == null || exits.isEmpty()) {
                report.append("Android did not return previous process exit records.\n");
                return;
            }

            for (ApplicationExitInfo exit : exits) {
                report.append("\n--- Process exit ---\n");
                report.append("Process: ").append(exit.getProcessName()).append('\n');
                report.append("Reason code: ").append(exit.getReason()).append('\n');
                report.append("Description: ").append(exit.getDescription()).append('\n');
                report.append("Status: ").append(exit.getStatus()).append('\n');
                report.append("Timestamp: ").append(new Date(exit.getTimestamp())).append('\n');
                report.append("PSS: ").append(exit.getPss()).append(" KB; RSS: ")
                        .append(exit.getRss()).append(" KB\n");

                InputStream trace = null;
                try {
                    trace = exit.getTraceInputStream();
                    if (trace != null) {
                        report.append("Crash trace:\n");
                        report.append(readLimited(trace, MAX_TRACE_BYTES)).append('\n');
                    }
                    else {
                        report.append("Crash trace: not provided by Android.\n");
                    }
                }
                catch (Throwable traceError) {
                    report.append("Crash trace unavailable: ").append(traceError).append('\n');
                }
                finally {
                    if (trace != null) {
                        try { trace.close(); } catch (Exception ignored) { }
                    }
                }
            }
        }
        catch (Throwable error) {
            report.append("Could not read historical process exits: ").append(error).append('\n');
        }
    }

    private static String readLimited(InputStream input, int limit) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while (total < limit && (count = input.read(buffer, 0, Math.min(buffer.length, limit - total))) >= 0) {
            if (count == 0) continue;
            output.write(buffer, 0, count);
            total += count;
        }
        String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
        if (total >= limit) text += "\n[trace truncated at " + limit + " bytes]";
        return text;
    }

    private static void appendLogFile(Context context, String name, StringBuilder report) {
        File file = new File(context.getFilesDir(), name);
        if (!file.isFile()) {
            report.append("No log file found.\n");
            return;
        }
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) report.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
            }
        }
        catch (Throwable error) {
            report.append("Could not read log: ").append(error).append('\n');
        }
    }
}
