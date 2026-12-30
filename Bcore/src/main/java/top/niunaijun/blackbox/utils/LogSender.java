package top.niunaijun.blackbox.utils;

import java.io.File;

/**
 * Log upload is hard-disabled in this fork.
 * Upstream automatically uploaded full logcat + device info to the author's
 * server on crash; that chain is removed. Logs stay on the device and can
 * only leave through the user-initiated share sheet in Settings.
 */
public class LogSender {
    private static final String TAG = "LogSender";

    public static String send(String chatId, File logFile, String caption) {
        Slog.w(TAG, "Log upload disabled in this build; nothing was sent.");
        return "Log upload disabled";
    }
}
