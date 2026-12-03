package com.winlator.core;

import android.app.Activity;
import android.content.Context;
import android.widget.Toast;

import com.winlator.contentdialog.ContentDialog;
import com.winlator.xenvironment.RootFS;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.Executors;

public final class BannerlatorWcpManager {
    private static final String CATALOG_URL = "https://raw.githubusercontent.com/The412Banner/winlator-contents/main/contents.json";
    private static final String CACHE_NAME = "bannerlator-contents-cache.json";
    private static final String CONTENTS_DIR = "contents";
    private static final String PREFS_NAME = "bannerlator_wcp_prefs";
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
        String[] categories = {"Wine runtime", "Proton runtime", "Box64", "DXVK", "D7VK", "VKD3D", "WOWBox64", "FEXCore", "VEGAS"};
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
                if (identity.contains("arm64ec") || identity.contains("box64ec")) continue;
                try {
                    URL parsed = new URL(url);
                    if (!"https".equalsIgnoreCase(parsed.getProtocol()) || parsed.getHost().isEmpty()) continue;
                } catch (Exception ignored) { continue; }
                String archiveUrl = url.split("\\?", 2)[0].toLowerCase(Locale.ROOT);
                if (!archiveUrl.endsWith(".wcp")) continue;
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
                File installDir = getRuntimeInstallDir(context, profile.type, profile.versionName, profile.versionCode);
                if (installDir.exists()) return false;
                File parent = installDir.getParentFile();
                if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
                return temp.renameTo(installDir);
            }

            if (isContainerContentType(profile.type)) {
                File installDir = getProfileInstallDir(context, profile.type, profile.versionName, profile.versionCode);
                if (installDir.exists()) return false;
                File parent = installDir.getParentFile();
                if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
                if (!temp.renameTo(installDir)) return false;
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString("active_" + profile.type.toLowerCase(Locale.ROOT), installDir.getName()).apply();
                return applyInstalledContentToAllContainers(context);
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
                String originalTarget = mapping.optString("target", "");
                if (profile.type.equalsIgnoreCase("Box64") && originalTarget.startsWith(TPL_BINDIR) && !isArm64Elf(src)) return false;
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
            if (profile.type.equalsIgnoreCase("FEXCore") && target.startsWith(TPL_LIBDIR) &&
                file.getName().endsWith(".so") && !isArm64Elf(file)) return false;
        }
        return true;
    }

    private static boolean isAllowedTarget(String type, String target) {
        if (target == null || target.isEmpty() || target.startsWith("/") || target.contains("..")) return false;
        if (type.equalsIgnoreCase("Box64")) return target.startsWith(TPL_BINDIR);
        if (type.equalsIgnoreCase("DXVK") || type.equalsIgnoreCase("D7VK") ||
            type.equalsIgnoreCase("VKD3D") || type.equalsIgnoreCase("VEGAS"))
            return target.startsWith(TPL_SYSTEM32) || target.startsWith(TPL_SYSWOW64);
        if (type.equalsIgnoreCase("WOWBox64")) return target.startsWith(TPL_SYSTEM32);
        if (type.equalsIgnoreCase("FEXCore"))
            return target.startsWith(TPL_SYSTEM32) || target.startsWith(TPL_LIBDIR);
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
            isInside(root, prefixFile) && prefixFile.isFile() && isSupportedRuntimeElf(wineBinary);
    }

    // Bannerlator publishes x86_64 Wine/Proton builds intended to run through Box64,
    // as well as native AArch64 builds. Validate the ELF ABI without rejecting x86_64.
    private static boolean isSupportedRuntimeElf(File file) {
        if (file == null || !file.isFile()) return false;
        byte[] header = new byte[20];
        try (InputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < header.length) {
                int count = input.read(header, offset, header.length - offset);
                if (count < 0) return false;
                offset += count;
            }
            if (header[0] != 0x7f || header[1] != 'E' || header[2] != 'L' || header[3] != 'F') return false;
            if (header[4] != 2 || header[5] != 1) return false;
            int machine = (header[18] & 0xff) | ((header[19] & 0xff) << 8);
            return machine == 183 || machine == 62;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isRuntimeType(String type) {
        return type.equalsIgnoreCase("Wine") || type.equalsIgnoreCase("Proton");
    }

    private static boolean isArm64Elf(File file) {
        if (file == null || !file.isFile()) return false;
        byte[] header = new byte[20];
        try (InputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < header.length) {
                int count = input.read(header, offset, header.length - offset);
                if (count < 0) return false;
                offset += count;
            }
            if (header[0] != 0x7f || header[1] != 'E' || header[2] != 'L' || header[3] != 'F') return false;
            if (header[4] != 2 || header[5] != 1) return false;
            int machine = (header[18] & 0xff) | ((header[19] & 0xff) << 8);
            return machine == 183;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isContainerContentType(String type) {
        return type.equalsIgnoreCase("D7VK") || type.equalsIgnoreCase("WOWBox64") ||
            type.equalsIgnoreCase("FEXCore") || type.equalsIgnoreCase("VEGAS");
    }

    private static File resolveMappedTarget(Context context, File containerDir, String target) {
        File root = RootFS.find(context).getRootDir();
        String relative;
        File base;
        if (target.startsWith(TPL_SYSTEM32)) {
            base = new File(containerDir, ".wine/drive_c/windows/system32");
            relative = target.substring(TPL_SYSTEM32.length());
        }
        else if (target.startsWith(TPL_SYSWOW64)) {
            base = new File(containerDir, ".wine/drive_c/windows/syswow64");
            relative = target.substring(TPL_SYSWOW64.length());
        }
        else if (target.startsWith(TPL_BINDIR)) {
            base = new File(root, "usr/bin");
            relative = target.substring(TPL_BINDIR.length());
        }
        else if (target.startsWith(TPL_LIBDIR)) {
            base = new File(root, "usr/lib");
            relative = target.substring(TPL_LIBDIR.length());
        }
        else if (target.startsWith(TPL_SHAREDIR)) {
            base = new File(root, "usr/share");
            relative = target.substring(TPL_SHAREDIR.length());
        }
        else return null;
        String safe = safeRelativePath(relative);
        if (safe == null) return null;
        File destination = new File(base, safe);
        File containmentRoot = (target.startsWith(TPL_SYSTEM32) || target.startsWith(TPL_SYSWOW64)) ? containerDir : root;
        return isInside(containmentRoot, destination) ? destination : null;
    }

    private static boolean applyProfileToContainer(Context context, File profileDir, Profile profile, File containerDir) {
        for (int i = 0; i < profile.files.length(); i++) {
            JSONObject mapping = profile.files.optJSONObject(i);
            if (mapping == null) return false;
            String sourcePath = safeRelativePath(mapping.optString("source", ""));
            String targetPath = mapping.optString("target", "");
            if (sourcePath == null || !isAllowedTarget(profile.type, targetPath)) return false;
            File source = new File(profileDir, sourcePath);
            File destination = resolveMappedTarget(context, containerDir, targetPath);
            if (destination == null || !source.isFile() || FileUtils.isSymlink(source)) return false;
            File parent = destination.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return false;
            if (!FileUtils.copy(source, destination)) return false;
            if (profile.type.equalsIgnoreCase("FEXCore") && destination.getName().endsWith(".so"))
                FileUtils.chmod(destination, 0771);
        }
        return true;
    }

    public static ArrayList<String> getInstalledContentLabels(Context context) {
        ArrayList<String> labels = new ArrayList<>();
        File contents = new File(context.getFilesDir(), CONTENTS_DIR);
        File[] types = contents.listFiles();
        if (types == null) return labels;
        for (File typeDir : types) {
            if (!typeDir.isDirectory() || !isContainerContentType(typeDir.getName())) continue;
            String activeName = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("active_" + typeDir.getName().toLowerCase(Locale.ROOT), null);
            File selected = activeName != null ? new File(typeDir, activeName) : null;
            if (selected == null || !selected.isDirectory()) {
                File[] profiles = typeDir.listFiles();
                if (profiles != null) for (File candidate : profiles) {
                    if (candidate.isDirectory() && (selected == null ||
                        candidate.lastModified() > selected.lastModified())) selected = candidate;
                }
            }
            if (selected == null) continue;
            Profile profile = readProfile(new File(selected, "profile.json"));
            if (profile != null && profile.type.equalsIgnoreCase(typeDir.getName()) &&
                isContainerContentType(profile.type) && validateProfileFiles(selected, profile)) {
                labels.add(profile.type + ": " + profile.versionName + " (auto-applied)");
            }
        }
        return labels;
    }

    public static boolean applyInstalledContents(Context context, File containerDir) {
        if (context == null || containerDir == null || !containerDir.isDirectory()) return false;
        File contents = new File(context.getFilesDir(), CONTENTS_DIR);
        File[] types = contents.listFiles();
        if (types == null) return true;
        for (File typeDir : types) {
            if (!typeDir.isDirectory() || !isContainerContentType(typeDir.getName())) continue;
            File[] profiles = typeDir.listFiles();
            if (profiles == null) continue;
            String activeName = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("active_" + typeDir.getName().toLowerCase(Locale.ROOT), null);
            File selected = null;
            if (activeName != null) {
                File candidate = new File(typeDir, activeName);
                if (candidate.isDirectory()) selected = candidate;
            }
            if (selected == null) {
                for (File candidate : profiles) {
                    if (candidate.isDirectory() && (selected == null ||
                        candidate.lastModified() > selected.lastModified())) selected = candidate;
                }
            }
            if (selected == null) continue;
            Profile profile = readProfile(new File(selected, "profile.json"));
            if (profile == null || !profile.type.equalsIgnoreCase(typeDir.getName()) ||
                !isContainerContentType(profile.type) || !validateProfileFiles(selected, profile)) continue;
            if (!applyProfileToContainer(context, selected, profile, containerDir)) return false;
        }
        return true;
    }

    private static boolean applyInstalledContentToAllContainers(Context context) {
        File home = new File(RootFS.find(context).getRootDir(), "home");
        File[] users = home.listFiles();
        if (users == null) return true;
        java.util.HashSet<String> applied = new java.util.HashSet<>();
        for (File userDir : users) {
            String name = userDir.getName();
            if (!(name.equals(RootFS.USER) || name.startsWith(RootFS.USER + "-")) || !userDir.isDirectory()) continue;
            try {
                if (!applied.add(userDir.getCanonicalPath())) continue;
            } catch (Exception e) { return false; }
            if (!applyInstalledContents(context, userDir)) return false;
        }
        return true;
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

    private static File getRuntimeInstallDir(Context context, String type, String versionName, int versionCode) {
        String identifier = "contents-" + type.toLowerCase(Locale.ROOT) + "-" + safeName(versionName) + "-" + versionCode;
        return new File(RootFS.find(context).getInstalledWineDir(), identifier);
    }

    public static boolean isContentRuntimeIdentifier(String identifier) {
        return identifier != null && identifier.startsWith("contents-");
    }

    public static ArrayList<WineInfo> getInstalledWineInfos(Context context) {
        ArrayList<WineInfo> result = new ArrayList<>();
        File installedWineDir = RootFS.find(context).getInstalledWineDir();
        File[] profiles = installedWineDir.listFiles();
        if (profiles == null) return result;
        for (File dir : profiles) {
            if (!dir.isDirectory() || !(dir.getName().startsWith("contents-wine-") || dir.getName().startsWith("contents-proton-"))) continue;
            Profile p = readProfile(new File(dir, "profile.json"));
            if (p == null || !isRuntimeType(p.type) || !validateRuntimeProfile(dir, p)) continue;
            String id = "contents-" + p.type.toLowerCase(Locale.ROOT) + "-" + safeName(p.versionName) + "-" + p.versionCode;
            File wineRoot = new File(dir, p.binPath).getParentFile();
            if (wineRoot == null) continue;
            result.add(new WineInfo(p.versionName, null, wineRoot.getAbsolutePath(), id));
        }
        return result;
    }

    private static File findRuntimeProfileDir(Context context, String identifier) {
        if (!isContentRuntimeIdentifier(identifier)) return null;
        File installedWineDir = RootFS.find(context).getInstalledWineDir();
        File[] profiles = installedWineDir.listFiles();
        if (profiles == null) return null;
        for (File dir : profiles) {
            if (!dir.isDirectory() || !(dir.getName().startsWith("contents-wine-") || dir.getName().startsWith("contents-proton-"))) continue;
            Profile p = readProfile(new File(dir, "profile.json"));
            if (p == null || !isRuntimeType(p.type)) continue;
            String id = "contents-" + p.type.toLowerCase(Locale.ROOT) + "-" + safeName(p.versionName) + "-" + p.versionCode;
            if (id.equals(identifier) && validateRuntimeProfile(dir, p)) return dir;
        }
        return null;
    }

    public static WineInfo getWineInfo(Context context, String identifier) {
        File profileDir = findRuntimeProfileDir(context, identifier);
        if (profileDir == null) return null;
        Profile p = readProfile(new File(profileDir, "profile.json"));
        if (p == null) return null;
        File binDir = new File(profileDir, p.binPath);
        File runtimeRoot = binDir.getParentFile();
        return runtimeRoot != null ? new WineInfo(p.versionName, null, runtimeRoot.getAbsolutePath(), identifier) : null;
    }

    public static boolean extractRuntimePrefix(Context context, String identifier, File containerDir) {
        File profileDir = findRuntimeProfileDir(context, identifier);
        if (profileDir == null) return false;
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
        return applyProfileToContainer(context, profileDir, p, containerDir);
    }
}
