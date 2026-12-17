package com.parswow.mobile;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The official Pars-WoW.exe, Config.wtf and realmlist.wtf live inside the APK (assets/parswow/server_files).
 * They are put back into the player's game folder when missing, and the exe and realmlist.wtf are overwritten
 * when they were changed, so the game folder can not be used to swap the client or the server. Every method does
 * nothing when the files are not in the APK, and none of them may be called on the main thread except
 * {@link #init} and {@link #has}.
 */
public final class ServerFiles {
    private static final String TAG = "ServerFiles";
    private static final String DIR = "parswow/server_files/";
    public static final String EXE = "Pars-WoW.exe";
    public static final String CONFIG = "Config.wtf";
    public static final String REALMLIST = "realmlist.wtf";

    private static volatile Context app;
    private static final Map<String, byte[]> SMALL = new HashMap<>();
    private static String exeSha;
    private static long exeLength = -1;
    private static String verifiedKey;

    private ServerFiles() {}

    public static void init(Context context) {
        if (app == null) app = context.getApplicationContext();
    }

    public static boolean has(String name) {
        Context context = app;
        if (context == null) return false;
        try (InputStream in = context.getAssets().open(DIR + name)) {
            return true;
        }
        catch (IOException e) {
            return false;
        }
    }

    /** SHA-256 of the packed Pars-WoW.exe, or null when it is not in the APK. */
    public static synchronized String exeSha256() {
        if (exeSha != null) return exeSha;
        Context context = app;
        if (context == null || !has(EXE)) return null;
        try (InputStream in = context.getAssets().open(DIR + EXE)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                total += read;
            }
            exeLength = total;
            exeSha = hex(digest.digest());
        }
        catch (Exception e) {
            Log.w(TAG, "cannot hash packed exe", e);
        }
        return exeSha;
    }

    /** The packed realmlist.wtf text when it points at the Pars-WoW server, else {@code fallback}. */
    public static String realmlistText(String fallback) {
        byte[] bytes = small(REALMLIST);
        if (bytes == null) return fallback;
        String text = new String(bytes, StandardCharsets.UTF_8);
        Pattern ok = Pattern.compile("(?im)^[ \\t]*set[ \\t]+realmlist[ \\t]+\"?" + Pattern.quote(PrivateClient.REALMLIST) + "\"?[ \\t]*\\r?$");
        return ok.matcher(text).find() ? text : fallback;
    }

    /**
     * Puts the packed files into {@code root}. Missing files are always restored; with {@code overwrite} a changed
     * Pars-WoW.exe and realmlist.wtf are replaced too. Config.wtf is only restored when missing (the game keeps the
     * player's graphics settings in it; the realmlist inside it is enforced by PrivateClient.prepare).
     */
    public static synchronized void install(File root, String locale, boolean overwrite) {
        if (app == null || root == null || !root.isDirectory()) return;
        try {
            syncExe(root, overwrite);
            syncRealmlist(root, locale, overwrite);
            restoreConfig(root);
        }
        catch (IOException e) {
            Log.w(TAG, "install failed", e);
        }
    }

    // ---- exe ---------------------------------------------------------------------------------

    private static void syncExe(File root, boolean overwrite) throws IOException {
        String wanted = exeSha256();
        if (wanted == null) return;
        File target = PrivateClient.child(root, EXE);
        if (target == null) target = new File(root, EXE);
        if (target.isFile()) {
            if (!overwrite) return;
            String key = target.getAbsolutePath() + "|" + target.length() + "|" + target.lastModified() + "|" + wanted;
            if (key.equals(verifiedKey)) return;
            if (target.length() == exeLength && wanted.equals(sha256(target))) {
                verifiedKey = key;
                return;
            }
        }
        copyAsset(EXE, target);
        verifiedKey = target.getAbsolutePath() + "|" + target.length() + "|" + target.lastModified() + "|" + wanted;
    }

    // ---- realmlist.wtf / Config.wtf ----------------------------------------------------------

    private static void syncRealmlist(File root, String locale, boolean overwrite) throws IOException {
        String text = realmlistText(null);
        if (text == null) return;
        File data = PrivateClient.child(root, "Data");
        File localeDir = data != null ? PrivateClient.child(data, locale) : null;
        boolean found = false;
        for (File dir : new File[] {root, data, localeDir}) {
            if (dir == null || !dir.isDirectory()) continue;
            File file = PrivateClient.child(dir, REALMLIST);
            if (file == null || !file.isFile()) continue;
            found = true;
            if (overwrite && !text.equals(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))) writeBytes(file, text.getBytes(StandardCharsets.UTF_8));
        }
        if (!found) {
            File dir = localeDir != null && localeDir.isDirectory() ? localeDir : data;
            if (dir != null && dir.isDirectory()) writeBytes(new File(dir, REALMLIST), text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void restoreConfig(File root) throws IOException {
        byte[] config = small(CONFIG);
        if (config == null) return;
        File wtf = PrivateClient.child(root, "WTF");
        if (wtf == null) wtf = new File(root, "WTF");
        File file = PrivateClient.child(wtf, CONFIG);
        if (file == null || !file.isFile()) writeBytes(new File(wtf, CONFIG), config);
    }

    // ---- helpers -----------------------------------------------------------------------------

    private static synchronized byte[] small(String name) {
        if (SMALL.containsKey(name)) return SMALL.get(name);
        byte[] bytes = null;
        Context context = app;
        if (context != null) {
            try (InputStream in = context.getAssets().open(DIR + name)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                bytes = out.toByteArray();
            }
            catch (IOException ignored) { /* not packed */ }
        }
        SMALL.put(name, bytes);
        return bytes;
    }

    private static void copyAsset(String name, File target) throws IOException {
        Files.createDirectories(target.getParentFile().toPath());
        File temporary = new File(target.getParentFile(), target.getName() + ".parswow-tmp");
        try (InputStream in = app.getAssets().open(DIR + name); OutputStream out = Files.newOutputStream(temporary.toPath())) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
        move(temporary, target);
    }

    private static void writeBytes(File target, byte[] content) throws IOException {
        Files.createDirectories(target.getParentFile().toPath());
        File temporary = new File(target.getParentFile(), target.getName() + ".parswow-tmp");
        Files.write(temporary.toPath(), content);
        move(temporary, target);
    }

    private static void move(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (AtomicMoveNotSupportedException e) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sha256(File file) throws IOException {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);
            return hex(digest.digest());
        }
        catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }
}
