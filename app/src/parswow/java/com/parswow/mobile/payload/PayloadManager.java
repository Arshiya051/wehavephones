package com.parswow.mobile.payload;

import android.content.Context;

import com.parswow.core.AssetAccess;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads and keeps up to date the big files that are not inside the slim APK. The list (payload.json) must carry
 * a valid signature, every file is verified with SHA-256, downloads resume after a break, and a file only replaces
 * the old one once it is complete and verified.
 */
public final class PayloadManager {
    /** A file that is part of the APK in a "full" build; when present the slim download is not needed at all. */
    private static final String MARKER_ASSET = "imagefs.txz";

    public interface Listener {
        void onProgress(long doneBytes, long totalBytes, String file);
    }

    public static final class Item {
        public final String path, name, sha256;
        public final long size;
        Item(String path, String name, long size, String sha256) {
            this.path = path; this.name = name; this.size = size; this.sha256 = sha256;
        }
    }

    public static final class Manifest {
        public final int version;
        public final List<Item> files;
        Manifest(int version, List<Item> files) { this.version = version; this.files = files; }
        public long totalBytes() { long sum = 0; for (Item item : files) sum += item.size; return sum; }
    }

    private PayloadManager() {}

    // ---- state -------------------------------------------------------------------------------

    /** True when this APK does not contain the big files itself. */
    public static boolean needed(Context context) {
        try (InputStream in = context.getAssets().open(MARKER_ASSET)) {
            return false;
        }
        catch (IOException e) {
            return true;
        }
    }

    /** All files of the last completed download are still here. */
    public static boolean isInstalled(Context context) {
        if (!needed(context)) return true;
        State state = State.read(context);
        if (!state.complete || state.files.isEmpty()) return false;
        for (Map.Entry<String, long[]> entry : state.files.entrySet()) {
            File file = AssetAccess.payloadFile(context, entry.getKey());
            if (!file.isFile() || file.length() != entry.getValue()[0]) return false;
        }
        return true;
    }

    public static boolean updateAvailable(Context context) throws IOException {
        Manifest manifest = fetchManifest();
        State state = State.read(context);
        return !state.complete || state.version != manifest.version || pendingBytes(context, manifest) > 0;
    }

    public static long pendingBytes(Context context, Manifest manifest) {
        State state = State.read(context);
        long pending = 0;
        for (Item item : manifest.files) if (!isGood(context, state, item)) pending += item.size;
        return pending;
    }

    private static boolean isGood(Context context, State state, Item item) {
        long[] known = state.files.get(item.path);
        String sha = state.hashes.get(item.path);
        File file = AssetAccess.payloadFile(context, item.path);
        return known != null && sha != null && sha.equals(item.sha256) && file.isFile() && file.length() == item.size;
    }

    // ---- manifest ----------------------------------------------------------------------------

    public static Manifest fetchManifest() throws IOException {
        byte[] body = getBytes(PayloadConfig.url("payload.json"), 4 << 20);
        String signature = new String(getBytes(PayloadConfig.url("payload.sig"), 16 << 10), StandardCharsets.UTF_8);
        if (!PayloadVerifier.verify(PayloadConfig.PUBLIC_KEY_B64, body, signature)) {
            throw new IOException("signature");
        }
        try {
            JSONObject root = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONArray array = root.getJSONArray("files");
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                String path = o.getString("path");
                if (path.startsWith("/") || path.contains("..")) throw new IOException("bad path");
                items.add(new Item(path, o.getString("name"), o.getLong("size"), o.getString("sha256").toLowerCase(Locale.ROOT)));
            }
            return new Manifest(root.getInt("version"), items);
        }
        catch (JSONException e) {
            throw new IOException("manifest", e);
        }
    }

    // ---- download ----------------------------------------------------------------------------

    /** Downloads everything that is missing or changed. Throws on failure; safe to call again to resume. */
    public static void sync(Context context, Manifest manifest, Listener listener, AtomicBoolean cancel) throws IOException {
        File dir = AssetAccess.payloadDir(context);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("storage");
        State state = State.read(context);
        state.complete = false;
        state.write(context);

        long total = pendingBytes(context, manifest);
        long[] done = {0};
        for (Item item : manifest.files) {
            if (isGood(context, state, item)) continue;
            File target = AssetAccess.payloadFile(context, item.path);
            IOException last = null;
            for (int attempt = 0; attempt < 6; attempt++) {
                if (cancel.get()) throw new IOException("cancelled");
                try {
                    long before = done[0];
                    download(item, target, listener, total, before, cancel);
                    done[0] = before + item.size;
                    last = null;
                    break;
                }
                catch (IOException e) {
                    last = e;
                    if (cancel.get() || "checksum".equals(e.getMessage()) && attempt >= 2) break;
                    try { Thread.sleep(3000L * (attempt + 1)); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new IOException("cancelled"); }
                }
            }
            if (last != null) throw last;
            state.files.put(item.path, new long[] {item.size});
            state.hashes.put(item.path, item.sha256);
            state.write(context);
        }
        // remove files that are not part of the list any more
        Set<String> wanted = new HashSet<>();
        for (Item item : manifest.files) wanted.add(item.path);
        for (String path : new ArrayList<>(state.files.keySet())) {
            if (!wanted.contains(path)) {
                AssetAccess.payloadFile(context, path).delete();
                state.files.remove(path);
                state.hashes.remove(path);
            }
        }
        state.version = manifest.version;
        state.complete = true;
        state.write(context);
    }

    private static void download(Item item, File target, Listener listener, long total, long doneBefore, AtomicBoolean cancel) throws IOException {
        Files.createDirectories(target.getParentFile().toPath());
        File part = new File(target.getPath() + ".part");
        long have = part.isFile() ? part.length() : 0;
        if (have > item.size) { part.delete(); have = 0; }
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (Exception e) { throw new IOException(e); }
        if (have > 0) {
            try (InputStream in = new FileInputStream(part)) {
                byte[] buffer = new byte[1 << 16];
                int read;
                while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);
            }
        }
        if (have < item.size) {
            HttpURLConnection connection = open(PayloadConfig.url(item.name));
            if (have > 0) connection.setRequestProperty("Range", "bytes=" + have + "-");
            int code = connection.getResponseCode();
            if (code == 200 && have > 0) { have = 0; part.delete(); digest.reset(); }
            else if (code != 200 && code != 206) { connection.disconnect(); throw new IOException("HTTP " + code); }
            long lastReport = 0;
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(part, have > 0)) {
                byte[] buffer = new byte[1 << 16];
                int read;
                long written = have;
                while ((read = in.read(buffer)) > 0) {
                    if (cancel.get()) throw new IOException("cancelled");
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    written += read;
                    long now = System.nanoTime();
                    if (now - lastReport > 250_000_000L) {
                        lastReport = now;
                        listener.onProgress(doneBefore + written, total, item.path);
                    }
                }
            }
            finally {
                connection.disconnect();
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
        if (part.length() != item.size || !hex.toString().equals(item.sha256)) {
            part.delete();
            throw new IOException("checksum");
        }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        listener.onProgress(doneBefore + item.size, total, item.path);
    }

    private static HttpURLConnection open(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)new URL(address).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(40_000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "ParsWowMobile");
        return connection;
    }

    private static byte[] getBytes(String address, int limit) throws IOException {
        HttpURLConnection connection = open(address);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("HTTP " + connection.getResponseCode());
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    if (out.size() > limit) throw new IOException("too large");
                }
                return out.toByteArray();
            }
        }
        finally {
            connection.disconnect();
        }
    }

    // ---- persisted state ---------------------------------------------------------------------

    private static final class State {
        int version;
        boolean complete;
        final Map<String, long[]> files = new HashMap<>();
        final Map<String, String> hashes = new HashMap<>();

        static File file(Context context) { return new File(AssetAccess.payloadDir(context), "state.json"); }

        static State read(Context context) {
            State state = new State();
            File file = file(context);
            if (!file.isFile()) return state;
            try {
                JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                state.version = root.optInt("version");
                state.complete = root.optBoolean("complete");
                JSONArray array = root.optJSONArray("files");
                if (array != null) for (int i = 0; i < array.length(); i++) {
                    JSONObject o = array.getJSONObject(i);
                    state.files.put(o.getString("path"), new long[] {o.getLong("size")});
                    state.hashes.put(o.getString("path"), o.getString("sha256"));
                }
            }
            catch (IOException | JSONException e) {
                return new State();
            }
            return state;
        }

        void write(Context context) throws IOException {
            try {
                JSONObject root = new JSONObject();
                root.put("version", version);
                root.put("complete", complete);
                JSONArray array = new JSONArray();
                for (Map.Entry<String, long[]> entry : files.entrySet()) {
                    array.put(new JSONObject().put("path", entry.getKey()).put("size", entry.getValue()[0]).put("sha256", hashes.get(entry.getKey())));
                }
                root.put("files", array);
                File file = file(context);
                file.getParentFile().mkdirs();
                File tmp = new File(file.getPath() + ".tmp");
                Files.write(tmp.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            catch (JSONException e) {
                throw new IOException(e);
            }
        }
    }
}
