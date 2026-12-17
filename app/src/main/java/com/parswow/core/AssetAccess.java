package com.parswow.core;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.TreeSet;

/**
 * Reads an "asset" from the APK, or, when the slim APK does not contain it, from the files the app downloaded
 * after installation (files/payload/<same path>). Every read of a large archive goes through here.
 */
public final class AssetAccess {
    private AssetAccess() {}

    public static File payloadDir(Context context) {
        return new File(context.getFilesDir(), "payload");
    }

    public static File payloadFile(Context context, String assetPath) {
        return new File(payloadDir(context), assetPath);
    }

    public static InputStream open(Context context, String assetPath) throws IOException {
        File downloaded = payloadFile(context, assetPath);
        if (downloaded.isFile()) return new FileInputStream(downloaded);
        return context.getAssets().open(assetPath);
    }

    /** Names inside an asset directory: the ones in the APK plus the downloaded ones. */
    public static String[] list(Context context, String assetDir) throws IOException {
        TreeSet<String> names = new TreeSet<>();
        String[] packed = context.getAssets().list(assetDir);
        if (packed != null) names.addAll(Arrays.asList(packed));
        String[] downloaded = payloadFile(context, assetDir).list();
        if (downloaded != null) for (String name : downloaded) if (!name.endsWith(".part")) names.add(name);
        return names.toArray(new String[0]);
    }
}
