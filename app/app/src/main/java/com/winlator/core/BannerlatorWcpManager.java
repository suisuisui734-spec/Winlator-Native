package com.winlator.core;

import android.app.Activity;
import android.widget.Toast;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.xenvironment.RootFS;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.Executors;

public final class BannerlatorWcpManager {
    private static final String CATALOG_URL = "https://raw.githubusercontent.com/The412Banner/winlator-contents/main/contents.json";
    private static final String CACHE_NAME = "bannerlator-contents-cache.json";

    private static final class RemoteComponent {
        final String type;
        final String versionName;
        final int versionCode;
        final String url;

        RemoteComponent(String type, String versionName, int versionCode, String url) {
            this.type = type;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.url = url;
        }

        String label() {
            return type + " " + versionName + " (rev " + versionCode + ")";
        }
    }

    private BannerlatorWcpManager() {}

    public static void show(Activity activity) {
        if (activity == null) return;
        String[] categories = {"Box64", "DXVK", "VKD3D"};
        ContentDialog.showSelectionList(activity, "Bannerlator components", categories, false, (positions) -> {
            if (!positions.isEmpty()) loadCategory(activity, categories[positions.get(0)]);
        });
    }

    private static void loadCategory(Activity activity, String category) {
        HttpUtils.download(CATALOG_URL, (content) -> {
            ArrayList<RemoteComponent> items = content != null ? parseCatalog(content, category) : null;
            if (items != null) {
                File cache = new File(activity.getFilesDir(), CACHE_NAME);
                FileUtils.writeString(cache, content);
            }
            else {
                File cache = new File(activity.getFilesDir(), CACHE_NAME);
                String cached = cache.isFile() ? FileUtils.readString(cache) : null;
                items = cached != null ? parseCatalog(cached, category) : null;
            }

            final ArrayList<RemoteComponent> result = items;
            activity.runOnUiThread(() -> {
                if (result == null) {
                    Toast.makeText(activity, "Katalog Bannerlator tidak dapat dibaca.", Toast.LENGTH_LONG).show();
                    return;
                }
                if (result.isEmpty()) {
                    Toast.makeText(activity, "Tidak ada paket kompatibel untuk " + category + ".", Toast.LENGTH_LONG).show();
                    return;
                }

                String[] labels = new String[result.size()];
                for (int i = 0; i < result.size(); i++) labels[i] = result.get(i).label();
                ContentDialog.showSelectionList(activity, "Pilih " + category, labels, false, (positions) -> {
                    if (!positions.isEmpty()) downloadAndInstall(activity, result.get(positions.get(0)));
                });
            });
        });
    }

    private static ArrayList<RemoteComponent> parseCatalog(String content, String category) {
        try {
            JSONArray array = new JSONArray(content);
            ArrayList<RemoteComponent> result = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "").trim();
                String versionName = item.optString("verName", "").trim();
                String url = item.optString("remoteUrl", "").trim();
                int versionCode = item.optInt("verCode", -1);
                if (!type.equalsIgnoreCase(category) || versionName.isEmpty() || versionCode < 0 || url.isEmpty()) continue;

                String identity = (versionName + " " + url).toLowerCase(Locale.ROOT);
                if (identity.contains("arm64ec") || identity.contains("bionic") ||
                    identity.contains("box64ec") || identity.contains("wowbox64") ||
                    identity.contains("fexcore")) continue;

                try {
                    URL parsed = new URL(url);
                    if (!"https".equalsIgnoreCase(parsed.getProtocol()) || parsed.getHost().isEmpty()) continue;
                }
                catch (Exception ignored) {
                    continue;
                }

                String lowerUrl = url.toLowerCase(Locale.ROOT);
                if (!lowerUrl.endsWith(".wcp") && !lowerUrl.endsWith(".wcp.xz") &&
                    !lowerUrl.endsWith(".wcp.zst")) continue;

                result.add(new RemoteComponent(category, versionName, versionCode, url));
            }
            return result;
        }
        catch (Exception e) {
            return null;
        }
    }

    private static void downloadAndInstall(Activity activity, RemoteComponent component) {
        String safeName = StringUtils.parseIdentifier(component.versionName) + "-" + component.versionCode;
        File download = new File(activity.getCacheDir(), "bannerlator-" + safeName + ".wcp");
        HttpUtils.download(activity, component.url, download, (success) -> {
            if (!success) {
                Toast.makeText(activity, "Unduhan komponen gagal.", Toast.LENGTH_LONG).show();
                return;
            }
            Executors.newSingleThreadExecutor().execute(() -> {
                boolean installed = installWcp(activity, component, download);
                activity.runOnUiThread(() -> {
                    Toast.makeText(activity, installed ? "Komponen Bannerlator berhasil dipasang." :
                        "Paket tidak cocok atau gagal divalidasi.", Toast.LENGTH_LONG).show();
                });
            });
        });
    }

    private static boolean installWcp(Activity activity, RemoteComponent component, File archive) {
        TarCompressorUtils.Type compression = TarCompressorUtils.Type.ZSTD;
        byte[] profileBytes = TarCompressorUtils.read(compression, archive, "profile.json");
        if (profileBytes == null) {
            compression = TarCompressorUtils.Type.XZ;
            profileBytes = TarCompressorUtils.read(compression, archive, "profile.json");
        }
        if (profileBytes == null) return false;

        File rawDir = new File(activity.getCacheDir(), "bannerlator-raw-" + component.versionCode);
        File stageDir = new File(activity.getCacheDir(), "bannerlator-stage-" + component.versionCode);
        FileUtils.delete(rawDir);
        FileUtils.delete(stageDir);
        if (!rawDir.mkdirs() || !stageDir.mkdirs()) return false;

        boolean extracted = TarCompressorUtils.extract(compression, archive, rawDir);
        if (!extracted) {
            FileUtils.delete(rawDir);
            FileUtils.delete(stageDir);
            return false;
        }

        try {
            JSONObject profile = new JSONObject(new String(profileBytes, java.nio.charset.StandardCharsets.UTF_8));
            String profileType = profile.optString("type", "");
            String profileVersion = profile.optString("versionName", "");
            int profileCode = profile.optInt("versionCode", -1);
            JSONArray files = profile.optJSONArray("files");
            if (!profileType.equalsIgnoreCase(component.type) ||
                !profileVersion.equals(component.versionName) ||
                profileCode != component.versionCode || files == null || files.length() == 0) return false;

            GeneralComponents.Type nativeType = GeneralComponents.Type.valueOf(component.type.toUpperCase(Locale.ROOT));
            int copied = 0;
            for (int i = 0; i < files.length(); i++) {
                JSONObject mapping = files.optJSONObject(i);
                if (mapping == null) return false;
                String sourcePath = safeRelativePath(mapping.optString("source", ""));
                String targetPath = mapTarget(component.type, mapping.optString("target", ""));
                if (sourcePath == null || targetPath == null) return false;

                File sourceFile = new File(rawDir, sourcePath);
                if (!isInside(rawDir, sourceFile) || !sourceFile.isFile() || FileUtils.isSymlink(sourceFile)) return false;
                File targetFile = new File(stageDir, targetPath);
                if (!isInside(stageDir, targetFile) || !FileUtils.copy(sourceFile, targetFile)) return false;
                copied++;
            }
            if (copied == 0) return false;

            String identifier = StringUtils.parseIdentifier(component.versionName) + "-" + component.versionCode;
            File componentDir = GeneralComponents.getComponentDir(nativeType, activity);
            File installedFile = new File(componentDir, component.type.toLowerCase(Locale.ROOT) + "-" + identifier + ".tzst");
            if (installedFile.exists()) return false;

            TarCompressorUtils.compress(TarCompressorUtils.Type.ZSTD, new File(stageDir, "."), installedFile, 9);
            return installedFile.isFile() && installedFile.length() > 0;
        }
        catch (Exception e) {
            return false;
        }
        finally {
            FileUtils.delete(rawDir);
            FileUtils.delete(stageDir);
            archive.delete();
        }
    }

    private static String mapTarget(String type, String target) {
        String path = safeRelativePath(target);
        if (path == null) return null;

        if (type.equalsIgnoreCase("Box64")) {
            if (path.startsWith("\${bindir}/")) return "usr/bin/" + path.substring("\${bindir}/".length());
            return null;
        }

        if (type.equalsIgnoreCase("DXVK") || type.equalsIgnoreCase("VKD3D")) {
            if (path.startsWith("\${system32}/")) return "system32/" + path.substring("\${system32}/".length());
            if (path.startsWith("\${syswow64}/")) return "syswow64/" + path.substring("\${syswow64}/".length());
        }
        return null;
    }

    private static String safeRelativePath(String path) {
        if (path == null || path.trim().isEmpty()) return null;
        path = path.replace('\\', '/').trim();
        if (path.startsWith("/") || path.contains(":")) return null;
        while (path.startsWith("./")) path = path.substring(2);
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        }
        return path;
    }

    private static boolean isInside(File root, File file) {
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            return filePath.equals(rootPath) || filePath.startsWith(rootPath + File.separator);
        }
        catch (Exception e) {
            return false;
        }
    }
}
