package com.xgimi.dynamicengine;

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;

/**
 * Checks GitHub Releases for XGIMI Dynamic Engine, verifies APK package name & signing
 * certificate SHA-256, installs upgrades/reinstalls via Android's PackageInstaller, and
 * prepares signed .apk1 files in Downloads for user-initiated downgrades.
 */
final class ReleaseUpdater {
    private static final String TAG = "XgimiDynUpdate";

    static final String DEFAULT_RELEASES_API =
            "https://api.github.com/repos/lawguyman/XgimiDynamicEngine/releases?per_page=30";
    static final String ACTION_INSTALL_RESULT = "com.xgimi.dynamicengine.UPDATE_INSTALL_RESULT";

    private static final long CACHE_TTL_MS = 5L * 60L * 1000L;
    private static final int MAX_API_BYTES = 512 * 1024;
    private static final int MIN_APK_BYTES = 20 * 1024;
    private static final int MAX_APK_BYTES = 25 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 6;
    private static final int MAX_BODY_CHARS = 600;

    private static final String[] ALLOWED_HOSTS = {
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
    };

    static final class ReleaseInfo {
        String tagName = "";
        String name = "";
        String publishedAt = "";
        String body = "";
        String htmlUrl = "";
        String apkName = "";
        String apkUrl = "";
        String relation = "older"; // "newer", "current", or "older"
        boolean prerelease;
        long apkSize;
    }

    private static volatile ReleaseUpdater sActiveInstance;
    private static final AtomicInteger sReqCode = new AtomicInteger(7200);

    private final Context appContext;
    private final String currentVersion;
    private final Object stateLock = new Object();

    private List<ReleaseInfo> cachedReleases = Collections.emptyList();
    private long lastCheckedMs = 0L;
    private String state = "idle"; // idle | checking | downloading | verifying | pending_confirm | saved_apk1 | done | error
    private int progressPct = 0;
    private String activeTag = "";
    private String message = "";
    private String savedPath = "";
    private volatile boolean busy = false;

    ReleaseUpdater(Context context, String currentVersion) {
        this.appContext = context.getApplicationContext();
        this.currentVersion = (currentVersion != null && !currentVersion.trim().isEmpty())
                ? currentVersion.trim() : "1.11.0";
        sActiveInstance = this;
    }

    static String emptyStatusJson(String currentVersion) {
        return buildStatusJson(currentVersion, 0L, false, "", false, "idle", 0, "", "", "",
                Collections.emptyList());
    }

    static String buildStatusJson(
            String currentVersion,
            long checkedAtMs,
            boolean updateAvailable,
            String latestTag,
            boolean canRequestInstalls,
            String state,
            int progressPct,
            String activeTag,
            String message,
            String savedPath,
            List<ReleaseInfo> releases
    ) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"currentVersion\":\"").append(WebControlServer.jsonEscape(currentVersion)).append('"');
        sb.append(",\"checkedAtMs\":").append(checkedAtMs);
        sb.append(",\"updateAvailable\":").append(updateAvailable);
        sb.append(",\"latestTag\":\"").append(WebControlServer.jsonEscape(latestTag)).append('"');
        sb.append(",\"canRequestInstalls\":").append(canRequestInstalls);
        sb.append(",\"state\":\"").append(WebControlServer.jsonEscape(state)).append('"');
        sb.append(",\"progressPct\":").append(progressPct);
        sb.append(",\"activeTag\":\"").append(WebControlServer.jsonEscape(activeTag)).append('"');
        sb.append(",\"message\":\"").append(WebControlServer.jsonEscape(message)).append('"');
        sb.append(",\"savedPath\":\"").append(WebControlServer.jsonEscape(savedPath)).append('"');
        sb.append(",\"releases\":[");
        if (releases != null) {
            for (int i = 0; i < releases.size(); i++) {
                ReleaseInfo r = releases.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"tagName\":\"").append(WebControlServer.jsonEscape(r.tagName)).append('"')
                        .append(",\"name\":\"").append(WebControlServer.jsonEscape(r.name)).append('"')
                        .append(",\"publishedAt\":\"").append(WebControlServer.jsonEscape(r.publishedAt)).append('"')
                        .append(",\"prerelease\":").append(r.prerelease)
                        .append(",\"relation\":\"").append(WebControlServer.jsonEscape(r.relation)).append('"')
                        .append(",\"body\":\"").append(WebControlServer.jsonEscape(r.body)).append('"')
                        .append(",\"htmlUrl\":\"").append(WebControlServer.jsonEscape(r.htmlUrl)).append('"')
                        .append(",\"apkName\":\"").append(WebControlServer.jsonEscape(r.apkName)).append('"')
                        .append(",\"apkUrl\":\"").append(WebControlServer.jsonEscape(r.apkUrl)).append('"')
                        .append(",\"apkSize\":").append(r.apkSize)
                        .append('}');
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    static boolean isAllowedGitHubUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        try {
            URL u = new URL(rawUrl.trim());
            if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            String lower = host.toLowerCase(Locale.US);
            for (String allowed : ALLOWED_HOSTS) {
                if (allowed.equals(lower)) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static int compareVersions(String a, String b) {
        int[] pa = parseVersionParts(a);
        int[] pb = parseVersionParts(b);
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int[] parseVersionParts(String raw) {
        if (raw == null) return new int[] { 0 };
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int dash = s.indexOf('-');
        if (dash >= 0) s = s.substring(0, dash);
        int plus = s.indexOf('+');
        if (plus >= 0) s = s.substring(0, plus);
        String[] toks = s.split("\\.");
        int[] out = new int[Math.max(1, toks.length)];
        for (int i = 0; i < toks.length; i++) {
            String t = toks[i].trim();
            int n = 0;
            for (int j = 0; j < t.length(); j++) {
                char c = t.charAt(j);
                if (c < '0' || c > '9') break;
                n = n * 10 + (c - '0');
            }
            out[i] = n;
        }
        return out;
    }

    static List<ReleaseInfo> parseReleasesJson(String json, String currentVersion) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty GitHub response");
        }
        Object parsed = new JsonParser(json).parse();
        if (!(parsed instanceof List<?>)) {
            throw new IllegalArgumentException("Unexpected GitHub releases format");
        }
        List<?> arr = (List<?>) parsed;
        List<ReleaseInfo> out = new ArrayList<>();
        for (Object item : arr) {
            if (!(item instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) item;
            if (Boolean.TRUE.equals(m.get("draft"))) continue;

            Object assetsObj = m.get("assets");
            if (!(assetsObj instanceof List<?>)) continue;
            String apkName = "";
            String apkUrl = "";
            long apkSize = 0L;
            for (Object ao : (List<?>) assetsObj) {
                if (!(ao instanceof Map<?, ?>)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> am = (Map<String, Object>) ao;
                String name = strOrEmpty(am.get("name"));
                String url = strOrEmpty(am.get("browser_download_url"));
                if (name.toLowerCase(Locale.US).endsWith(".apk") && isAllowedGitHubUrl(url)) {
                    apkName = name;
                    apkUrl = url;
                    Object sz = am.get("size");
                    if (sz instanceof Number) apkSize = ((Number) sz).longValue();
                    break;
                }
            }
            if (apkUrl.isEmpty()) continue;

            ReleaseInfo r = new ReleaseInfo();
            r.tagName = strOrEmpty(m.get("tag_name"));
            r.name = strOrEmpty(m.get("name"));
            if (r.name.isEmpty()) r.name = r.tagName;
            r.publishedAt = strOrEmpty(m.get("published_at"));
            r.prerelease = Boolean.TRUE.equals(m.get("prerelease"));
            String rawHtml = strOrEmpty(m.get("html_url"));
            r.htmlUrl = isAllowedGitHubUrl(rawHtml) ? rawHtml : "";
            String rawBody = strOrEmpty(m.get("body")).replace("\r\n", "\n").trim();
            r.body = rawBody.length() > MAX_BODY_CHARS
                    ? (rawBody.substring(0, MAX_BODY_CHARS).trim() + "...")
                    : rawBody;
            r.apkName = apkName;
            r.apkUrl = apkUrl;
            r.apkSize = apkSize;
            int cmp = compareVersions(r.tagName, currentVersion);
            r.relation = cmp > 0 ? "newer" : (cmp == 0 ? "current" : "older");
            out.add(r);
        }
        return out;
    }

    private static String strOrEmpty(Object o) {
        return (o instanceof String) ? (String) o : "";
    }

    String getStateJson() {
        boolean canInstall = canRequestPackageInstalls();
        synchronized (stateLock) {
            boolean updateAvail = false;
            String latestTag = "";
            for (ReleaseInfo r : cachedReleases) {
                if (latestTag.isEmpty() && !r.prerelease) latestTag = r.tagName;
                if (!r.prerelease && "newer".equals(r.relation)) updateAvail = true;
            }
            if (latestTag.isEmpty() && !cachedReleases.isEmpty()) {
                latestTag = cachedReleases.get(0).tagName;
            }
            return buildStatusJson(currentVersion, lastCheckedMs, updateAvail, latestTag,
                    canInstall, state, progressPct, activeTag, message, savedPath, cachedReleases);
        }
    }

    synchronized String checkUpdatesJson(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedReleases.isEmpty() && (now - lastCheckedMs) < CACHE_TTL_MS) {
            return getStateJson();
        }
        setProgress("checking", 0, "", "Checking GitHub Releases...", "");
        try {
            String raw = fetchUrlText(DEFAULT_RELEASES_API);
            List<ReleaseInfo> list = parseReleasesJson(raw, currentVersion);
            synchronized (stateLock) {
                cachedReleases = list;
                lastCheckedMs = System.currentTimeMillis();
                if (!busy) {
                    state = "idle";
                    progressPct = 0;
                    activeTag = "";
                    message = list.isEmpty()
                            ? "No published APK releases found on GitHub."
                            : ("Loaded " + list.size() + " published releases from GitHub.");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "GitHub release check failed: " + t.getMessage());
            synchronized (stateLock) {
                if (!busy) {
                    state = "error";
                    progressPct = 0;
                    message = "Update check failed: " + safeMsg(t);
                }
            }
        }
        return getStateJson();
    }

    String handleActionJson(String action, String tag) {
        String act = (action == null) ? "" : action.trim().toLowerCase(Locale.US);
        if ("status".equals(act)) {
            return getStateJson();
        }
        if ("check".equals(act)) {
            return checkUpdatesJson(true);
        }
        if ("uninstall".equals(act)) {
            try {
                Intent i = new Intent(Intent.ACTION_DELETE,
                        Uri.parse("package:" + appContext.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(i);
                setProgress("pending_confirm", 100, tag != null ? tag : "",
                        "Confirm uninstall on the projector screen, then open the saved .apk1 in File Manager.",
                        getSavedPath());
                return getStateJson();
            } catch (Throwable t) {
                setProgress("error", 0, "", "Could not open uninstall prompt: " + safeMsg(t), getSavedPath());
                return getStateJson();
            }
        }
        if ("install".equals(act) || "download_apk1".equals(act)) {
            if (busy) {
                return getStateJson();
            }
            if (cachedReleases.isEmpty()) {
                checkUpdatesJson(false);
            }
            final ReleaseInfo target = findRelease(tag);
            if (target == null) {
                throw new IllegalArgumentException("Unknown release tag: " + (tag == null ? "" : tag));
            }
            if (!isAllowedGitHubUrl(target.apkUrl)) {
                throw new IllegalArgumentException("Release APK URL rejected");
            }
            if ("install".equals(act) && !canRequestPackageInstalls()) {
                try {
                    Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + appContext.getPackageName()));
                    permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(permIntent);
                } catch (Throwable ignored) {}
                setProgress("error", 0, target.tagName,
                        "Enable 'Allow from this source' on the projector screen, then tap Install again.",
                        getSavedPath());
                return getStateJson();
            }

            final boolean doInstall = "install".equals(act);
            busy = true;
            setProgress("downloading", 0, target.tagName,
                    "Downloading " + target.apkName + "...", "");
            Thread t = new Thread(() -> runDownloadTask(target, doInstall), "DynEngineUpdate");
            t.setDaemon(true);
            t.start();
            return getStateJson();
        }
        throw new IllegalArgumentException("Invalid update action");
    }

    private void runDownloadTask(ReleaseInfo target, boolean doInstall) {
        File tmpApk = new File(appContext.getCacheDir(), "update-download.apk");
        try {
            downloadVerifiedGitHubFile(target.apkUrl, tmpApk, target.apkSize);
            setProgress("verifying", 95, target.tagName, "Verifying package signature...", "");

            PackageInfo arc = getArchiveInfoWithSigs(tmpApk.getAbsolutePath());
            if (arc == null || !appContext.getPackageName().equals(arc.packageName)) {
                throw new IOException("Downloaded APK package name does not match " + appContext.getPackageName());
            }

            String installedSig = getInstalledSigningSha256();
            String archiveSig = extractSigningSha256(arc);
            if (installedSig == null || archiveSig == null || !installedSig.equalsIgnoreCase(archiveSig)) {
                throw new IOException("Signing certificate mismatch — refusing unverified APK");
            }

            if (doInstall) {
                long instCode = getInstalledVersionCode();
                long arcCode = versionCodeOf(arc);
                if (arcCode < instCode) {
                    throw new IOException("Android blocks in-place downgrades. Use 'Save .apk1 to Projector Downloads' + 'Uninstall Current' instead.");
                }
                commitPackageInstallerSession(tmpApk, target.tagName);
            } else {
                String saved = saveApk1ToDownloads(tmpApk, target.tagName);
                setProgress("saved_apk1", 100, target.tagName,
                        "Saved to " + saved + ". Back up settings, tap Uninstall Current, then open the .apk1 in File Manager.",
                        saved);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Update task failed (" + target.tagName + "): " + t.getMessage());
            setProgress("error", 0, target.tagName, safeMsg(t), "");
        } finally {
            busy = false;
            if (tmpApk.exists()) {
                tmpApk.delete();
            }
        }
    }

    private void commitPackageInstallerSession(File apkFile, String tag) throws IOException {
        PackageInstaller pi = appContext.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setSize(apkFile.length());
        int sessionId = pi.createSession(params);
        PackageInstaller.Session session = null;
        try {
            session = pi.openSession(sessionId);
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("update.apk", 0, apkFile.length())) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            Intent cbIntent = new Intent(appContext, UpdateInstallReceiver.class);
            cbIntent.setAction(ACTION_INSTALL_RESULT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pending = PendingIntent.getBroadcast(
                    appContext, sReqCode.incrementAndGet(), cbIntent, flags);
            setProgress("pending_confirm", 100, tag,
                    "Confirm the update prompt on the projector screen...", "");
            session.commit(pending.getIntentSender());
        } catch (IOException | RuntimeException e) {
            if (session != null) {
                try { session.abandon(); } catch (Throwable ignored) {}
            }
            throw e;
        } finally {
            if (session != null) {
                try { session.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private String saveApk1ToDownloads(File apkFile, String tag) throws IOException {
        String safeTag = (tag == null || tag.isEmpty()) ? "release" : tag.replaceAll("[^A-Za-z0-9._-]", "");
        String fileName = "XgimiDynamicEngine-" + safeTag + ".apk1";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = appContext.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) {
                throw new IOException("Could not create file in Downloads");
            }
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) throw new IOException("Could not open Downloads output stream");
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            } catch (IOException | RuntimeException e) {
                try { cr.delete(uri, null, null); } catch (Throwable ignored) {}
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            return "Download/" + fileName;
        }
        File dir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) throw new IOException("Downloads directory unavailable");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create Downloads folder");
        File dst = new File(dir, fileName);
        try (InputStream in = new FileInputStream(apkFile);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        }
        return dst.getAbsolutePath();
    }

    static void onInstallResult(Context ctx, Intent intent) {
        if (intent == null) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        ReleaseUpdater inst = sActiveInstance;
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    ctx.startActivity(confirm);
                    if (inst != null) {
                        inst.setProgress("pending_confirm", 100, inst.getActiveTag(),
                                "Confirm the update prompt on the projector screen...", "");
                    }
                } catch (Throwable t) {
                    if (inst != null) {
                        inst.setProgress("error", 0, inst.getActiveTag(),
                                "Could not launch installer prompt: " + safeMsg(t), "");
                    }
                }
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            if (inst != null) {
                inst.setProgress("done", 100, inst.getActiveTag(),
                        "Update installed successfully.", "");
            }
        } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            if (inst != null) {
                inst.setProgress("idle", 0, "", "Installation cancelled on projector.", "");
            }
        } else {
            if (inst != null) {
                inst.setProgress("error", 0, inst.getActiveTag(),
                        "Install failed: " + (msg != null && !msg.isEmpty() ? msg : ("status " + status)), "");
            }
        }
    }

    private ReleaseInfo findRelease(String tag) {
        if (tag == null || tag.trim().isEmpty()) return null;
        String wanted = tag.trim();
        synchronized (stateLock) {
            for (ReleaseInfo r : cachedReleases) {
                if (wanted.equalsIgnoreCase(r.tagName)) return r;
            }
        }
        return null;
    }

    private boolean canRequestPackageInstalls() {
        try {
            return appContext.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long getInstalledVersionCode() {
        try {
            PackageInfo pi = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            return versionCodeOf(pi);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCodeOf(PackageInfo pi) {
        if (Build.VERSION.SDK_INT >= 28) {
            return pi.getLongVersionCode();
        }
        return pi.versionCode;
    }

    @SuppressWarnings("deprecation")
    private PackageInfo getArchiveInfoWithSigs(String path) {
        PackageManager pm = appContext.getPackageManager();
        if (Build.VERSION.SDK_INT >= 28) {
            return pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES);
    }

    @SuppressWarnings("deprecation")
    private String getInstalledSigningSha256() {
        try {
            PackageManager pm = appContext.getPackageManager();
            PackageInfo pi;
            if (Build.VERSION.SDK_INT >= 28) {
                pi = pm.getPackageInfo(appContext.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            } else {
                pi = pm.getPackageInfo(appContext.getPackageName(), PackageManager.GET_SIGNATURES);
            }
            return extractSigningSha256(pi);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static String extractSigningSha256(PackageInfo pi) {
        if (pi == null) return null;
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo si = pi.signingInfo;
            if (si != null) {
                sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
            }
        }
        if (sigs == null || sigs.length == 0) {
            sigs = pi.signatures;
        }
        if (sigs == null || sigs.length == 0) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String fetchUrlText(String startUrl) throws IOException {
        HttpsURLConnection conn = openAllowedConnection(startUrl, true);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("GitHub returned HTTP " + code);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(8192)) {
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_API_BYTES) throw new IOException("GitHub response too large");
                    baos.write(buf, 0, n);
                }
                return new String(baos.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private void downloadVerifiedGitHubFile(String startUrl, File outFile, long expectedHint) throws IOException {
        HttpsURLConnection conn = openAllowedConnection(startUrl, false);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("Download returned HTTP " + code);
            }
            long totalLen = conn.getContentLengthLong();
            if (totalLen <= 0) totalLen = expectedHint;
            if (totalLen > MAX_APK_BYTES) {
                throw new IOException("APK exceeds maximum allowed size");
            }
            long written = 0L;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(outFile)) {
                byte[] buf = new byte[16384];
                int n;
                int lastPct = -1;
                while ((n = in.read(buf)) >= 0) {
                    written += n;
                    if (written > MAX_APK_BYTES) {
                        throw new IOException("APK exceeds maximum allowed size");
                    }
                    out.write(buf, 0, n);
                    if (totalLen > 0) {
                        int pct = Math.min(92, (int) ((written * 92L) / totalLen));
                        if (pct != lastPct) {
                            lastPct = pct;
                            setProgress("downloading", pct, getActiveTag(),
                                    "Downloading... " + pct + "%", "");
                        }
                    }
                }
            }
            if (written < MIN_APK_BYTES) {
                throw new IOException("Downloaded APK is too small (" + written + " bytes)");
            }
            try (FileInputStream fis = new FileInputStream(outFile)) {
                byte[] magic = new byte[4];
                if (fis.read(magic) != 4
                        || magic[0] != 0x50 || magic[1] != 0x4B
                        || magic[2] != 0x03 || magic[3] != 0x04) {
                    throw new IOException("Downloaded file is not a valid APK/ZIP archive");
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private HttpsURLConnection openAllowedConnection(String startUrl, boolean isApi) throws IOException {
        String curUrl = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isAllowedGitHubUrl(curUrl)) {
                throw new IOException("Blocked non-GitHub URL: " + curUrl);
            }
            HttpURLConnection raw = (HttpURLConnection) new URL(curUrl).openConnection();
            if (!(raw instanceof HttpsURLConnection)) {
                raw.disconnect();
                throw new IOException("HTTPS required");
            }
            HttpsURLConnection conn = (HttpsURLConnection) raw;
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", "XgimiDynamicEngine/" + currentVersion);
            if (isApi) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                curUrl = new URL(new URL(curUrl), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private void setProgress(String st, int pct, String tag, String msg, String saved) {
        synchronized (stateLock) {
            this.state = st;
            this.progressPct = pct;
            this.activeTag = tag != null ? tag : "";
            this.message = msg != null ? msg : "";
            this.savedPath = saved != null ? saved : "";
        }
    }

    private String getActiveTag() {
        synchronized (stateLock) {
            return activeTag;
        }
    }

    private String getSavedPath() {
        synchronized (stateLock) {
            return savedPath;
        }
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    /** Minimal pure-Java recursive descent JSON parser (no org.json dependency). */
    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
        }

        Object parse() {
            skipWs();
            Object v = parseValue();
            skipWs();
            return v;
        }

        private Object parseValue() {
            skipWs();
            if (pos >= s.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            return parseNumber();
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> m = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return m;
            }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key");
                }
                String k = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':'");
                }
                pos++;
                m.put(k, parseValue());
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unclosed JSON object");
                char sep = s.charAt(pos++);
                if (sep == '}') break;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}'");
            }
            return m;
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unclosed JSON array");
                char sep = s.charAt(pos++);
                if (sep == ']') break;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']'");
            }
            return list;
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException("Unclosed escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("Bad unicode escape");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: sb.append(e); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unclosed JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            String num = s.substring(start, pos);
            try {
                return isFloat ? (Number) Double.parseDouble(num) : (Number) Long.parseLong(num);
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Invalid JSON number: " + num);
            }
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }
    }
}
