package com.winlator.core;

import android.app.Activity;
import android.content.Context;
import android.widget.Toast;

import com.winlator.contentdialog.ContentDialog;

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
    private static final String CONTENTS_DIR = "contents";
    private static final String TPL_BINDIR = "$" + "{bindir}/";
    private static final String TPL_SYSTEM32 = "$" + "{system32}/";
    private static final String TPL_SYSWOW64 = "$" + "{syswow64}/";
    private static final String TPL_LIBDIR = "$" + "{libdir}/";
    private static final String TPL_SHAREDIR = "$" + "{sharedir}/";

    private static final class RemoteItem {
        final String type, displayName, url;
        final int versionCode;
        RemoteItem(String type, String displayName, int versionCode, String url) {
            this.type = type; this.displayName = displayName; this.versionCode = versionCode; this.url = url;
        }
        String label() { return displayName + " (rev " + versionCode + ")"; }
    }

    private static final class Profile {
        String type, versionName, description, binPath, libPath, prefixPack;
        int versionCode;
        JSONArray files;
    }

    private BannerlatorWcpManager() {}

    public static void show(Activity activity) {
        if (activity == null) return;
        String[] categories = {"Wine runtime", "Proton runtime", "Box64", "DXVK", "VKD3D"};
        ContentDialog.showSelectionList(activity, "Bannerlator components", categories, false, positions -> {
            if (!positions.isEmpty()) loadCategory(activity, categories[positions.get(0)]);
        });
    }

    private static String catalogType(String category) {
        if (category.equals("Wine runtime")) return "Wine";
        if (category.equals("Proton runtime")) return "Proton";
        return category;
    }

    private static void loadCategory(Activity activity, String category) {
        HttpUtils.download(CATALOG_URL, content -> {
            ArrayList<RemoteItem> items = content != null ? parseCatalog(content, catalogType(category)) : null;
            if (items != null) FileUtils.writeString(new File(activity.getFilesDir(), CACHE_NAME), content);
            else {
                File cacheFile = new File(activity.getFilesDir(), CACHE_NAME);
                String cached = cacheFile.isFile() ? FileUtils.readString(cacheFile) : null;
                items = cached != null ? parseCatalog(cached, catalogType(category)) : null;
            }
            final ArrayList<RemoteItem> result = items;
            activity.runOnUiThread(() -> {
                if (result == null) {
                    Toast.makeText(activity, "Katalog Bannerlator tidak dapat dibaca.", Toast.LENGTH_LONG).show();
                    return;
                }
                if (result.isEmpty()) {
                    Toast.makeText(activity, "Tidak ada paket yang lolos pemeriksaan kompatibilitas.", Toast.LENGTH_LONG).show();
                    return;
                }
                String[] labels = new String[result.size()];
                for (int i = 0; i < result.size(); i++) labels[i] = result.get(i).label();
                ContentDialog.showSelectionList(activity, "Pilih " + category, labels, false, positions -> {
                    if (!positions.isEmpty()) downloadAndInstall(activity, result.get(positions.get(0)));
                });
            });
        });
    }

    private static ArrayList<RemoteItem> parseCatalog(String json, String wantedType) {
        try {
            JSONArray array = new JSONArray(json);
            ArrayList<RemoteItem> items = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "").trim();
                String name = item.optString("verName", "").trim();
                String url = item.optString("remoteUrl", "").trim();
                int code = item.optInt("verCode", -1);
                if (!type.equalsIgnoreCase(wantedType) || name.isEmpty() || code < 0) continue;
                String identity = (name + " " + url).toLowerCase(Locale.ROOT);
                if (identity.contains("arm64ec") || identity.contains("box64ec") ||
                    identity.contains("fexcore") || identity.contains("wowbox64")) continue;
                try {
                    URL parsed = new URL(url);
                    if (!"https".equalsIgnoreCase(parsed.getProtocol()) || parsed.getHost().isEmpty()) continue;
                } catch (Exception ignored) { continue; }
                String lower = url.toLowerCase(Locale.ROOT);
                if (!(lower.endsWith(".wcp") || lower.endsWith(".wcp.xz") || lower.endsWith(".wcp.zst"))) continue;
                items.add(new RemoteItem(type, name, code, url));
            }
            return items;
        } catch (Exception e) { return null; }
    }

    private static void downloadAndInstall(Activity activity, RemoteItem item) {
        String safe = safeName(item.displayName) + "-" + item.versionCode;
        File archive = new File(activity.getCacheDir(), "bannerlator-" + safe + ".wcp");
        HttpUtils.download(activity, item.url, archive, success -> {
            if (!success) {
                Toast.makeText(activity, "Unduhan komponen gagal.", Toast.LENGTH_LONG).show();
                return;
            }
            Executors.newSingleThreadExecutor().execute(() -> {
                boolean installed = installArchive(activity, item, archive);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                    installed ? "Komponen Bannerlator berhasil dipasang." : "Paket ditolak: profil atau struktur arsip tidak valid.",
                    Toast.LENGTH_LONG).show());
            });
        });
    }

    private static boolean installArchive(Context context, RemoteItem item, File archive) {
        File temp = new File(context.getCacheDir(), "bannerlator-stage-" + safeName(item.displayName) + "-" + item.versionCode);
        FileUtils.delete(temp);
        if (!temp.mkdirs()) return false;
        boolean extracted = TarCompressorUtils.extract(TarCompressorUtils.Type.XZ, archive, temp);
        if (!extracted) extracted = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, archive, temp);
        if (!extracted) { FileUtils.delete(temp); archive.delete(); return false; }

        try {
            File profileFile = new File(temp, "profile.json");
            if (!profileFile.isFile() || FileUtils.isSymlink(profileFile)) return false;
            Profile profile = readProfile(profileFile);
            if (profile == null || !profile.type.equalsIgnoreCase(item.type) || profile.versionCode != item.versionCode) return false;
            if (!validateProfileFiles(temp, profile)) return false;

            if (isRuntimeType(profile.type)) {
                if (!validateRuntimeProfile(temp, profile)) return false;
                File installDir = getProfileInstallDir(context, profile.type, profile.versionName, profile.versionCode);
                if (installDir.exists()) return false;
                File parent = installDir.getParentFile();
                if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
                return temp.renameTo(installDir);
            }

            GeneralComponents.Type nativeType;
            if (profile.type.equalsIgnoreCase("Box64")) nativeType = GeneralComponents.Type.BOX64;
            else if (profile.type.equalsIgnoreCase("DXVK")) nativeType = GeneralComponents.Type.DXVK;
            else if (profile.type.equalsIgnoreCase("VKD3D")) nativeType = GeneralComponents.Type.VKD3D;
            else return false;

            File stage = new File(context.getCacheDir(), "bannerlator-component-stage-" + item.versionCode);
            FileUtils.delete(stage);
            if (!stage.mkdirs()) return false;
            for (int i = 0; i < profile.files.length(); i++) {
                JSONObject mapping = profile.files.optJSONObject(i);
                if (mapping == null) return false;
                String source = safeRelativePath(mapping.optString("source", ""));
                String target = mapComponentTarget(profile.type, mapping.optString("target", ""));
                if (source == null || target == null) return false;
                File src = new File(temp, source);
                if (!isInside(temp, src) || !src.isFile() || FileUtils.isSymlink(src)) return false;
                File dst = new File(stage, target);
                if (!isInside(stage, dst) || !FileUtils.copy(src, dst)) return false;
                if (profile.type.equalsIgnoreCase("Box64")) FileUtils.chmod(dst, 0771);
            }
            File destination = GeneralComponents.getComponentDir(nativeType, context);
            String identifier = safeName(profile.versionName) + "-" + profile.versionCode;
            File packageFile = new File(destination, profile.type.toLowerCase(Locale.ROOT) + "-" + identifier + ".tzst");
            if (packageFile.exists()) return false;
            TarCompressorUtils.compress(TarCompressorUtils.Type.ZSTD, new File[]{new File(stage, ".")}, packageFile, 9);
            FileUtils.delete(stage);
            return packageFile.isFile() && packageFile.length() > 0;
        } catch (Exception e) {
            return false;
        } finally {
            FileUtils.delete(temp);
            archive.delete();
        }
    }

    private static Profile readProfile(File file) {
        try {
            JSONObject json = new JSONObject(FileUtils.readString(file));
            Profile p = new Profile();
            p.type = json.getString("type");
            p.versionName = json.getString("versionName");
            p.versionCode = json.getInt("versionCode");
            if (p.versionName.trim().isEmpty() || p.versionCode < 0) return null;
            p.description = json.optString("description", "");
            p.files = json.getJSONArray("files");
            if (isRuntimeType(p.type)) {
                JSONObject wine = json.getJSONObject("wine");
                p.binPath = wine.getString("binPath");
                p.libPath = wine.getString("libPath");
                p.prefixPack = wine.getString("prefixPack");
            }
            return p;
        } catch (Exception e) { return null; }
    }

    private static boolean validateProfileFiles(File root, Profile profile) {
        if (profile.files == null || profile.files.length() == 0) return false;
        for (int i = 0; i < profile.files.length(); i++) {
            JSONObject mapping = profile.files.optJSONObject(i);
            if (mapping == null) return false;
            String source = safeRelativePath(mapping.optString("source", ""));
            String target = mapping.optString("target", "");
            if (source == null || !isAllowedTarget(profile.type, target)) return false;
            File file = new File(root, source);
            if (!isInside(root, file) || !file.isFile() || FileUtils.isSymlink(file)) return false;
        }
        return true;
    }

    private static boolean isAllowedTarget(String type, String target) {
        if (target == null || target.isEmpty() || target.startsWith("/") || target.contains("..")) return false;
        if (type.equalsIgnoreCase("Box64")) return target.startsWith(TPL_BINDIR);
        if (type.equalsIgnoreCase("DXVK") || type.equalsIgnoreCase("VKD3D"))
            return target.startsWith(TPL_SYSTEM32) || target.startsWith(TPL_SYSWOW64);
        if (isRuntimeType(type)) return target.startsWith(TPL_LIBDIR) || target.startsWith(TPL_BINDIR) ||
            target.startsWith(TPL_SHAREDIR) || target.startsWith(TPL_SYSTEM32) || target.startsWith(TPL_SYSWOW64);
        return false;
    }

    private static String mapComponentTarget(String type, String target) {
        String relative = safeRelativePath(target);
        if (relative == null) return null;
        if (type.equalsIgnoreCase("Box64") && relative.startsWith(TPL_BINDIR))
            return "usr/bin/" + relative.substring(TPL_BINDIR.length());
        if (relative.startsWith(TPL_SYSTEM32)) return "system32/" + relative.substring(TPL_SYSTEM32.length());
        if (relative.startsWith(TPL_SYSWOW64)) return "syswow64/" + relative.substring(TPL_SYSWOW64.length());
        return null;
    }

    private static boolean validateRuntimeProfile(File root, Profile p) {
        String bin = safeRelativePath(p.binPath), lib = safeRelativePath(p.libPath), prefix = safeRelativePath(p.prefixPack);
        if (bin == null || lib == null || prefix == null) return false;
        File binDir = new File(root, bin), libDir = new File(root, lib), prefixFile = new File(root, prefix);
        File wineBinary = new File(binDir, "wine");
        return isInside(root, binDir) && binDir.isDirectory() &&
            isInside(root, libDir) && libDir.isDirectory() &&
            isInside(root, prefixFile) && prefixFile.isFile() && wineBinary.isFile() && ElfHelper.is64Bit(wineBinary);
    }

    private static boolean isRuntimeType(String type) {
        return type.equalsIgnoreCase("Wine") || type.equalsIgnoreCase("Proton");
    }

    private static String safeRelativePath(String path) {
        if (path == null || path.trim().isEmpty()) return null;
        path = path.replace('\\', '/').trim();
        if (path.startsWith("/") || path.contains(":")) return null;
        while (path.startsWith("./")) path = path.substring(2);
        String[] parts = path.split("/");
        for (String part : parts) if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        return path;
    }

    private static boolean isInside(File root, File file) {
        try {
            String base = root.getCanonicalPath(), child = file.getCanonicalPath();
            return child.startsWith(base + File.separator);
        } catch (Exception e) { return false; }
    }

    private static String safeName(String name) {
        return name == null ? "runtime" : name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static File getProfileInstallDir(Context context, String type, String versionName, int versionCode) {
        return new File(new File(new File(context.getFilesDir(), CONTENTS_DIR), type),
            safeName(versionName) + "-" + versionCode);
    }

    public static boolean isContentRuntimeIdentifier(String identifier) {
        return identifier != null && identifier.startsWith("contents-");
    }

    public static ArrayList<WineInfo> getInstalledWineInfos(Context context) {
        ArrayList<WineInfo> result = new ArrayList<>();
        for (String type : new String[]{"Wine", "Proton"}) {
            File typeDir = new File(new File(context.getFilesDir(), CONTENTS_DIR), type);
            File[] profiles = typeDir.listFiles();
            if (profiles == null) continue;
            for (File dir : profiles) {
                Profile p = readProfile(new File(dir, "profile.json"));
                if (p == null || !p.type.equalsIgnoreCase(type) || !validateRuntimeProfile(dir, p)) continue;
                String id = "contents-" + type.toLowerCase(Locale.ROOT) + "-" + safeName(p.versionName) + "-" + p.versionCode;
                File wineRoot = new File(dir, p.binPath).getParentFile();
                if (wineRoot == null) continue;
                result.add(new WineInfo(p.versionName, null, wineRoot.getAbsolutePath(), id));
            }
        }
        return result;
    }

    public static WineInfo getWineInfo(Context context, String identifier) {
        if (!isContentRuntimeIdentifier(identifier)) return null;
        for (WineInfo info : getInstalledWineInfos(context)) if (info.identifier().equals(identifier)) return info;
        return null;
    }

    public static boolean extractRuntimePrefix(Context context, String identifier, File containerDir) {
        WineInfo info = getWineInfo(context, identifier);
        if (info == null) return false;
        File profileDir = new File(info.path);
        Profile p = readProfile(new File(profileDir, "profile.json"));
        if (p == null) return false;
        File prefix = new File(profileDir, p.prefixPack);
        File destination = new File(containerDir, ".wine");
        FileUtils.delete(destination);
        if (!destination.mkdirs()) return false;
        String lower = prefix.getName().toLowerCase(Locale.ROOT);
        TarCompressorUtils.Type type = lower.endsWith(".zst") || lower.endsWith(".tzst")
            ? TarCompressorUtils.Type.ZSTD : TarCompressorUtils.Type.XZ;
        if (!TarCompressorUtils.extract(type, prefix, destination)) return false;
        File libDir = new File(profileDir, p.libPath);
        File system32 = new File(destination, "drive_c/windows/system32");
        File syswow64 = new File(destination, "drive_c/windows/syswow64");
        File x64Dlls = new File(libDir, "wine/x86_64-windows");
        File x86Dlls = new File(libDir, "wine/i386-windows");
        if (x64Dlls.isDirectory() && !FileUtils.copy(x64Dlls, system32)) return false;
        if (x86Dlls.isDirectory() && !FileUtils.copy(x86Dlls, syswow64)) return false;
        return x64Dlls.isDirectory() && x86Dlls.isDirectory();
    }
}
