package com.example.videoupscaler;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class AppLogger {

    private static final String TAG = "AIVideoUpscaler";
    private static final StringBuilder LOG_BUFFER = new StringBuilder();
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static File persistentLogFile = null;

    public static synchronized void init(Context context) {
        if (persistentLogFile == null && context != null) {
            persistentLogFile = new File(context.getCacheDir(), "last_session_log.txt");
        }
    }

    public static synchronized void log(String message) {
        String line = TIME_FMT.format(new Date()) + " | " + message;
        Log.d(TAG, line);
        LOG_BUFFER.append(line).append("\n");
        appendToDisk(line + "\n");
    }

    public static synchronized void error(String message, Throwable t) {
        StringWriter sw = new StringWriter();
        if (t != null) {
            t.printStackTrace(new PrintWriter(sw));
        }
        String line = TIME_FMT.format(new Date()) + " | ERROR: " + message + "\n" + sw.toString();
        Log.e(TAG, line);
        LOG_BUFFER.append(line).append("\n");
        appendToDisk(line + "\n");
    }

    private static void appendToDisk(String text) {
        if (persistentLogFile == null) return;
        try (FileWriter fw = new FileWriter(persistentLogFile, true)) {
            fw.write(text);
            fw.flush();
        } catch (Throwable ignored) {
        }
    }

    public static synchronized String getLogs() {
        if (LOG_BUFFER.length() > 0) {
            return LOG_BUFFER.toString();
        }
        if (persistentLogFile != null && persistentLogFile.exists()) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new FileReader(persistentLogFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append("\n");
                }
            } catch (Throwable ignored) {
            }
            return sb.toString();
        }
        return "";
    }

    public static synchronized void clear() {
        LOG_BUFFER.setLength(0);
        if (persistentLogFile != null && persistentLogFile.exists()) {
            try (FileWriter fw = new FileWriter(persistentLogFile, false)) {
                fw.write("");
            } catch (Throwable ignored) {
            }
        }
    }

    public static synchronized String saveLogsToDownloads(Context context) throws Exception {
        init(context);
        String fileName = "upscaler_debug_log_" + System.currentTimeMillis() + ".txt";
        String header = "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android " + Build.VERSION.RELEASE + ", SDK " + Build.VERSION.SDK_INT + ")\n"
                + "--------------------------------------------------\n";
        byte[] data = (header + getLogs()).getBytes(StandardCharsets.UTF_8);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);

            Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IllegalStateException("Failed to create file in Downloads.");
            }
            try (OutputStream os = context.getContentResolver().openOutputStream(uri)) {
                os.write(data);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File outFile = new File(dir, fileName);
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(data);
            }
        }
        return "Downloads/" + fileName;
    }
}