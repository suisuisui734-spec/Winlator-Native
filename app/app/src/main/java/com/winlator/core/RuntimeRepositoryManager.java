package com.winlator.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Locale;

public abstract class RuntimeRepositoryManager {
    private static final String CATALOG_URL = "https://raw.githubusercontent.com/suisuisui734-spec/Winlator-Native/main/runtime-repository/catalog.json";
    private static final String CATALOG_CACHE_NAME = "runtime-catalog-cache.json";

    public static final class RuntimePackage {
        public final String category;
        public final String id;
        public final String name;
        public final String version;
        public final String architecture;
        public final String format;
        public final String url;
        public final String sha256;
        public final String description;
        public final boolean bundled;

        private RuntimePackage(JSONObject item) throws JSONException {
            category = item.getString("category").toLowerCase(Locale.ROOT);
            if (!category.equals("wine") && !category.equals("box64") && !category.equals("dxvk") &&
                !category.equals("vkd3d") && !category.equals("wined3d") && !category.equals("proton")) {
                throw new JSONException("Unsupported runtime category");
            }
            id = item.getString("id");
            name = item.getString("name");
            version = item.getString("version");
            architecture = item.getString("architecture");
            format = item.optString("format", "").toLowerCase(Locale.ROOT);
            url = item.optString("url", "");
            sha256 = item.optString("sha256", "").toLowerCase(Locale.ROOT);
            description = item.optString("description", "");
            bundled = item.optBoolean("bundled", false);

            if (id.trim().isEmpty() || name.trim().isEmpty() || version.trim().isEmpty()) {
                throw new JSONException("Missing runtime identity");
            }
            if (!architecture.equalsIgnoreCase("arm64") && !architecture.equalsIgnoreCase("arm64-v8a")) {
                throw new JSONException("Unsupported runtime architecture");
            }
            if (bundled) {
                if (!category.equals("wine")) throw new JSONException("Only Wine may be bundled");
            }
            else {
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
        }

        @Override
        public String toString() {
            return name + " " + version + " (" + architecture.toUpperCase(Locale.ROOT) + ")" + (bundled ? " - Included" : "");
        }
    }

    private static ArrayList<RuntimePackage> parseCatalog(String content) {
        try {
            JSONObject catalog = new JSONObject(content);
            if (catalog.optInt("schemaVersion", 0) != 1) return null;
            JSONArray items = catalog.getJSONArray("runtimes");
            ArrayList<RuntimePackage> packages = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                try {
                    packages.add(new RuntimePackage(item));
                }
                catch (JSONException ignored) {}
            }
            return packages;
        }
        catch (JSONException e) {
            return null;
        }
    }

    private static void cacheCatalog(Context context, String content) {
        File cacheFile = new File(context.getFilesDir(), CATALOG_CACHE_NAME);
        try (FileOutputStream output = new FileOutputStream(cacheFile)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
        catch (Exception ignored) {}
    }

    private static String readCachedCatalog(Context context) {
        File cacheFile = new File(context.getFilesDir(), CATALOG_CACHE_NAME);
        if (!cacheFile.isFile()) return null;
        try {
            return FileUtils.readString(cacheFile);
        }
        catch (Exception e) {
            return null;
        }
    }

    public static void fetchCatalog(Context context, Callback<ArrayList<RuntimePackage>> callback) {
        HttpUtils.download(CATALOG_URL, (content) -> {
            ArrayList<RuntimePackage> packages = content != null ? parseCatalog(content) : null;
            if (packages != null) {
                cacheCatalog(context, content);
                callback.call(packages);
                return;
            }

            String cachedContent = readCachedCatalog(context);
            callback.call(cachedContent != null ? parseCatalog(cachedContent) : null);
        });
    }

    public static void fetchWineCatalog(Context context, Callback<ArrayList<RuntimePackage>> callback) {
        fetchCatalog(context, (packages) -> {
            if (packages == null) {
                callback.call(null);
                return;
            }
            ArrayList<RuntimePackage> winePackages = new ArrayList<>();
            for (RuntimePackage runtimePackage : packages) {
                if ("wine".equals(runtimePackage.category)) winePackages.add(runtimePackage);
            }
            callback.call(winePackages);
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
