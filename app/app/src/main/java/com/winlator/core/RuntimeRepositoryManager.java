package com.winlator.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Locale;

public abstract class RuntimeRepositoryManager {
    private static final String CATALOG_URL = "https://raw.githubusercontent.com/suisuisui734-spec/Winlator-Native/main/runtime-repository/catalog.json";

    public static final class RuntimePackage {
        public final String id;
        public final String name;
        public final String version;
        public final String architecture;
        public final String format;
        public final String url;
        public final String sha256;
        public final String description;

        private RuntimePackage(JSONObject item) throws JSONException {
            id = item.getString("id");
            name = item.getString("name");
            version = item.getString("version");
            architecture = item.getString("architecture");
            format = item.getString("format").toLowerCase(Locale.ROOT);
            url = item.getString("url");
            sha256 = item.getString("sha256").toLowerCase(Locale.ROOT);
            description = item.optString("description", "");

            if (id.trim().isEmpty() || name.trim().isEmpty() || version.trim().isEmpty()) {
                throw new JSONException("Missing runtime identity");
            }
            if (!architecture.equalsIgnoreCase("arm64") && !architecture.equalsIgnoreCase("arm64-v8a")) {
                throw new JSONException("Unsupported runtime architecture");
            }
            if (!format.equals("tzst") && !format.equals("tar.zst") && !format.equals("tar.xz") && !format.equals("txz")) {
                throw new JSONException("Unsupported runtime archive format");
            }
            if (!sha256.matches("[a-f0-9]{64}")) throw new JSONException("Invalid SHA-256");
            try {
                URL parsedUrl = new URL(url);
                if (!"https".equalsIgnoreCase(parsedUrl.getProtocol()) || parsedUrl.getHost().isEmpty()) {
                    throw new JSONException("Runtime URL must use HTTPS");
                }
            }
            catch (Exception e) {
                throw new JSONException("Invalid runtime URL");
            }
        }

        @Override
        public String toString() {
            return name + " " + version + " (ARM64)";
        }
    }

    public static void fetchWineCatalog(Callback<ArrayList<RuntimePackage>> callback) {
        HttpUtils.download(CATALOG_URL, (content) -> {
            ArrayList<RuntimePackage> packages = new ArrayList<>();
            if (content == null) {
                callback.call(null);
                return;
            }
            try {
                JSONObject catalog = new JSONObject(content);
                if (catalog.optInt("schemaVersion", 0) != 1) throw new JSONException("Unsupported catalog schema");
                JSONArray items = catalog.getJSONArray("runtimes");
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    if (!"wine".equalsIgnoreCase(item.optString("category", ""))) continue;
                    try {
                        packages.add(new RuntimePackage(item));
                    }
                    catch (JSONException ignored) {}
                }
                callback.call(packages);
            }
            catch (JSONException e) {
                callback.call(null);
            }
        });
    }

    public static boolean verifySha256(File file, String expected) {
        if (file == null || !file.isFile() || expected == null || !expected.matches("(?i)[a-f0-9]{64}")) return false;
        try (java.io.InputStream input = new java.io.BufferedInputStream(new java.io.FileInputStream(file))) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            StringBuilder actual = new StringBuilder();
            for (byte value : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return actual.toString().equalsIgnoreCase(expected);
        }
        catch (Exception e) {
            return false;
        }
    }

    public static File getDownloadFile(Context context, RuntimePackage runtimePackage) {
        String safeId = runtimePackage.id.replaceAll("[^A-Za-z0-9._-]", "_");
        String extension = runtimePackage.format.equals("tar.zst") ? ".tar.zst" : "." + runtimePackage.format;
        return new File(context.getCacheDir(), "runtime-" + safeId + extension);
    }
}
