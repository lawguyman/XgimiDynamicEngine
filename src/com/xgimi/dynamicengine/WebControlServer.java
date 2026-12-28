package com.xgimi.dynamicengine;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Pure-Java embedded HTTP server exposing a PIN-authenticated mobile-first Web Remote UI
 * on the local LAN so phones/tablets can monitor telemetry and adjust engine settings.
 *
 * Uses zero android.* / org.json.* dependencies so it is 100% testable in desktop JDK unit tests.
 */
public final class WebControlServer {

    public interface Backend {
        ConfigStore.Settings getSettings();
        void updateSettings(ConfigStore.Settings next);
        DynamicEngineService.TelemetrySnapshot getTelemetry();
        boolean isBypassActive();
        void setBypassActive(boolean bypass);
        PresetBook getPresets();
        void updatePresets(PresetBook book);
        default ProfilePresets getProfilePresets() { return ProfilePresets.defaults(getSettings()); }
        default void updateProfilePresets(ProfilePresets presets) {}
        default boolean setDolbyVisionPicMode(int mode) { return false; }
        default String checkUpdatesJson(boolean forceRefresh) { return ReleaseUpdater.emptyStatusJson("1.11.0"); }
        default String startUpdateActionJson(String action, String tag) { return "{\"error\":\"Updates unavailable\"}"; }
        default String getUpdateStateJson() { return ReleaseUpdater.emptyStatusJson("1.11.0"); }
    }

    private static final String COOKIE_NAME = "XGIMI_SID";
    private static final int MAX_SESSIONS = 16;
    private static final long SESSION_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final ThreadLocal<String> CURRENT_ORIGIN = new ThreadLocal<>();
    private static final String PWA_MANIFEST = "{\"name\":\"XGIMI Titan Noir Dynamic Engine\",\"short_name\":\"Titan Noir\",\"start_url\":\"/\",\"display\":\"standalone\",\"background_color\":\"#080B10\",\"theme_color\":\"#080B10\",\"icons\":[{\"src\":\"/icon.svg\",\"sizes\":\"any\",\"type\":\"image/svg+xml\"}]}";
    private static final String PWA_ICON_SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 128 128\"><rect width=\"128\" height=\"128\" rx=\"28\" fill=\"#080B10\"/><circle cx=\"64\" cy=\"64\" r=\"40\" fill=\"none\" stroke=\"#25D3B6\" stroke-width=\"8\"/><circle cx=\"64\" cy=\"64\" r=\"16\" fill=\"#25D3B6\"/></svg>";
    private static final int MAX_BAD_ATTEMPTS = 5;
    private static final long LOCKOUT_MS = 60_000L;
    private static final int MAX_REQUEST_BYTES = 16 * 1024;
    private static final int MAX_BACKUP_BYTES = 64 * 1024;
    private static final int MAX_HEADER_LINE_BYTES = 8192;

    private static final class SessionInfo {
        final long expiresAtMs;
        SessionInfo(long expiresAtMs) {
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class AttemptInfo {
        int badCount;
        long lockedUntilMs;
    }

    private final int requestedPort;
    private final Backend backend;
    private final SecureRandom rng = new SecureRandom();
    private final ConcurrentHashMap<String, SessionInfo> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AttemptInfo> attempts = new ConcurrentHashMap<>();

    private volatile boolean running;
    private volatile int boundPort;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService workers;

    public WebControlServer(int port, Backend backend) {
        this.requestedPort = port;
        this.backend = backend;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(requestedPort), 16);
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;
        this.workers = Executors.newFixedThreadPool(4, new ThreadFactory() {
            private int idx = 0;
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "WebCtrlWorker-" + (++idx));
                t.setDaemon(true);
                return t;
            }
        });
        this.acceptThread = new Thread(this::acceptLoop, "WebCtrlAccept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) {}
        }
        Thread at = acceptThread;
        acceptThread = null;
        if (at != null) {
            at.interrupt();
        }
        ExecutorService ex = workers;
        workers = null;
        if (ex != null) {
            ex.shutdownNow();
        }
        sessions.clear();
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return boundPort > 0 ? boundPort : requestedPort;
    }

    public void invalidateAllSessions() {
        sessions.clear();
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = serverSocket;
            if (ss == null || ss.isClosed()) break;
            try {
                Socket sock = ss.accept();
                ExecutorService ex = workers;
                if (ex != null && !ex.isShutdown()) {
                    ex.submit(() -> handleSocket(sock));
                } else {
                    sock.close();
                }
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleSocket(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(5000);
            String remoteIp = extractRemoteIp(s);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLineAscii(in, MAX_HEADER_LINE_BYTES);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendJson(out, 400, "{\"error\":\"Bad request\"}", null);
                return;
            }
            String method = parts[0].trim().toUpperCase(Locale.US);
            String rawPath = parts[1].trim();
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

            int contentLength = 0;
            String cookieHeader = null;
            String authHeader = null;
            String originHeader = null;
            int headerCount = 0;
            while (true) {
                String line = readLineAscii(in, MAX_HEADER_LINE_BYTES);
                if (line == null || line.isEmpty()) break;
                headerCount++;
                if (headerCount > 64) {
                    sendJson(out, 400, "{\"error\":\"Too many headers\"}", null);
                    return;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String val = line.substring(colon + 1).trim();
                if ("content-length".equals(name)) {
                    try {
                        contentLength = Integer.parseInt(val);
                    } catch (NumberFormatException nfe) {
                        sendJson(out, 400, "{\"error\":\"Invalid Content-Length\"}", null);
                        return;
                    }
                } else if ("cookie".equals(name)) {
                    cookieHeader = val;
                } else if ("authorization".equals(name)) {
                    authHeader = val;
                } else if ("origin".equals(name)) {
                    originHeader = val;
                }
            }
            CURRENT_ORIGIN.set(originHeader);

            if ("OPTIONS".equals(method)) {
                sendResponse(out, 204, "text/plain; charset=utf-8", new byte[0], null);
                return;
            }

            String sid = extractBearerToken(authHeader);
            if (sid == null) sid = extractCookie(cookieHeader, COOKIE_NAME);

            int maxBody = ("/api/backup".equals(path) && isAuthorized(sid))
                    ? MAX_BACKUP_BYTES : MAX_REQUEST_BYTES;
            if (contentLength < 0 || contentLength > maxBody) {
                sendJson(out, 413, "{\"error\":\"Payload too large\"}", null);
                return;
            }

            String body = "";
            if (contentLength > 0) {
                byte[] buf = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = in.read(buf, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            if ("GET".equals(method) && "/".equals(path)) {
                sendHtml(out, 200, HTML_PAGE);
                return;
            }
            if ("GET".equals(method) && "/manifest.webmanifest".equals(path)) {
                sendResponse(out, 200, "application/manifest+json; charset=utf-8",
                        PWA_MANIFEST.getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            if ("GET".equals(method) && "/icon.svg".equals(path)) {
                sendResponse(out, 200, "image/svg+xml; charset=utf-8",
                        PWA_ICON_SVG.getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            if ("GET".equals(method) && "/api/discover".equals(path)) {
                sendJson(out, 200,
                        "{\"app\":\"XgimiDynamicEngine\",\"device\":\"XGIMI Titan Noir\",\"version\":\"1.11.0\",\"port\":"
                                + getPort() + ",\"pinRequired\":" + isPinRequired() + "}",
                        null);
                return;
            }
            if ("GET".equals(method) && "/api/auth".equals(path)) {
                boolean pinOn = isPinRequired();
                boolean authed = !pinOn || isSessionValid(sid);
                sendJson(out, 200, "{\"authenticated\":" + authed + ",\"pinEnabled\":" + pinOn + ",\"version\":\"1.11.0\"}", null);
                return;
            }
            if ("POST".equals(method) && "/api/login".equals(path)) {
                handleLogin(out, remoteIp, body);
                return;
            }
            if ("POST".equals(method) && "/api/logout".equals(path)) {
                if (sid != null) sessions.remove(sid);
                String clearCookie = COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0";
                sendJson(out, 200, "{\"authenticated\":" + (!isPinRequired()) + ",\"pinEnabled\":" + isPinRequired() + "}", clearCookie);
                return;
            }
            if ("GET".equals(method) && "/api/status".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                        backend.isBypassActive()), null);
                return;
            }
            if ("GET".equals(method) && "/api/telemetry".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                sendJson(out, 200, buildTelemetryJson(backend.getTelemetry()), null);
                return;
            }
            if ("POST".equals(method) && "/api/config".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                handleUpdateConfig(out, body);
                return;
            }
            if ("POST".equals(method) && "/api/pin".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                handleUpdatePin(out, body);
                return;
            }
            if ("POST".equals(method) && "/api/dolby-mode".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                handleDolbyMode(out, body);
                return;
            }
            if ("GET".equals(method) && "/api/updates".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                boolean refresh = rawPath.contains("refresh=1");
                sendJson(out, 200,
                        refresh ? backend.checkUpdatesJson(true) : backend.getUpdateStateJson(),
                        null);
                return;
            }
            if ("POST".equals(method) && "/api/updates".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                try {
                    Map<String, Object> json = parseFlatJsonObject(body);
                    String action = (json.get("action") instanceof String) ? ((String) json.get("action")).trim() : "";
                    String tag = (json.get("tag") instanceof String) ? ((String) json.get("tag")).trim() : null;
                    if (action.isEmpty()) throw new IllegalArgumentException("Missing action");
                    sendJson(out, 200, backend.startUpdateActionJson(action, tag), null);
                } catch (IllegalArgumentException e) {
                    sendJson(out, 400, "{\"error\":\"" + jsonEscape(e.getMessage()) + "\"}", null);
                }
                return;
            }
            if ("POST".equals(method) && "/api/reset".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                handleResetDefaults(out);
                return;
            }

            if ("/api/presets".equals(path) || "/api/profile-presets".equals(path) || "/api/backup".equals(path)) {
                if (!isAuthorized(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                boolean post = "POST".equals(method);
                if (post || "GET".equals(method)) {
                    try {
                        if ("/api/backup".equals(path)) handleBackup(out, post, body);
                        else if ("/api/profile-presets".equals(path)) handleProfilePresets(out, post, body);
                        else handlePresets(out, post, body);
                    } catch (IllegalArgumentException e) {
                        sendJson(out, 400, "{\"error\":\"" + jsonEscape(e.getMessage()) + "\"}", null);
                    }
                    return;
                }
            }

            sendJson(out, 404, "{\"error\":\"Not found\"}", null);
        } catch (Exception ignored) {
            // Client dropped or timed out cleanly
        } finally {
            CURRENT_ORIGIN.remove();
        }
    }

    private void handleLogin(OutputStream out, String remoteIp, String body) throws IOException {
        if (!isPinRequired()) {
            sendJson(out, 200, "{\"authenticated\":true,\"pinEnabled\":false}", null);
            return;
        }
        long now = System.currentTimeMillis();
        AttemptInfo attempt = attempts.computeIfAbsent(remoteIp, k -> new AttemptInfo());
        synchronized (attempt) {
            if (attempt.lockedUntilMs > now) {
                long remainSec = Math.max(1L, (attempt.lockedUntilMs - now + 999L) / 1000L);
                sendJson(out, 429, "{\"error\":\"Too many invalid PIN attempts. Try again in " + remainSec + "s.\",\"retryAfterSec\":" + remainSec + "}", null);
                return;
            }
            if (attempt.lockedUntilMs > 0L && attempt.lockedUntilMs <= now) {
                attempt.lockedUntilMs = 0L;
                attempt.badCount = 0;
            }

            Map<String, Object> json;
            try {
                json = parseFlatJsonObject(body);
            } catch (IllegalArgumentException e) {
                sendJson(out, 400, "{\"error\":\"Malformed JSON\"}", null);
                return;
            }
            Object rawPin = json.get("pin");
            String submittedPin = (rawPin instanceof String) ? ((String) rawPin).trim() : "";

            ConfigStore.Settings cfg = backend.getSettings();
            String expectedPin = (cfg != null && cfg.webUiPin != null) ? cfg.webUiPin : "";

            boolean ok = ConfigStore.isValidPin(expectedPin)
                    && ConfigStore.isValidPin(submittedPin)
                    && MessageDigest.isEqual(
                            expectedPin.getBytes(StandardCharsets.UTF_8),
                            submittedPin.getBytes(StandardCharsets.UTF_8));

            if (!ok) {
                attempt.badCount++;
                if (attempt.badCount >= MAX_BAD_ATTEMPTS) {
                    attempt.lockedUntilMs = now + LOCKOUT_MS;
                    sendJson(out, 429, "{\"error\":\"Too many invalid PIN attempts. Locked for 60s.\",\"retryAfterSec\":60}", null);
                } else {
                    int left = MAX_BAD_ATTEMPTS - attempt.badCount;
                    sendJson(out, 401, "{\"error\":\"Invalid PIN (" + left + " attempts left)\"}", null);
                }
                return;
            }

            attempt.badCount = 0;
            attempt.lockedUntilMs = 0L;
        }

        String token = createSession(now);
        String setCookie = COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=86400";
        sendJson(out, 200, "{\"authenticated\":true,\"pinEnabled\":true,\"token\":\"" + jsonEscape(token) + "\"}", setCookie);
    }

    private void handleUpdatePin(OutputStream out, String body) throws IOException {
        Map<String, Object> json;
        try {
            json = parseFlatJsonObject(body);
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "{\"error\":\"Malformed JSON\"}", null);
            return;
        }
        Boolean en = asBool(json.get("enabled"));
        if (en == null) {
            sendJson(out, 400, "{\"error\":\"Missing enabled flag\"}", null);
            return;
        }
        ConfigStore.Settings current = backend.getSettings();
        if (current == null) {
            sendJson(out, 500, "{\"error\":\"Config unavailable\"}", null);
            return;
        }
        ConfigStore.Settings next = current.copy();
        if (en) {
            String pin = (json.get("pin") instanceof String) ? ((String) json.get("pin")).trim() : "";
            if (!ConfigStore.isValidPin(pin)) {
                sendJson(out, 400, "{\"error\":\"PIN must be 4 to 8 digits (0-9).\"}", null);
                return;
            }
            next.webUiPinEnabled = true;
            next.webUiPin = pin;
            backend.updateSettings(next);
            invalidateAllSessions();
            attempts.clear();
            String token = createSession(System.currentTimeMillis());
            String setCookie = COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=86400";
            sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                    backend.isBypassActive()), setCookie);
        } else {
            next.webUiPinEnabled = false;
            next.webUiPin = "";
            backend.updateSettings(next);
            invalidateAllSessions();
            attempts.clear();
            String clearCookie = COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0";
            sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                    backend.isBypassActive()), clearCookie);
        }
    }

    private void handleUpdateConfig(OutputStream out, String body) throws IOException {
        Map<String, Object> json;
        try {
            json = parseFlatJsonObject(body);
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "{\"error\":\"Malformed JSON\"}", null);
            return;
        }

        ConfigStore.Settings current = backend.getSettings();
        if (current == null) {
            sendJson(out, 500, "{\"error\":\"Config unavailable\"}", null);
            return;
        }
        ConfigStore.Settings next = current.copy();

        if (json.containsKey("bypass")) {
            Boolean v = asBool(json.get("bypass"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid bypass\"}", null); return; }
            backend.setBypassActive(v);
        }
        String invalid = SettingsCodec.apply(json, next);
        if (invalid != null) {
            sendJson(out, 400, "{\"error\":\"" + invalid + "\"}", null);
            return;
        }
        boolean settingsChanged = json.size() > (json.containsKey("bypass") ? 1 : 0);

        if (settingsChanged) {
            backend.updateSettings(next);
        }
        sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                backend.isBypassActive()), null);
    }

    private void handleDolbyMode(OutputStream out, String body) throws IOException {
        Map<String, Object> json;
        try {
            json = parseFlatJsonObject(body);
        } catch (IllegalArgumentException e) {
            sendJson(out, 400, "{\"error\":\"Malformed JSON\"}", null);
            return;
        }
        Object rawMode = json.get("mode");
        int mode = -1;
        if (rawMode instanceof Number) {
            mode = ((Number) rawMode).intValue();
        }
        if (mode < 0 || mode > 2) {
            sendJson(out, 400, "{\"error\":\"Dolby Vision mode must be 0 (Bright), 1 (Dark/Soft), or 2 (Custom).\"}", null);
            return;
        }
        backend.setDolbyVisionPicMode(mode);
        sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                backend.isBypassActive()), null);
    }

    private void handleResetDefaults(OutputStream out) throws IOException {
        ConfigStore.Settings current = backend.getSettings();
        if (current == null) {
            sendJson(out, 500, "{\"error\":\"Config unavailable\"}", null);
            return;
        }
        ConfigStore.Settings def = new ConfigStore.Settings();
        ConfigStore.applyScreenBaselineBoth(def, true);
        def.enabled = current.enabled;
        def.webUiEnabled = current.webUiEnabled;
        def.webUiPort = current.webUiPort;
        def.webUiPinEnabled = current.webUiPinEnabled;
        def.webUiPin = current.webUiPin;
        backend.setBypassActive(false);
        backend.updateSettings(def);
        sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                backend.isBypassActive()), null);
    }

    private void handlePresets(OutputStream out, boolean post, String body) throws IOException {
        PresetBook book = backend.getPresets();
        ConfigStore.Settings cur = backend.getSettings();
        if (post) {
            Map<String, Object> json = parseFlatJsonObject(body);
            String name = (json.get("name") instanceof String) ? ((String) json.get("name")).trim() : null;
            Object action = json.get("action");
            if ("apply".equals(action)) {
                if (!book.contains(name)) throw new IllegalArgumentException("Preset not found");
                cur = book.apply(name, cur);
                backend.updatePresets(book);
                backend.updateSettings(cur);
            } else if ("save".equals(action)) {
                String err = book.save(name, cur);
                if (err != null) throw new IllegalArgumentException(err);
                backend.updatePresets(book);
            } else if ("delete".equals(action)) {
                if (!book.delete(name)) throw new IllegalArgumentException("Preset not found");
                backend.updatePresets(book);
            } else {
                throw new IllegalArgumentException("Invalid action");
            }
        }
        String active = book.activeName(cur);
        StringBuilder sb = new StringBuilder("{\"active\":");
        if (active == null) sb.append("null");
        else sb.append('"').append(jsonEscape(active)).append('"');
        sb.append(",\"names\":[");
        String sep = "";
        for (String n : book.names()) {
            sb.append(sep).append('"').append(jsonEscape(n)).append('"');
            sep = ",";
        }
        sendJson(out, 200, sb.append("]}").toString(), null);
    }

    private void handleProfilePresets(OutputStream out, boolean post, String body) throws IOException {
        ProfilePresets pp = backend.getProfilePresets();
        ConfigStore.Settings cur = backend.getSettings();
        if (post) {
            Map<String, Object> json = parseFlatJsonObject(body);
            String prof = (json.get("profile") instanceof String) ? ((String) json.get("profile")).trim() : "";
            int profile;
            if ("hdr".equalsIgnoreCase(prof) || "hdr10".equalsIgnoreCase(prof)) profile = ConfigStore.PROFILE_HDR10;
            else if ("hdr10p".equalsIgnoreCase(prof) || "hdr10+".equalsIgnoreCase(prof)) profile = ConfigStore.PROFILE_HDR10_PLUS;
            else if ("dv".equalsIgnoreCase(prof) || "dolby".equalsIgnoreCase(prof)) profile = ConfigStore.PROFILE_DOLBY_VISION;
            else if ("sdr".equalsIgnoreCase(prof)) profile = ConfigStore.PROFILE_SDR;
            else throw new IllegalArgumentException("Invalid profile");
            Object rawSlot = json.get("slot");
            if (!(rawSlot instanceof Long)) throw new IllegalArgumentException("Invalid slot");
            int slot = ((Long) rawSlot).intValue();
            if (slot < 0 || slot >= ProfilePresets.SLOT_COUNT) throw new IllegalArgumentException("Invalid slot");
            Object action = json.get("action");
            if ("apply".equals(action)) {
                ConfigStore.Settings next = cur.copy();
                pp.applySlot(profile, slot, next);
                backend.updateSettings(next);
                cur = next;
            } else if ("save".equals(action)) {
                String name = (json.get("name") instanceof String) ? ((String) json.get("name")).trim() : null;
                String err = pp.saveSlot(profile, slot, name, cur);
                if (err != null) throw new IllegalArgumentException(err);
                backend.updateProfilePresets(pp);
            } else {
                throw new IllegalArgumentException("Invalid action");
            }
        }
        sendJson(out, 200, pp.toApiJson(cur), null);
    }

    private void handleBackup(OutputStream out, boolean post, String body) throws IOException {
        if (post) {
            SettingsCodec.Backup b = SettingsCodec.importBackup(body, backend.getSettings());
            if (b.presets != null) backend.updatePresets(b.presets);
            if (b.profilePresets != null) backend.updateProfilePresets(b.profilePresets);
            backend.updateSettings(b.settings);
            sendJson(out, 200, "{\"restored\":true}", null);
            return;
        }
        sendJson(out, 200, SettingsCodec.exportBackup(backend.getSettings(), backend.getPresets(), backend.getProfilePresets()), null);
    }

    private String createSession(long now) {
        if (sessions.size() >= MAX_SESSIONS) {
            Iterator<Map.Entry<String, SessionInfo>> it = sessions.entrySet().iterator();
            String oldestKey = null;
            long oldestExpiry = Long.MAX_VALUE;
            while (it.hasNext()) {
                Map.Entry<String, SessionInfo> entry = it.next();
                if (entry.getValue().expiresAtMs <= now) {
                    it.remove();
                } else if (entry.getValue().expiresAtMs < oldestExpiry) {
                    oldestExpiry = entry.getValue().expiresAtMs;
                    oldestKey = entry.getKey();
                }
            }
            if (sessions.size() >= MAX_SESSIONS && oldestKey != null) {
                sessions.remove(oldestKey);
            }
        }
        byte[] raw = new byte[32];
        rng.nextBytes(raw);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : raw) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        String token = sb.toString();
        sessions.put(token, new SessionInfo(now + SESSION_TTL_MS));
        return token;
    }

    private boolean isPinRequired() {
        ConfigStore.Settings cfg = backend.getSettings();
        return cfg != null && cfg.isWebPinActive();
    }

    private boolean isAuthorized(String sid) {
        return !isPinRequired() || isSessionValid(sid);
    }

    private boolean isSessionValid(String sid) {
        if (sid == null || sid.isEmpty()) return false;
        SessionInfo info = sessions.get(sid);
        if (info == null) return false;
        if (info.expiresAtMs <= System.currentTimeMillis()) {
            sessions.remove(sid);
            return false;
        }
        return true;
    }

    private static String extractRemoteIp(Socket s) {
        try {
            InetSocketAddress isa = (InetSocketAddress) s.getRemoteSocketAddress();
            if (isa != null && isa.getAddress() != null) {
                return isa.getAddress().getHostAddress();
            }
        } catch (Exception ignored) {}
        return "unknown";
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null) return null;
        String trimmed = authHeader.trim();
        if (trimmed.length() > 7 && trimmed.substring(0, 7).equalsIgnoreCase("Bearer ")) {
            String tok = trimmed.substring(7).trim();
            return tok.isEmpty() ? null : tok;
        }
        return null;
    }

    private static String extractCookie(String cookieHeader, String name) {
        if (cookieHeader == null || cookieHeader.isEmpty()) return null;
        String[] parts = cookieHeader.split(";");
        for (String p : parts) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim();
            if (name.equals(k)) {
                return p.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static String readLineAscii(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int prev = -1;
        while (baos.size() < maxBytes) {
            int b = in.read();
            if (b == -1) {
                return baos.size() == 0 ? null : new String(baos.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.US_ASCII);
            }
            baos.write(b);
            prev = b;
        }
        throw new IOException("Header line too long");
    }

    private static void sendHtml(OutputStream out, int code, String html) throws IOException {
        sendResponse(out, code, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), null);
    }

    private static void sendJson(OutputStream out, int code, String json, String setCookie) throws IOException {
        sendResponse(out, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8), setCookie);
    }

    private static void sendResponse(OutputStream out, int code, String contentType, byte[] body, String setCookie) throws IOException {
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 204: reason = "No Content"; break;
            case 400: reason = "Bad Request"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 413: reason = "Payload Too Large"; break;
            case 429: reason = "Too Many Requests"; break;
            default: reason = "Internal Server Error"; break;
        }
        String origin = CURRENT_ORIGIN.get();
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        if (code != 204) {
            hdr.append("Content-Type: ").append(contentType).append("\r\n");
            hdr.append("Content-Length: ").append(body.length).append("\r\n");
        }
        hdr.append("X-Content-Type-Options: nosniff\r\n");
        hdr.append("X-Frame-Options: DENY\r\n");
        hdr.append("Referrer-Policy: no-referrer\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        if (origin != null && !origin.isEmpty()) {
            hdr.append("Access-Control-Allow-Origin: ").append(origin.replaceAll("[\\r\\n]", "")).append("\r\n");
            hdr.append("Access-Control-Allow-Credentials: true\r\n");
            hdr.append("Vary: Origin\r\n");
        } else {
            hdr.append("Access-Control-Allow-Origin: *\r\n");
        }
        hdr.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        hdr.append("Access-Control-Allow-Headers: Content-Type, Authorization\r\n");
        hdr.append("Access-Control-Max-Age: 86400\r\n");
        if (setCookie != null && !setCookie.isEmpty()) {
            hdr.append("Set-Cookie: ").append(setCookie).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static void appendIntArray(StringBuilder sb, int[] arr, int expectedLen) {
        sb.append('[');
        for (int i = 0; i < expectedLen; i++) {
            if (i > 0) sb.append(',');
            sb.append((arr != null && i < arr.length) ? arr[i] : 0);
        }
        sb.append(']');
    }

    private static void appendTelemetryFields(StringBuilder sb, DynamicEngineService.TelemetrySnapshot t) {
        if (t == null) t = new DynamicEngineService.TelemetrySnapshot();
        sb.append("\"running\":").append(t.serviceRunning);
        sb.append(",\"halDisplayReady\":").append(t.halDisplayReady);
        sb.append(",\"halTvReady\":").append(t.halTvReady);
        sb.append(",\"halLutReady\":").append(t.halLutReady);
        sb.append(",\"vssOpen\":").append(t.vssOpen);
        sb.append(",\"vssBackend\":\"").append(jsonEscape(t.vssBackend)).append('"');
        sb.append(",\"lastError\":\"").append(jsonEscape(t.lastError)).append('"');
        sb.append(",\"hdr\":").append(t.isHdr);
        sb.append(",\"hdrType\":").append(t.hdrType);
        sb.append(",\"hdrLabel\":\"").append(jsonEscape(XgimiHardwareBridge.hdrTypeLabel(t.hdrType, t.isHdr))).append('"');
        sb.append(",\"dvTmaxSize\":").append(t.dvTmaxSize);
        sb.append(",\"dvTmaxGain\":").append(t.dvTmaxGain);
        sb.append(",\"dvPicMode\":").append(t.dvPicMode);
        sb.append(",\"pictureMode\":").append(t.pictureMode);
        sb.append(",\"hdrDyTone\":").append(t.hdrDyTone);
        sb.append(",\"nativeDble\":").append(t.nativeDbleType);
        sb.append(",\"dbleSuppressed\":").append(t.dbleSuppressCount);
        sb.append(",\"hwIris\":").append(t.hwIrisLevel);
        sb.append(",\"ceil\":").append(t.ceilingLaser);
        sb.append(",\"laser\":").append(t.appliedLaser);
        sb.append(",\"optRatio\":").append(String.format(Locale.US, "%.3f", t.targetOpticalRatio));
        sb.append(",\"scatterNits\":").append(String.format(Locale.US, "%.4f", t.intraSceneScatterNits));
        sb.append(",\"hwRgb\":");
        appendIntArray(sb, t.hwCurrentRgb, 3);
        sb.append(",\"lutComp\":").append(t.lutCompActive);
        sb.append(",\"gain\":").append(String.format(Locale.US, "%.2f", t.linearGain));
        sb.append(",\"codeScale\":").append(String.format(Locale.US, "%.3f", t.codeScale));
        sb.append(",\"sdrLutMode\":").append(t.sdrLutMode);
        sb.append(",\"knee\":").append(t.highlightKneePct);
        sb.append(",\"kneeMode\":").append(t.kneeMode);
        sb.append(",\"manualKnee\":").append(t.manualKneeInputPct);
        sb.append(",\"effKnee\":").append(String.format(Locale.US, "%.3f", t.effectiveKneeNorm));
        sb.append(",\"peakNits\":").append(t.measuredPeakNits);
        sb.append(",\"lowEndLift\":").append(t.lowEndLutLiftPct);
        sb.append(",\"toeMode\":").append(t.toeMode);
        sb.append(",\"trimBlend\":").append(t.trimBlendPct);
        sb.append(",\"rTrim\":").append(t.rTrimPct);
        sb.append(",\"gTrim\":").append(t.gTrimPct);
        sb.append(",\"bTrim\":").append(t.bTrimPct);
        sb.append(",\"fftb\":\"").append(jsonEscape(t.fftbState)).append('"');
        sb.append(",\"blanked\":").append(t.laserBlanked);
        sb.append(",\"maxRgb\":").append(t.maxRgb);
        sb.append(",\"apl\":").append(String.format(Locale.US, "%.2f", t.linearAplPct));
        sb.append(",\"p90\":").append(String.format(Locale.US, "%.1f", t.p90Pct));
        sb.append(",\"p95\":").append(String.format(Locale.US, "%.1f", t.p95Pct));
        sb.append(",\"p995\":").append(String.format(Locale.US, "%.1f", t.p995Pct));
        sb.append(",\"p95Peak\":").append(String.format(Locale.US, "%.1f", t.p95PeakRgbPct));
        sb.append(",\"p995Peak\":").append(String.format(Locale.US, "%.1f", t.p995PeakRgbPct));
        sb.append(",\"nbFrac\":").append(String.format(Locale.US, "%.3f", t.nearBlackDetailFrac));
        sb.append(",\"antiPump\":").append(String.format(Locale.US, "%.2f", t.varianceAntiPumpFactor));
        sb.append(",\"cut\":").append(t.fastCutActive);
        sb.append(",\"dissolveActive\":").append(t.dissolveActive);
        sb.append(",\"bypass\":").append(t.bypassActive);
        sb.append(",\"staticHold\":").append(t.staticUiHold);
        sb.append(",\"loopMs\":").append(String.format(Locale.US, "%.1f", t.loopLatencyMs));
        sb.append(",\"ts\":").append(t.timestampMs);
        sb.append(",\"lumaHist\":");
        appendIntArray(sb, t.lumaHist64, FrameMetrics.HIST_BINS);
        sb.append(",\"peakHist\":");
        appendIntArray(sb, t.peakRgbHist64, FrameMetrics.HIST_BINS);
        sb.append(",\"lutCurve\":");
        appendIntArray(sb, t.lutCurve65, 65);
        sb.append(",\"lutLow16\":");
        appendIntArray(sb, t.lutLow16, 16);
        sb.append(",\"baseCurve\":");
        appendIntArray(sb, t.baseLutCurve65, 65);
        sb.append(",\"baseLow16\":");
        appendIntArray(sb, t.baseLutLow16, 16);
        sb.append(",\"wf\":\"");
        appendHexNibbles(sb, t.wfDensity, FrameMetrics.WF_COLS * FrameMetrics.WF_BINS);
        sb.append("\",\"wfPeak\":");
        appendIntArray(sb, t.wfPeakRgb64, FrameMetrics.WF_COLS);
    }

    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private static void appendHexNibbles(StringBuilder sb, byte[] arr, int len) {
        for (int i = 0; i < len; i++) {
            int v = (arr != null && i < arr.length) ? (arr[i] & 0x0F) : 0;
            sb.append(HEX_CHARS[v]);
        }
    }

    private static String buildTelemetryJson(DynamicEngineService.TelemetrySnapshot t) {
        StringBuilder sb = new StringBuilder(4800);
        sb.append('{');
        appendTelemetryFields(sb, t);
        sb.append('}');
        return sb.toString();
    }

    private static String buildStatusJson(
            ConfigStore.Settings s,
            DynamicEngineService.TelemetrySnapshot t,
            boolean bypassActive
    ) {
        if (s == null) s = new ConfigStore.Settings();
        if (t == null) t = new DynamicEngineService.TelemetrySnapshot();
        StringBuilder sb = new StringBuilder(5600);
        sb.append("{\"version\":\"1.11.0\",\"bypass\":").append(bypassActive).append(",\"settings\":{");
        sb.append("\"enabled\":").append(s.enabled);
        sb.append(",\"bypass\":").append(bypassActive);
        sb.append(",\"webUiPinEnabled\":").append(s.isWebPinActive());
        sb.append(",\"screenSizeInches\":").append(s.hdrScreenSizeInches);
        sb.append(",\"screenGainPct\":").append(s.hdrScreenGainPct);
        sb.append(",\"sdrScreenSizeInches\":").append(s.sdrScreenSizeInches);
        sb.append(",\"sdrScreenGainPct\":").append(s.sdrScreenGainPct);
        sb.append(",\"hdrScreenSizeInches\":").append(s.hdrScreenSizeInches);
        sb.append(",\"hdrScreenGainPct\":").append(s.hdrScreenGainPct);
        sb.append(",\"hdr10pScreenSizeInches\":").append(s.hdr10pScreenSizeInches);
        sb.append(",\"hdr10pScreenGainPct\":").append(s.hdr10pScreenGainPct);
        sb.append(",\"dvScreenSizeInches\":").append(s.dvScreenSizeInches);
        sb.append(",\"dvScreenGainPct\":").append(s.dvScreenGainPct);
        sb.append(",\"hdrLookMode\":").append(s.hdrLookMode);
        sb.append(",\"hdr10pLookMode\":").append(s.hdr10pLookMode);
        sb.append(",\"dvLookMode\":").append(s.dvLookMode);
        sb.append(",\"sdrLookMode\":").append(s.sdrLookMode);
        sb.append(",\"sdrDimmingFloor\":").append(s.sdrDimmingFloor);
        sb.append(",\"sdrDimmingStrength\":").append(s.sdrDimmingStrength);
        sb.append(",\"sdrMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.sdrMaxLinearGain));
        sb.append(",\"sdrLutCompensationEnabled\":").append(s.sdrLutCompensationEnabled);
        sb.append(",\"sdrHighlightKneePct\":").append(s.sdrHighlightKneePct);
        sb.append(",\"sdrKneeMode\":").append(s.sdrKneeMode);
        sb.append(",\"sdrManualKneeInputPct\":").append(s.sdrManualKneeInputPct);
        sb.append(",\"sdrLowEndLutLiftPct\":").append(s.sdrLowEndLutLiftPct);
        sb.append(",\"sdrToeMode\":").append(s.sdrToeMode);
        sb.append(",\"sdrLutMode\":").append(s.sdrLutMode);
        sb.append(",\"hdrDimmingFloor\":").append(s.hdrDimmingFloor);
        sb.append(",\"hdrDimmingStrength\":").append(s.hdrDimmingStrength);
        sb.append(",\"hdrMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.hdrMaxLinearGain));
        sb.append(",\"hdrLutCompensationEnabled\":").append(s.hdrLutCompensationEnabled);
        sb.append(",\"hdrHighlightKneePct\":").append(s.hdrHighlightKneePct);
        sb.append(",\"hdrKneeMode\":").append(s.hdrKneeMode);
        sb.append(",\"hdrManualKneeInputPct\":").append(s.hdrManualKneeInputPct);
        sb.append(",\"hdrLowEndLutLiftPct\":").append(s.hdrLowEndLutLiftPct);
        sb.append(",\"hdrToeMode\":").append(s.hdrToeMode);
        sb.append(",\"hdr10UseNativeDtm\":").append(s.hdr10UseNativeDtm);
        sb.append(",\"hdr10St2084TrackEnabled\":").append(s.hdr10St2084TrackEnabled);
        sb.append(",\"hdrAntiClipEnabled\":").append(s.hdrAntiClipEnabled);
        sb.append(",\"hdr10NativeDtmMidtonePct\":").append(s.hdr10NativeDtmMidtonePct);
        sb.append(",\"hdr10NativeDtmHighlightPct\":").append(s.hdr10NativeDtmHighlightPct);
        sb.append(",\"hdr10pDimmingFloor\":").append(s.hdr10pDimmingFloor);
        sb.append(",\"hdr10pDimmingStrength\":").append(s.hdr10pDimmingStrength);
        sb.append(",\"hdr10pMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.hdr10pMaxLinearGain));
        sb.append(",\"hdr10pLutCompensationEnabled\":").append(s.hdr10pLutCompensationEnabled);
        sb.append(",\"hdr10pHighlightKneePct\":").append(s.hdr10pHighlightKneePct);
        sb.append(",\"hdr10pKneeMode\":").append(s.hdr10pKneeMode);
        sb.append(",\"hdr10pManualKneeInputPct\":").append(s.hdr10pManualKneeInputPct);
        sb.append(",\"hdr10pLowEndLutLiftPct\":").append(s.hdr10pLowEndLutLiftPct);
        sb.append(",\"hdr10pToeMode\":").append(s.hdr10pToeMode);
        sb.append(",\"dvDimmingFloor\":").append(s.dvDimmingFloor);
        sb.append(",\"dvDimmingStrength\":").append(s.dvDimmingStrength);
        sb.append(",\"dvMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.dvMaxLinearGain));
        sb.append(",\"dvLutCompensationEnabled\":").append(s.dvLutCompensationEnabled);
        sb.append(",\"dvHighlightKneePct\":").append(s.dvHighlightKneePct);
        sb.append(",\"dvKneeMode\":").append(s.dvKneeMode);
        sb.append(",\"dvManualKneeInputPct\":").append(s.dvManualKneeInputPct);
        sb.append(",\"dvLowEndLutLiftPct\":").append(s.dvLowEndLutLiftPct);
        sb.append(",\"dvToeMode\":").append(s.dvToeMode);
        sb.append(",\"measuredPeakNits\":").append(s.measuredPeakNits);
        sb.append(",\"laserCurveMode\":").append(s.laserCurveMode);
        sb.append(",\"brightenSpeed\":").append(s.brightenSpeed);
        sb.append(",\"dimSpeed\":").append(s.dimSpeed);
        sb.append(",\"rgbTrimMode\":").append(s.rgbTrimMode);
        sb.append(",\"lowLaserRedTrimPct\":").append(s.lowLaserRedTrimPct);
        sb.append(",\"lowLaserGreenTrimPct\":").append(s.lowLaserGreenTrimPct);
        sb.append(",\"lowLaserBlueTrimPct\":").append(s.lowLaserBlueTrimPct);
        sb.append(",\"fftbEnabled\":").append(s.fftbEnabled);
        sb.append(",\"fftbSensitivity\":").append(s.fftbSensitivity);
        sb.append(",\"fftbFadeMode\":").append(s.fftbFadeMode);
        sb.append(",\"subtitleMaskPct\":").append(s.subtitleMaskPct);
        sb.append(",\"hudEnabled\":").append(s.hudEnabled);
        sb.append(",\"blockNativeDble\":").append(s.blockNativeDble);
        sb.append(",\"opticalScatterGuardEnabled\":").append(s.opticalScatterGuardEnabled);
        sb.append(",\"irisMode\":").append(s.irisMode);
        sb.append(",\"autoIrisPerFormat\":").append(s.autoIrisPerFormat);
        sb.append(",\"sdrIrisMode\":").append(s.sdrIrisMode);
        sb.append(",\"hdrIrisMode\":").append(s.hdrIrisMode);
        sb.append(",\"hdr10pIrisMode\":").append(s.hdr10pIrisMode);
        sb.append(",\"dvIrisMode\":").append(s.dvIrisMode);
        sb.append(",\"nativeContrastRatio\":").append(s.nativeContrastRatio);
        sb.append(",\"ansiContrastRatio\":").append(s.ansiContrastRatio);
        sb.append(",\"webUiEnabled\":").append(s.webUiEnabled);
        sb.append(",\"webUiPort\":").append(s.webUiPort);
        sb.append("},\"telemetry\":{");
        appendTelemetryFields(sb, t);
        sb.append("}}");
        return sb.toString();
    }

    static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\r': sb.append("\\r"); break;
                case '\n': sb.append("\\n"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static Boolean asBool(Object o) {
        return (o instanceof Boolean) ? (Boolean) o : null;
    }

    /**
     * Minimal strict parser for flat JSON objects {"key": scalar, ...}.
     */
    static Map<String, Object> parseFlatJsonObject(String input) {
        if (input == null) throw new IllegalArgumentException("null");
        int[] pos = new int[]{0};
        int len = input.length();
        skipWs(input, pos, len);
        if (pos[0] >= len || input.charAt(pos[0]) != '{') {
            throw new IllegalArgumentException("Expected '{'");
        }
        pos[0]++;
        Map<String, Object> map = new HashMap<>();
        skipWs(input, pos, len);
        if (pos[0] < len && input.charAt(pos[0]) == '}') {
            pos[0]++;
            skipWs(input, pos, len);
            if (pos[0] != len) throw new IllegalArgumentException("Trailing chars");
            return map;
        }
        while (pos[0] < len) {
            skipWs(input, pos, len);
            String key = readJsonString(input, pos, len);
            skipWs(input, pos, len);
            if (pos[0] >= len || input.charAt(pos[0]) != ':') {
                throw new IllegalArgumentException("Expected ':'");
            }
            pos[0]++;
            skipWs(input, pos, len);
            Object val = readJsonScalar(input, pos, len);
            map.put(key, val);
            skipWs(input, pos, len);
            if (pos[0] >= len) throw new IllegalArgumentException("Unterminated object");
            char sep = input.charAt(pos[0]++);
            if (sep == '}') {
                skipWs(input, pos, len);
                if (pos[0] != len) throw new IllegalArgumentException("Trailing chars");
                return map;
            }
            if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}'");
        }
        throw new IllegalArgumentException("Unterminated object");
    }

    private static void skipWs(String s, int[] pos, int len) {
        while (pos[0] < len) {
            char c = s.charAt(pos[0]);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos[0]++;
            else break;
        }
    }

    private static String readJsonString(String s, int[] pos, int len) {
        if (pos[0] >= len || s.charAt(pos[0]) != '"') throw new IllegalArgumentException("Expected string");
        pos[0]++;
        StringBuilder sb = new StringBuilder();
        while (pos[0] < len) {
            char c = s.charAt(pos[0]++);
            if (c == '"') return sb.toString();
            if (c == '\\') {
                if (pos[0] >= len) throw new IllegalArgumentException("Bad escape");
                char e = s.charAt(pos[0]++);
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
                        if (pos[0] + 4 > len) throw new IllegalArgumentException("Bad unicode");
                        sb.append((char) Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16));
                        pos[0] += 4;
                        break;
                    default:
                        throw new IllegalArgumentException("Bad escape");
                }
            } else {
                sb.append(c);
            }
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    private static Object readJsonScalar(String s, int[] pos, int len) {
        if (pos[0] >= len) throw new IllegalArgumentException("Expected value");
        char c = s.charAt(pos[0]);
        if (c == '"') return readJsonString(s, pos, len);
        if (s.startsWith("true", pos[0])) { pos[0] += 4; return Boolean.TRUE; }
        if (s.startsWith("false", pos[0])) { pos[0] += 5; return Boolean.FALSE; }
        if (s.startsWith("null", pos[0])) { pos[0] += 4; return null; }
        int start = pos[0];
        if (c == '-') pos[0]++;
        while (pos[0] < len) {
            char d = s.charAt(pos[0]);
            if ((d >= '0' && d <= '9') || d == '.') pos[0]++;
            else break;
        }
        String num = s.substring(start, pos[0]);
        if (num.isEmpty() || "-".equals(num)) throw new IllegalArgumentException("Bad token");
        if (num.indexOf('.') >= 0) {
            return Math.round(Double.parseDouble(num));
        }
        return Long.parseLong(num);
    }

    /**
     * Returns the best non-loopback LAN IPv4 address on the projector/host, or a placeholder.
     */
    public static String getLocalLanIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return "<projector-ip>";
            for (NetworkInterface iface : Collections.list(ifaces)) {
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                for (InetAddress addr : Collections.list(addrs)) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (addr.isSiteLocalAddress()) return ip;
                        if (fallback == null) fallback = ip;
                    }
                }
            }
        } catch (SocketException ignored) {}
        return fallback != null ? fallback : "<projector-ip>";
    }

    private static final String HTML_PAGE = buildHtmlPage();

    private static String buildHtmlPage() {
        return new StringBuilder(92000)
                .append(HTML_HEAD_CSS)
                .append(HTML_TOP_AND_TABS)
                .append(HTML_SETUP_PANES)
                .append(HTML_GLOSSARY)
                .append(HTML_PROFILE_AND_BOTTOM)
                .append(HTML_SCRIPT_1)
                .append(HTML_SCRIPT_2)
                .toString();
    }

    private static final String HTML_HEAD_CSS =
            "<!doctype html>\n" +
            "<html lang=\"en\">\n" +
            "<head>\n" +
            "<meta charset=\"utf-8\">\n" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">\n" +
            "<meta name=\"theme-color\" content=\"#080B10\">\n" +
            "<meta name=\"apple-mobile-web-app-capable\" content=\"yes\">\n" +
            "<meta name=\"mobile-web-app-capable\" content=\"yes\">\n" +
            "<meta name=\"apple-mobile-web-app-status-bar-style\" content=\"black-translucent\">\n" +
            "<link rel=\"manifest\" href=\"/manifest.webmanifest\">\n" +
            "<link rel=\"icon\" href=\"/icon.svg\" type=\"image/svg+xml\">\n" +
            "<link rel=\"apple-touch-icon\" href=\"/icon.svg\">\n" +
            "<title>XGIMI Titan Noir Dynamic Engine &amp; Live Histogram</title>\n" +
            "<style>\n" +
            ":root{--bg:#080B10;--card:#111722;--card2:#0D131D;--border:#212C3D;--acc:#25D3B6;--cyan:#38BDF8;--amber:#FBBF24;--violet:#A78BFA;--text:#E6EDF5;--muted:#8899AB;--bad:#F87171;}\n" +
            "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}\n" +
            "body{margin:0;background:var(--bg);color:var(--text);font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;padding:12px;}\n" +
            "body.has-sticky{padding-bottom:74px;}\n" +
            ".sticky-bar{position:fixed;left:0;right:0;bottom:0;z-index:50;background:rgba(10,14,22,0.92);backdrop-filter:blur(10px);border-top:1px solid var(--border);padding:8px 12px;}\n" +
            ".sticky-in{max-width:740px;margin:0 auto;display:flex;align-items:center;justify-content:space-between;gap:8px;}\n" +
            ".sb-info{display:flex;align-items:center;gap:10px;min-width:0;font-size:12.5px;font-weight:700;font-variant-numeric:tabular-nums;}\n" +
            ".sb-sig{color:var(--cyan);white-space:nowrap;}\n" +
            ".sb-laser{color:var(--acc);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}\n" +
            ".sticky-bar button{flex:0 0 auto;padding:7px 12px;font-size:12px;min-width:92px;}\n" +
            ".pin-compact{padding:9px 12px;}\n" +
            ".pin-compact-row{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;}\n" +
            ".pin-compact-btns{display:flex;align-items:center;gap:6px;flex:0 0 auto;}\n" +
            ".pin-compact-btns button{padding:6px 10px;font-size:12px;min-width:0;}\n" +
            ".wrap{max-width:740px;margin:0 auto;}\n" +
            ".hdr{display:flex;align-items:center;justify-content:space-between;margin-bottom:10px;gap:8px;}\n" +
            ".title{font-size:18px;font-weight:700;color:var(--acc);}\n" +
            ".sub{font-size:12px;color:var(--muted);line-height:1.38;}\n" +
            ".hint{font-size:12px;color:var(--muted);margin:4px 0 8px;line-height:1.38;}\n" +
            ".card{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:12px;margin-bottom:10px;}\n" +
            ".label{font-size:11px;font-weight:700;letter-spacing:.7px;color:var(--muted);text-transform:uppercase;margin-bottom:7px;}\n" +
            ".row{display:flex;flex-wrap:wrap;gap:6px;margin-bottom:6px;}\n" +
            ".row:last-child{margin-bottom:0;}\n" +
            "button{appearance:none;border:1px solid var(--border);background:#182130;color:var(--text);border-radius:9px;padding:9px 10px;font-size:13px;font-weight:600;cursor:pointer;flex:1 1 auto;min-width:56px;}\n" +
            "button:active{transform:scale(.97);}\n" +
            "button.on{background:#113530;border-color:var(--acc);color:var(--acc);}\n" +
            "button.warn{background:#2E2411;border-color:var(--amber);color:var(--amber);}\n" +
            "button.danger{background:#32171D;border-color:#7A2B37;color:#FF8C96;}\n" +
            "button.primary{background:var(--acc);border-color:var(--acc);color:#061815;font-weight:700;}\n" +
            "button.big{padding:12px 12px;font-size:14px;font-weight:700;}\n" +
            "button.slot{padding:10px 8px;font-size:13px;display:flex;flex-direction:column;align-items:center;gap:2px;}\n" +
            "button.slot .s-sub{font-size:10px;color:var(--muted);font-weight:500;}\n" +
            "button.slot.on .s-sub{color:var(--acc);}\n" +
            ".pin-box{width:100%;font-size:28px;letter-spacing:10px;text-align:center;padding:12px;border-radius:10px;border:1px solid var(--border);background:#0A0E14;color:var(--text);margin-bottom:12px;}\n" +
            ".search-box,.txt-box{width:100%;padding:9px 11px;border-radius:9px;border:1px solid var(--border);background:#0A0E14;color:var(--text);font-size:13px;}\n" +
            ".search-box{margin-bottom:10px;}\n" +
            "canvas{width:100%;height:auto;display:block;border-radius:10px;border:1px solid #1E293B;background:#05080D;}\n" +
            ".vid-bar{display:flex;align-items:center;gap:8px;margin-top:8px;flex-wrap:wrap;}\n" +
            ".vid-bar input[type=range],.sld-row input[type=range]{flex:1 1 160px;accent-color:var(--acc);cursor:pointer;}\n" +
            ".sld-row{display:flex;align-items:center;gap:10px;margin:6px 0 6px;}\n" +
            ".sld-val{min-width:54px;text-align:right;font-weight:700;font-variant-numeric:tabular-nums;color:var(--cyan);}\n" +
            ".pill-grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-bottom:10px;}\n" +
            ".iris-grid{display:grid;grid-template-columns:repeat(3,1fr);gap:6px;margin-bottom:8px;}\n" +
            "@media(max-width:520px){.pill-grid{grid-template-columns:1fr;}.iris-grid{grid-template-columns:repeat(2,1fr);}}\n" +
            ".stat{background:#0B1018;border:1px solid var(--border);border-radius:10px;padding:8px 10px;}\n" +
            ".stat .k{font-size:10px;color:var(--muted);text-transform:uppercase;letter-spacing:.5px;}\n" +
            ".stat .v{font-size:13px;font-weight:700;margin-top:2px;font-variant-numeric:tabular-nums;}\n" +
            ".calc-box{background:#0B1018;border:1px solid #1E3A3D;border-radius:10px;padding:10px 12px;margin-top:8px;}\n" +
            ".calc-main{font-size:14px;font-weight:700;color:var(--acc);font-variant-numeric:tabular-nums;}\n" +
            ".calc-sub{font-size:12px;color:#B8C6D6;margin-top:3px;font-variant-numeric:tabular-nums;}\n" +
            ".msg{font-size:13px;color:var(--bad);min-height:18px;margin-top:6px;text-align:center;}\n" +
            ".hidden{display:none!important;}\n" +
            ".tier{display:inline-block;font-size:9px;font-weight:700;letter-spacing:.5px;text-transform:uppercase;padding:2px 6px;border-radius:999px;vertical-align:middle;margin-left:6px;}\n" +
            ".t-gen{background:#123338;color:var(--acc);}\n" +
            ".t-spec{background:#182B40;color:var(--cyan);}\n" +
            ".t-adv{background:#2B233D;color:var(--violet);}\n" +
            "details.card-details{background:var(--card);border:1px solid var(--border);border-radius:14px;margin-bottom:10px;overflow:hidden;}\n" +
            "details.sub-details{background:var(--card2);border:1px solid var(--border);border-radius:10px;margin-top:10px;overflow:hidden;}\n" +
            "details summary{list-style:none;cursor:pointer;padding:12px;display:flex;align-items:center;justify-content:space-between;gap:8px;user-select:none;}\n" +
            "details summary::-webkit-details-marker{display:none;}\n" +
            "details summary:hover{background:rgba(255,255,255,0.025);}\n" +
            ".sum-left{display:flex;align-items:center;gap:6px;min-width:0;flex-wrap:wrap;}\n" +
            ".sum-title{font-size:12.5px;font-weight:700;color:var(--text);letter-spacing:.2px;}\n" +
            ".sum-right{display:flex;align-items:center;gap:8px;flex:0 0 auto;}\n" +
            ".sum-badge{font-size:11px;color:var(--muted);font-variant-numeric:tabular-nums;max-width:190px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}\n" +
            ".chev{color:var(--muted);font-size:11px;transition:transform .16s ease;}\n" +
            "details[open] > summary .chev{transform:rotate(90deg);color:var(--acc);}\n" +
            ".det-body{padding:10px 12px 12px;border-top:1px solid rgba(33,44,61,0.7);}\n" +
            ".adv-sec{border-top:1px solid var(--border);margin-top:12px;padding-top:10px;}\n" +
            ".adv-sec:first-child{border-top:none;margin-top:0;padding-top:0;}\n" +
            ".tab-row{display:flex;gap:6px;flex-wrap:wrap;}\n" +
            ".tab-row button{padding:9px 8px;font-size:12.5px;min-width:0;}\n" +
            ".tab-grp{font-size:10px;font-weight:700;letter-spacing:.7px;color:var(--muted);text-transform:uppercase;margin:2px 0 6px;}\n" +
            ".tab-grid{display:grid;grid-template-columns:repeat(4,1fr);gap:8px;}\n" +
            ".tab-grid button{padding:13px 8px;font-size:14px;font-weight:700;min-height:46px;min-width:0;line-height:1.15;}\n" +
            ".tab-grid-3{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;}\n" +
            ".tab-grid-3 button{padding:13px 8px;font-size:14px;font-weight:700;min-height:46px;min-width:0;line-height:1.15;}\n" +
            "@media(max-width:520px){.tab-grid{grid-template-columns:repeat(2,1fr);}}\n" +
            ".gloss-sec{font-size:11px;font-weight:700;letter-spacing:.7px;color:var(--cyan);text-transform:uppercase;margin:14px 0 6px;}\n" +
            ".gloss-sec:first-of-type{margin-top:4px;}\n" +
            ".gloss-item{background:#0B1018;border:1px solid var(--border);border-radius:10px;padding:9px 11px;margin-bottom:7px;}\n" +
            ".gloss-head{font-size:13px;font-weight:700;color:var(--text);margin-bottom:3px;display:flex;align-items:center;flex-wrap:wrap;gap:4px;}\n" +
            ".gloss-desc{font-size:12.5px;color:#B8C6D6;line-height:1.42;}\n" +
            ".gloss-tip{font-size:11.5px;color:var(--muted);margin-top:3px;line-height:1.35;}\n" +
            "</style>\n" +
            "</head>\n" +
            "<body>\n" +
            "<div class=\"wrap\">\n" +
            "  <div class=\"hdr\">\n" +
            "    <div><div class=\"title\">XGIMI Titan Noir Dynamic Engine</div><div class=\"sub\">v1.11.0 &bull; Screen-Calibrated HDR10 / SDR Remote</div></div>\n" +
            "    <button id=\"btnLogout\" class=\"hidden\" style=\"flex:0 0 auto;padding:7px 12px;font-size:12px;\">Lock</button>\n" +
            "  </div>\n" +
            "";

    private static final String HTML_TOP_AND_TABS =
            "  <div id=\"loginView\" class=\"card hidden\">\n" +
            "    <div class=\"label\">Projector PIN Required</div>\n" +
            "    <p style=\"font-size:13px;color:var(--muted);margin:0 0 12px;\">Enter your Web Remote PIN (4&ndash;8 digits).</p>\n" +
            "    <input id=\"pinInput\" class=\"pin-box\" type=\"password\" inputmode=\"numeric\" pattern=\"[0-9]*\" maxlength=\"8\" placeholder=\"&bull;&bull;&bull;&bull;&bull;&bull;\" autocomplete=\"one-time-code\">\n" +
            "    <button id=\"btnLogin\" class=\"primary\" style=\"width:100%;\">Unlock Remote</button>\n" +
            "    <div id=\"loginMsg\" class=\"msg\"></div>\n" +
            "  </div>\n" +
            "  <div id=\"appView\" class=\"hidden\">\n" +
            "    <div class=\"card\">\n" +
            "      <div class=\"pill-grid\">\n" +
            "        <div class=\"stat\"><div class=\"k\">Mode &amp; Signal</div><div id=\"vSigState\" class=\"v\" style=\"color:var(--cyan);\">--</div></div>\n" +
            "        <div class=\"stat\"><div class=\"k\">Laser Output</div><div id=\"vLaser\" class=\"v\" style=\"color:var(--acc);\">--</div></div>\n" +
            "        <div class=\"stat\"><div class=\"k\">Projector Native</div><div id=\"vNativeState\" class=\"v\" style=\"color:var(--muted);\">--</div></div>\n" +
            "      </div>\n" +
            "      <div class=\"row\">\n" +
            "        <button id=\"btnMaster\" class=\"big\" data-k=\"enabled\">Engine: OFF</button>\n" +
            "        <button id=\"btnBypass\" class=\"big\" data-k=\"bypass\">A/B: APP (DBLE+DTM OFF)</button>\n" +
            "      </div>\n" +
            "      <div class=\"hint\" style=\"margin-bottom:0;\"><b>A/B Compare</b> switches between <b>App</b> (native DBLE &amp; Dynamic Tone Mapping OFF) and <b>Stock</b> (native DBLE &amp; Dynamic Tone Mapping ON).</div>\n" +
            "      <div style=\"border-top:1px solid var(--border);margin-top:10px;padding-top:10px;\">\n" +
            "        <div class=\"label\" style=\"margin-bottom:6px;\">Display &amp; Reset <span class=\"tier t-gen\">General</span></div>\n" +
            "        <div class=\"row\">\n" +
            "          <button id=\"btnHud\" data-k=\"hudEnabled\">TV Top HUD: ON</button>\n" +
            "          <button id=\"btnResetDefaults\" class=\"danger\" onclick=\"resetToDefaults()\">Reset to Default</button>\n" +
            "        </div>\n" +
            "        <div id=\"resetMsg\" class=\"hint\" style=\"margin-bottom:0;\"><b>TV Top HUD</b> shows or hides the live status bar on the projector screen. <b>Reset to Default</b> restores all picture, screen, iris, and dimming settings to factory defaults (keeps your PIN and saved presets).</div>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "    <div id=\"pinCard\" class=\"card pin-compact\">\n" +
            "      <div class=\"pin-compact-row\">\n" +
            "        <span class=\"label\" style=\"margin:0;\">Web Remote PIN Lock <span class=\"tier t-gen\">General</span></span>\n" +
            "        <div class=\"pin-compact-btns\">\n" +
            "          <button id=\"btnPinToggle\" onclick=\"onPinToggleClick()\">PIN: OFF (Add)</button>\n" +
            "          <button id=\"btnChangePin\" class=\"hidden\" onclick=\"togglePinInput(true)\">Change PIN</button>\n" +
            "        </div>\n" +
            "      </div>\n" +
            "      <div id=\"pinSetupRow\" class=\"row hidden\" style=\"margin-top:8px;\">\n" +
            "        <input id=\"newPinInput\" class=\"txt-box\" type=\"password\" inputmode=\"numeric\" pattern=\"[0-9]*\" maxlength=\"8\" placeholder=\"Choose 4&ndash;8 digit PIN\" style=\"flex:2 1 150px;min-width:0;\">\n" +
            "        <button id=\"btnSavePin\" class=\"primary\" style=\"flex:1 1 100px;\" onclick=\"saveCustomPin()\">Set PIN</button>\n" +
            "        <button style=\"flex:0 0 auto;\" onclick=\"togglePinInput(false)\">Cancel</button>\n" +
            "      </div>\n" +
            "      <div id=\"pinMsg\" class=\"sub hidden\" style=\"margin-top:6px;\">No PIN required by default. Enable to lock this Web Remote with your own 4&ndash;8 digit PIN.</div>\n" +
            "    </div>\n" +
            "    <div id=\"setupCard\" class=\"card\" style=\"padding:12px;\">\n" +
            "      <div class=\"tab-grp\">Setup &amp; Tools</div>\n" +
            "      <div class=\"tab-grid-3\">\n" +
            "        <button id=\"tabGlobal\" class=\"on\" onclick=\"selectTab('global',false)\">General</button>\n" +
            "        <button id=\"tabPresets\" onclick=\"selectTab('presets',false)\">Presets</button>\n" +
            "        <button id=\"tabGlossary\" onclick=\"selectTab('glossary',false)\">Glossary</button>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "";

    private static final String HTML_SETUP_PANES =
            "    <div id=\"globalPane\">\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">Brightness Baseline &amp; Auto-Iris <span class=\"tier t-gen\">General</span><span id=\"lblHwIris\" style=\"float:right;color:var(--acc);text-transform:none;letter-spacing:0;\"></span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "          <button id=\"btnAutoIris\" data-k=\"autoIrisPerFormat\">Auto-Iris per Format: OFF</button>\n" +
            "        </div>\n" +
            "        <div id=\"lblAutoIrisMap\" class=\"sub\" style=\"color:var(--cyan);margin-bottom:4px;\">SDR: f/4.0 &bull; HDR10: f/4.0 &bull; HDR10+: f/4.0 &bull; DV: f/4.0</div>\n" +
            "        <div class=\"hint\" style=\"margin-top:0;\">When ON, changing the iris inside a Picture Profile (or loading a preset) saves that F-stop for that signal format and automatically moves the physical iris when input switches. Adjust your F-stop directly under <b>Picture Profiles</b> below.</div>\n" +
            "        <div class=\"calc-box\">\n" +
            "          <div id=\"lblBaselinePeak\" class=\"calc-main\">Est. Peak: -- nits (-- fL)</div>\n" +
            "          <div id=\"lblBaselineCalc\" class=\"calc-sub\">--</div>\n" +
            "          <div id=\"lblDvTmax\" class=\"calc-sub\" style=\"color:var(--acc);margin-top:2px;\"></div>\n" +
            "        </div>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "    <div id=\"presetsPane\" class=\"hidden\">\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">Current Settings Ready to Save <span class=\"tier t-gen\">Presets</span></div>\n" +
            "        <div id=\"lblPresetsCurrent\" class=\"calc-main\" style=\"font-size:13px;\">--</div>\n" +
            "        <div class=\"hint\" style=\"margin-bottom:0;\">Each preset saves its own <b>Projector Iris F-stop</b>, <b>Look</b>, <b>Shadow Toe Mode &amp; Level</b>, and <b>Highlight Knee</b>. Loading a preset also moves the projector&rsquo;s physical iris.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">HDR10 Presets (3 Slots &bull; Includes Iris) <span class=\"tier t-gen\">HDR10</span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button id=\"pHdrBtn0\" class=\"slot\" onclick=\"applyProfileSlot('hdr',0)\"><span id=\"pHdrName0\">Dark Room</span><span id=\"pHdrMeta0\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pHdrBtn1\" class=\"slot\" onclick=\"applyProfileSlot('hdr',1)\"><span id=\"pHdrName1\">Reference</span><span id=\"pHdrMeta1\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pHdrBtn2\" class=\"slot\" onclick=\"applyProfileSlot('hdr',2)\"><span id=\"pHdrName2\">Bright Room</span><span id=\"pHdrMeta2\" class=\"s-sub\">--</span></button>\n" +
            "        </div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:4px;\">\n" +
            "          <input id=\"pHdrNameInput\" class=\"txt-box\" type=\"text\" maxlength=\"24\" placeholder=\"HDR10 preset name\" style=\"flex:2 1 150px;min-width:0;\">\n" +
            "          <button id=\"btnSaveHdrSlot\" class=\"primary\" style=\"flex:1 1 140px;\" onclick=\"saveProfileSlot('hdr')\">Save Current HDR10 + Iris</button>\n" +
            "        </div>\n" +
            "        <div id=\"pHdrMsg\" class=\"sub\">Tap a slot to load &amp; switch iris, or enter a name to save your current HDR10 + Iris settings.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">HDR10+ Presets (3 Slots &bull; Includes Iris) <span class=\"tier t-gen\">HDR10+</span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button id=\"pHdr10pBtn0\" class=\"slot\" onclick=\"applyProfileSlot('hdr10p',0)\"><span id=\"pHdr10pName0\">Dark Room</span><span id=\"pHdr10pMeta0\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pHdr10pBtn1\" class=\"slot\" onclick=\"applyProfileSlot('hdr10p',1)\"><span id=\"pHdr10pName1\">Reference</span><span id=\"pHdr10pMeta1\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pHdr10pBtn2\" class=\"slot\" onclick=\"applyProfileSlot('hdr10p',2)\"><span id=\"pHdr10pName2\">Bright Room</span><span id=\"pHdr10pMeta2\" class=\"s-sub\">--</span></button>\n" +
            "        </div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:4px;\">\n" +
            "          <input id=\"pHdr10pNameInput\" class=\"txt-box\" type=\"text\" maxlength=\"24\" placeholder=\"HDR10+ preset name\" style=\"flex:2 1 150px;min-width:0;\">\n" +
            "          <button id=\"btnSaveHdr10pSlot\" class=\"primary\" style=\"flex:1 1 140px;\" onclick=\"saveProfileSlot('hdr10p')\">Save Current HDR10+ + Iris</button>\n" +
            "        </div>\n" +
            "        <div id=\"pHdr10pMsg\" class=\"sub\">Tap a slot to load &amp; switch iris, or enter a name to save your current HDR10+ + Iris settings.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">Dolby Vision Presets (3 Slots &bull; Includes Iris) <span class=\"tier t-gen\">DV</span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button id=\"pDvBtn0\" class=\"slot\" onclick=\"applyProfileSlot('dv',0)\"><span id=\"pDvName0\">Dark Room</span><span id=\"pDvMeta0\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pDvBtn1\" class=\"slot\" onclick=\"applyProfileSlot('dv',1)\"><span id=\"pDvName1\">Reference</span><span id=\"pDvMeta1\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pDvBtn2\" class=\"slot\" onclick=\"applyProfileSlot('dv',2)\"><span id=\"pDvName2\">Bright Room</span><span id=\"pDvMeta2\" class=\"s-sub\">--</span></button>\n" +
            "        </div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:4px;\">\n" +
            "          <input id=\"pDvNameInput\" class=\"txt-box\" type=\"text\" maxlength=\"24\" placeholder=\"Dolby Vision preset name\" style=\"flex:2 1 150px;min-width:0;\">\n" +
            "          <button id=\"btnSaveDvSlot\" class=\"primary\" style=\"flex:1 1 140px;\" onclick=\"saveProfileSlot('dv')\">Save Current DV + Iris</button>\n" +
            "        </div>\n" +
            "        <div id=\"pDvMsg\" class=\"sub\">Tap a slot to load &amp; switch iris, or enter a name to save your current Dolby Vision + Iris settings.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">SDR Presets (3 Slots &bull; Includes Iris) <span class=\"tier t-gen\">SDR</span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button id=\"pSdrBtn0\" class=\"slot\" onclick=\"applyProfileSlot('sdr',0)\"><span id=\"pSdrName0\">Dark Room</span><span id=\"pSdrMeta0\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pSdrBtn1\" class=\"slot\" onclick=\"applyProfileSlot('sdr',1)\"><span id=\"pSdrName1\">Reference</span><span id=\"pSdrMeta1\" class=\"s-sub\">--</span></button>\n" +
            "          <button id=\"pSdrBtn2\" class=\"slot\" onclick=\"applyProfileSlot('sdr',2)\"><span id=\"pSdrName2\">Bright Room</span><span id=\"pSdrMeta2\" class=\"s-sub\">--</span></button>\n" +
            "        </div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:4px;\">\n" +
            "          <input id=\"pSdrNameInput\" class=\"txt-box\" type=\"text\" maxlength=\"24\" placeholder=\"SDR preset name\" style=\"flex:2 1 150px;min-width:0;\">\n" +
            "          <button id=\"btnSaveSdrSlot\" class=\"primary\" style=\"flex:1 1 140px;\" onclick=\"saveProfileSlot('sdr')\">Save Current SDR + Iris</button>\n" +
            "        </div>\n" +
            "        <div id=\"pSdrMsg\" class=\"sub\">Tap a slot to load &amp; switch iris, or enter a name to save your current SDR + Iris settings.</div>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "";

    private static final String HTML_GLOSSARY =
            "    <div id=\"glossaryPane\" class=\"hidden\">\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\">Plain-English Control Glossary</div>\n" +
            "        <div class=\"hint\" style=\"margin-top:0;\">A simple guide to what each control does to your picture and when to adjust it.</div>\n" +
            "        <input id=\"glossarySearch\" class=\"search-box\" type=\"search\" placeholder=\"Search controls (e.g. screen, iris, knee, shadow, DBLE, FFTB)...\">\n" +
            "        <div id=\"glossaryList\">\n" +
            "          <div class=\"gloss-sec\">General Setup</div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Engine ON / OFF <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Master switch for real-time dynamic laser dimming and gamma compensation.</div><div class=\"gloss-tip\">When OFF, the projector returns to normal factory laser level and a flat LUT while keeping this Web Remote reachable.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">A/B Compare: App vs Stock (DBLE &amp; Dynamic Tone Mapping) <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">One-tap visual comparison between this app and the projector&rsquo;s built-in dynamic processing.</div><div class=\"gloss-tip\"><b>App:</b> Engine active, native DBLE &amp; Dynamic Tone Mapping OFF. <b>Stock:</b> Engine paused, native DBLE &amp; Dynamic Tone Mapping ON. Note: Stock DBLE runs inside the FPGA, so Android cannot display Stock&rsquo;s live dimmed laser number.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Screen Size (100&Prime;&ndash;200&Prime;) &amp; Screen Gain (0.60&ndash;1.50) <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Located under <b>Advanced &amp; Diagnostics</b> and stored <b>independently per mode</b> (SDR, HDR10, HDR10+, Dolby Vision). Defines your screen area and gain so each profile calculates its own peak nits, foot-Lamberts (fL), and dimming baseline; Dolby Vision&rsquo;s setting also auto-syncs straight into DM4&rsquo;s tone mapper.</div><div class=\"gloss-tip\">Bigger or lower-gain screens get gentler dimming and a higher knee; smaller or higher-gain screens get deeper dimming for OLED-like blacks.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Dolby Vision &amp; HDR10+ Support <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Dedicated <b>HDR10+</b> and <b>Dolby Vision</b> tabs keep every format&rsquo;s Look, Toe, Knee, and 3 Preset slots completely independent from HDR10 and SDR.</div><div class=\"gloss-tip\">Dolby Vision DM4 screen size &amp; gain auto-sync from <b>General</b>, and the <b>Dolby Vision Picture Mode</b> switcher (Bright / Dark Soft / Custom) lives right at the top of the <b>Dolby Vision</b> tab.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">HDR10 Tone Mapping (Engine DTM vs XGIMI Native DTM) &amp; ST.2084 Track <span class=\"tier t-gen\">HDR10</span></div><div class=\"gloss-desc\">Choose between <b>Engine DTM</b> (native DTM OFF; our app handles laser dimming and highlight shoulder downstream) or <b>XGIMI Native DTM</b> (turns the projector&rsquo;s upstream DTM ON to recover 717&ndash;4,000+ nit highlights while using a gentler adaptive knee downstream).</div><div class=\"gloss-tip\">With Engine DTM selected, <b>ST.2084 Track (0&ndash;717n)</b> inverts the H0063 static curve from <code>HDR.ini</code> so 0&ndash;717 nits track true ST.2084 PQ. With XGIMI Native DTM selected, use <b>Midtone Anchor</b> (pull down DTM&rsquo;s lifted midtones) and <b>Highlight Roll-off</b> (softer vs. punchier 51%&ndash;100% shoulder) to dial in the picture.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Projector Iris Setting (Controls Physical Iris) <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Directly moves the Titan Noir&rsquo;s motorized iris and recalculates your brightness baseline automatically: <b>f/2.0</b> (3,481 lm), <b>f/3.0</b> (3,008 lm), <b>Dynamic Iris</b> (2,900 lm), <b>f/4.0</b> (2,620 lm), <b>f/5.5</b> (1,830 lm), <b>f/7.0</b> (811 lm).</div><div class=\"gloss-tip\">Also auto-syncs if you change the iris in the projector&rsquo;s own Settings menu. Dynamic Iris coordinates a safer floor (&ge;45) and max gain (&le;4.5x).</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Auto-Iris per Format <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Remembers a separate preferred iris F-stop for SDR, HDR10, HDR10+, and Dolby Vision and moves the motorized iris automatically whenever the input signal format switches.</div><div class=\"gloss-tip\">Great for running a brighter iris (e.g. f/3.0) for SDR TV/sports and a deeper iris (e.g. f/5.5) for HDR10/Dolby Vision movies.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Fade-to-Black (FFTB) &amp; Fade Time <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Turns the laser fully off during pure black transitions for true zero-light darkness, then wakes immediately on content.</div><div class=\"gloss-tip\">Choose <b>Instant (0s)</b> for immediate blackout, or <b>Fast / Cinema / Slow</b> for a smooth fade.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Subtitle Mask <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Ignores bright text in the bottom strip of the frame when measuring scene brightness.</div><div class=\"gloss-tip\">Stops white subtitles in dark movies from pumping the entire screen brighter and darker.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">TV Top HUD ON / OFF <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Shows or hides the compact live status bar along the top edge of the projector screen.</div><div class=\"gloss-tip\">Turn OFF for distraction-free viewing. Does not affect the dimming engine or this Web Remote.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Reset to Default <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Restores all picture, screen, iris, and dimming settings to factory defaults (120&Prime;, 1.00 gain, f/4.0, Standard look, Toe 0).</div><div class=\"gloss-tip\">Keeps your Web Remote PIN, master Engine ON/OFF state, and saved presets.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Web Remote PIN Lock <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Optional lock for this Web Remote. No PIN is required by default.</div><div class=\"gloss-tip\">Toggle ON to choose your own 4&ndash;8 digit PIN. You can change or remove it anytime here or from the TV app screen.</div></div>\n" +
            "          <div class=\"gloss-sec\">Picture Profiles &amp; Controls</div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Presets Tab (3 Slots Each: SDR, HDR10, HDR10+, Dolby Vision) <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Dedicated tab for saving, renaming, and recalling three presets each for SDR, HDR10, HDR10+, and Dolby Vision.</div><div class=\"gloss-tip\">Each preset saves your <b>Projector Iris F-stop</b> (e.g. f/5.5 for Dark Room, f/2.0 for Bright Room), Look, Toe Mode &amp; Level, Highlight Knee, and (for <b>HDR10</b>) your <b>Engine vs. XGIMI Native DTM</b>, <b>ST.2084 Track</b>, and <b>Midtone/Highlight</b> tuning. The TV app &amp; remote hotkey overlay cycle these same slots.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Look Modes: Dark / Standard / Bright <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Shifts dimming depth, LUT gain, and highlight knee smoothly around your screen&rsquo;s calibrated baseline.</div><div class=\"gloss-tip\"><b>Dark:</b> deepest blacks for dark rooms. <b>Standard:</b> balanced reference. <b>Bright:</b> higher floor and extra punch for ambient light.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">EOTF / Gamma Graph <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Live curve showing how input video maps to light on screen. Gray = reference, Violet = dynamic base, Teal = your live adjusted curve.</div><div class=\"gloss-tip\">On SDR, switch between <b>EOTF/Gamma</b>, <b>0-20% Toe</b> (shadow zoom), and <b>Eff Gamma</b>.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Shadow Brightness (Toe &mdash; Constant vs Dynamic) <span class=\"tier t-gen\">General</span></div><div class=\"gloss-desc\">Brightens (+) or deepens (&minus;) just-above-black shadow detail (1%&ndash;15%) without lifting pure black.</div><div class=\"gloss-tip\"><b>Constant</b> applies to all scenes. <b>Dynamic (Dark Scenes)</b> keeps bright scenes untouched and fades your Toe adjustment in only as the laser dims. Tap the number next to the slider to reset to 0.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Highlight Knee (Adaptive vs Manual) <span class=\"tier t-spec\">Specific</span></div><div class=\"gloss-desc\">Controls where bright highlights softly roll off so white clouds and lamps don&rsquo;t clip while the laser is dimmed.</div><div class=\"gloss-tip\"><b>Adaptive</b> scales automatically with laser headroom; <b>Manual</b> lets you pick the exact input % where roll-off begins. Tap the value to reset.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Anti-Clip <span class=\"tier t-spec\">HDR</span></div><div class=\"gloss-desc\">Uses a top-1% CDF geometric elbow to trim tiny (&lt;0.5%) specular spikes while keeping broad bright highlights (&gt;0.5%) untouched, plus FALL-adaptive shoulder softening and automatic Native DTM high-nit roll-off assist.</div><div class=\"gloss-tip\">Toggle ON if bright 1,500&ndash;4,000+ nit HDR clouds, snow, or skies look clipped. Leaves everyday dim HDR scenes uncompressed.</div></div>\n" +
            "          <div class=\"gloss-sec\">Advanced &amp; Diagnostics</div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Live Histogram, Waveform &amp; Telemetry <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Real-time video scopes showing pixel brightness distribution plus a 15-second laser/LUT timeline with Pause, Scrub, and Record WebM.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Transition Speeds &amp; FFTB Sensitivity <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Fine-tune how fast the laser ramps up (Brighten) vs. dims down (Dim), and how dark a frame must be before FFTB triggers.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Block Native DBLE <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Keeps the projector&rsquo;s native DBLE off during App mode so it doesn&rsquo;t fight this engine (automatically paused in Stock A/B mode).</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Low-Laser RGB Tint Trim, Diode Curve &amp; Scatter Guard <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Expert calibration tools for low-power color balance, diode efficiency droop, and lens ANSI scatter floor protection.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">SDR Curve Strategy, LUT Comp &amp; Peak Nits Override <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Overrides automatic screen calibration for expert testing (Gain + Knee vs. Dynamic Gamma, LUT toggle, manual HDR10 peak nits).</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">App Updates &amp; Version Manager <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Checks GitHub Releases directly from the projector, verifies the APK signature, and lets you upgrade in place or browse any published version.</div><div class=\"gloss-tip\">Newer/current releases install with 1 click on the projector screen (settings preserved). For older releases (downgrades), Android blocks in-place overwrites &mdash; use <b>Save .apk1 to Projector Downloads</b>, download a backup, uninstall current, then open the saved <code>.apk1</code> in File Manager.</div></div>\n" +
            "          <div class=\"gloss-item\"><div class=\"gloss-head\">Backup &amp; Restore <span class=\"tier t-adv\">Advanced</span></div><div class=\"gloss-desc\">Download or restore all settings and named presets as a JSON file (PIN is never included).</div></div>\n" +
            "        </div>\n" +
            "        <div id=\"glossaryEmpty\" class=\"sub hidden\" style=\"text-align:center;padding:12px 0;\">No controls match your search.</div>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "";

    private static final String HTML_PROFILE_AND_BOTTOM =
            "    <div id=\"profilesCard\" class=\"card\" style=\"padding:12px;\">\n" +
            "      <div class=\"hdr\" style=\"margin-bottom:6px;\">\n" +
            "        <div class=\"tab-grp\" style=\"margin:0;\">Picture Profiles</div>\n" +
            "        <button id=\"btnFollowTv\" onclick=\"enableFollowTv()\" style=\"flex:0 0 auto;padding:5px 10px;font-size:11px;min-width:0;\">Auto-Follow</button>\n" +
            "      </div>\n" +
            "      <div class=\"tab-grid\">\n" +
            "        <button id=\"tabSdr\" onclick=\"selectTab('sdr',false)\">SDR</button>\n" +
            "        <button id=\"tabHdr\" onclick=\"selectTab('hdr',false)\">HDR10</button>\n" +
            "        <button id=\"tabHdr10p\" onclick=\"selectTab('hdr10p',false)\">HDR10+</button>\n" +
            "        <button id=\"tabDv\" onclick=\"selectTab('dv',false)\">Dolby Vision</button>\n" +
            "      </div>\n" +
            "      <div id=\"tabNotice\" class=\"sub hidden\" style=\"color:var(--amber);margin-top:8px;\"></div>\n" +
            "    </div>\n" +
            "    <div id=\"profilePane\">\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"hdr\" style=\"margin-bottom:6px;\">\n" +
            "          <span class=\"label\" style=\"margin:0;\"><span id=\"profTag2\">SDR</span> Quick Presets (Includes Iris) <span class=\"tier t-gen\">General</span></span>\n" +
            "          <button onclick=\"selectTab('presets','scroll')\" style=\"flex:0 0 auto;padding:4px 10px;font-size:11px;min-width:0;\">Manage / Save</button>\n" +
            "        </div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:2px;\">\n" +
            "          <button id=\"slotBtn0\" class=\"slot\" onclick=\"applyProfileSlot(editProf,0)\"><span id=\"slotName0\">Dark Room</span><span id=\"slotMeta0\" class=\"s-sub\">f/5.5 • Dark</span></button>\n" +
            "          <button id=\"slotBtn1\" class=\"slot\" onclick=\"applyProfileSlot(editProf,1)\"><span id=\"slotName1\">Reference</span><span id=\"slotMeta1\" class=\"s-sub\">f/4.0 • Standard</span></button>\n" +
            "          <button id=\"slotBtn2\" class=\"slot\" onclick=\"applyProfileSlot(editProf,2)\"><span id=\"slotName2\">Bright Room</span><span id=\"slotMeta2\" class=\"s-sub\">f/2.0 • Bright</span></button>\n" +
            "        </div>\n" +
            "        <div id=\"slotMsg\" class=\"sub\" style=\"margin-top:4px;\">Tap to load a preset (also moves the projector iris). Use the <b>Presets</b> tab to save &amp; rename slots.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\" style=\"margin-bottom:6px;\">Projector Iris F-Stop (Controls Physical Iris)<span id=\"lblHwIrisProf\" style=\"float:right;color:var(--acc);text-transform:none;letter-spacing:0;\"></span></div>\n" +
            "        <div class=\"iris-grid\" style=\"margin-bottom:2px;\">\n" +
            "          <button data-set=\"irisMode\" data-val=\"0\">f/2.0<br><span class=\"sub\">3,481 lm</span></button>\n" +
            "          <button data-set=\"irisMode\" data-val=\"1\">f/3.0<br><span class=\"sub\">3,008 lm</span></button>\n" +
            "          <button data-set=\"irisMode\" data-val=\"5\">Dynamic Iris<br><span class=\"sub\">2,900 lm</span></button>\n" +
            "          <button data-set=\"irisMode\" data-val=\"2\">f/4.0<br><span class=\"sub\">2,620 lm</span></button>\n" +
            "          <button data-set=\"irisMode\" data-val=\"3\">f/5.5<br><span class=\"sub\">1,830 lm</span></button>\n" +
            "          <button data-set=\"irisMode\" data-val=\"4\">f/7.0<br><span class=\"sub\">811 lm</span></button>\n" +
            "        </div>\n" +
            "      </div>\n" +
            "      <div id=\"hdr10ToneCard\" class=\"card hidden\">\n" +
            "        <div class=\"label\">HDR10 Tone Mapping<span id=\"lblHdrDtmHw\" style=\"float:right;color:var(--acc);text-transform:none;letter-spacing:0;\"></span></div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button id=\"btnHdrDtmEngine\" onclick=\"patch({hdr10UseNativeDtm:false})\">Engine DTM (Our Shoulder)</button>\n" +
            "          <button id=\"btnHdrDtmNative\" onclick=\"patch({hdr10UseNativeDtm:true})\">XGIMI Native DTM</button>\n" +
            "        </div>\n" +
            "        <div id=\"hdr10St2084Row\">\n" +
            "          <div class=\"label\" style=\"margin-bottom:6px;\">HDR10 EOTF Base (0&ndash;717 nits)</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button id=\"btnHdrEotfStock\" onclick=\"patch({hdr10St2084TrackEnabled:false})\">Stock H0063 Curve</button>\n" +
            "            <button id=\"btnHdrEotfSt2084\" onclick=\"patch({hdr10St2084TrackEnabled:true})\">ST.2084 Track (0&ndash;717n)</button>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <div id=\"hdr10NativeDtmSliders\" class=\"hidden\" style=\"border-top:1px solid var(--border);margin-top:8px;padding-top:8px;\">\n" +
            "          <div class=\"label\" style=\"margin-bottom:2px;\">Midtone Anchor (Counter DTM Lift) &mdash; tap value to reset</div>\n" +
            "          <div class=\"sld-row\">\n" +
            "            <span class=\"sub\">Darker</span>\n" +
            "            <input id=\"dtmMidSlider\" type=\"range\" min=\"-20\" max=\"20\" step=\"1\" value=\"0\">\n" +
            "            <span class=\"sub\">Brighter</span>\n" +
            "            <span id=\"lblDtmMid\" class=\"sld-val\" style=\"cursor:pointer;\" onclick=\"setDtmMid(0)\" title=\"Tap to reset to 0\">0</span>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;margin-bottom:2px;\">Highlight Roll-off (51%&ndash;100%) &mdash; tap value to reset</div>\n" +
            "          <div class=\"sld-row\">\n" +
            "            <span class=\"sub\">Softer</span>\n" +
            "            <input id=\"dtmHiSlider\" type=\"range\" min=\"-20\" max=\"20\" step=\"1\" value=\"0\">\n" +
            "            <span class=\"sub\">Punchier</span>\n" +
            "            <span id=\"lblDtmHi\" class=\"sld-val\" style=\"color:var(--amber);cursor:pointer;\" onclick=\"setDtmHi(0)\" title=\"Tap to reset to 0\">0</span>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <div id=\"lblHdr10ToneHint\" class=\"hint\" style=\"margin-bottom:0;\">Engine DTM keeps XGIMI&rsquo;s native DTM off and shapes HDR10 downstream with dynamic laser dimming and our highlight shoulder.</div>\n" +
            "      </div>\n" +
            "      <div id=\"dvModeCard\" class=\"card hidden\">\n" +
            "        <div class=\"label\">Dolby Vision Picture Mode<span id=\"lblDvTmaxProf\" style=\"float:right;color:var(--acc);text-transform:none;letter-spacing:0;\"></span></div>\n" +
            "        <div class=\"row\">\n" +
            "          <button id=\"dvBtn0\" onclick=\"setDolbyMode(0)\">Bright</button>\n" +
            "          <button id=\"dvBtn1\" onclick=\"setDolbyMode(1)\">Dark (Soft)</button>\n" +
            "          <button id=\"dvBtn2\" onclick=\"setDolbyMode(2)\">Custom</button>\n" +
            "        </div>\n" +
            "        <div class=\"hint\" style=\"margin-bottom:0;\">Dolby Vision has its own independent Screen Size &amp; Gain, Look, Toe, Knee, and Presets. DM4 screen size &amp; gain auto-sync from <b>Advanced &amp; Diagnostics</b> without affecting SDR, HDR10, or HDR10+.</div>\n" +
            "      </div>\n" +
            "      <div id=\"hdr10pNote\" class=\"card hidden\" style=\"padding:10px 12px;border-color:#264653;\">\n" +
            "        <div class=\"sub\" style=\"color:var(--cyan);\"><b>HDR10+ Independent Profile</b> &mdash; Settings and presets here are separate from HDR10, Dolby Vision, and SDR. The adaptive knee stays gentler so HDR10+&rsquo;s per-scene tone mapping isn&rsquo;t double-compressed.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"label\"><span id=\"profTag3\">SDR</span> Dynamic Look (Auto-Scaled to Your Screen) <span class=\"tier t-gen\">General</span></div>\n" +
            "        <div class=\"row\">\n" +
            "          <button data-pset=\"LookMode\" data-val=\"0\" class=\"big\">Dark</button>\n" +
            "          <button data-pset=\"LookMode\" data-val=\"1\" class=\"big\">Standard</button>\n" +
            "          <button data-pset=\"LookMode\" data-val=\"2\" class=\"big\">Bright</button>\n" +
            "        </div>\n" +
            "        <div id=\"lblLookDerived\" class=\"calc-sub\" style=\"color:var(--cyan);margin-top:6px;\">--</div>\n" +
            "        <div class=\"hint\" style=\"margin-bottom:0;\"><b>Dark</b> dims deepest for dark rooms. <b>Standard</b> balances contrast and punch. <b>Bright</b> raises the floor for ambient light.</div>\n" +
            "      </div>\n" +
            "      <div class=\"card\">\n" +
            "        <div class=\"hdr\" style=\"margin-bottom:6px;flex-wrap:wrap;\">\n" +
            "          <span class=\"label\" style=\"margin:0;\"><span id=\"profTag1\">SDR</span> EOTF / Gamma Curve &amp; Tone Shaping</span>\n" +
            "          <div id=\"eotfModeBar\" style=\"display:flex;gap:4px;\">\n" +
            "            <button id=\"em_eotf\" class=\"on\" onclick=\"setEotfMode('eotf')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">EOTF/Gamma</button>\n" +
            "            <button id=\"em_toe\" onclick=\"setEotfMode('toe')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">0-20% Toe</button>\n" +
            "            <button id=\"em_gamma\" onclick=\"setEotfMode('gamma')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Eff Gamma</button>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <canvas id=\"eotfCanvas\" width=\"640\" height=\"270\" style=\"margin-bottom:10px;\"></canvas>\n" +
            "        <div class=\"label\" style=\"margin-bottom:6px;\">Shadow Brightness (Toe) &mdash; tap value to reset</div>\n" +
            "        <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "          <button data-pset=\"ToeMode\" data-val=\"0\">Constant (All Scenes)</button>\n" +
            "          <button data-pset=\"ToeMode\" data-val=\"1\">Dynamic (Dark Scenes)</button>\n" +
            "        </div>\n" +
            "        <div class=\"sld-row\">\n" +
            "          <span class=\"sub\">-20</span>\n" +
            "          <input id=\"lowEndSlider\" type=\"range\" min=\"-20\" max=\"20\" step=\"1\" value=\"0\">\n" +
            "          <span class=\"sub\">+20</span>\n" +
            "          <span id=\"lblLowEnd\" class=\"sld-val\" style=\"cursor:pointer;\" onclick=\"setLowEnd(0)\" title=\"Tap to reset to 0\">0</span>\n" +
            "        </div>\n" +
            "        <div id=\"lblToeInfo\" class=\"sub\">Constant &mdash; applies to all scenes (keeps pure black at zero).</div>\n" +
            "        <div id=\"kneeBlock\" style=\"border-top:1px solid var(--border);margin-top:10px;padding-top:10px;\">\n" +
            "          <div class=\"label\" style=\"margin-bottom:6px;\"><span id=\"profTag5\">SDR</span> Highlight Knee (tap value to reset)</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "            <button data-pset=\"KneeMode\" data-val=\"0\">Adaptive (Headroom)</button>\n" +
            "            <button data-pset=\"KneeMode\" data-val=\"1\">Manual (Input %)</button>\n" +
            "          </div>\n" +
            "          <div class=\"sld-row\">\n" +
            "            <span id=\"lblKneeMin\" class=\"sub\">55%</span>\n" +
            "            <input id=\"kneeSlider\" type=\"range\" min=\"55\" max=\"90\" step=\"1\" value=\"75\">\n" +
            "            <span id=\"lblKneeMax\" class=\"sub\">90%</span>\n" +
            "            <span id=\"lblKnee\" class=\"sld-val\" style=\"color:var(--amber);cursor:pointer;\" onclick=\"resetKnee()\" title=\"Tap to reset\">75%</span>\n" +
            "          </div>\n" +
            "          <div id=\"lblKneeInfo\" class=\"sub\">Adaptive headroom &mdash; auto-scales with laser dimming.</div>\n" +
            "          <div id=\"antiClipRow\" class=\"hidden\" style=\"border-top:1px solid var(--border);margin-top:10px;padding-top:10px;\">\n" +
            "            <div class=\"row\" style=\"margin-bottom:4px;\">\n" +
            "              <button id=\"btnAntiClip\" data-k=\"hdrAntiClipEnabled\">Anti-Clip: OFF</button>\n" +
            "            </div>\n" +
            "            <div class=\"sub\">Top-1% CDF elbow trims tiny (&lt;0.5%) specular spikes while softening broad high-nit highlights to prevent HDR clipping.</div>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "      </div>\n" +
            "    </div>\n" +
            "    <div id=\"fftbCard\" class=\"card\">\n" +
            "      <div class=\"label\">Fade-to-Black (FFTB) &amp; Subtitles <span class=\"tier t-gen\">General</span></div>\n" +
            "      <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "        <button id=\"btnFftb\" data-k=\"fftbEnabled\">Fade-to-Black (FFTB): ON</button>\n" +
            "      </div>\n" +
            "      <div class=\"label\" style=\"margin-top:6px;margin-bottom:4px;\">FFTB Fade-to-Black Time</div>\n" +
            "      <div class=\"row\">\n" +
            "        <button data-set=\"fftbFadeMode\" data-val=\"0\">Instant (0s)</button>\n" +
            "        <button data-set=\"fftbFadeMode\" data-val=\"1\">Fast (0.5s)</button>\n" +
            "        <button data-set=\"fftbFadeMode\" data-val=\"2\">Cinema (1.0s)</button>\n" +
            "        <button data-set=\"fftbFadeMode\" data-val=\"3\">Slow (2.0s)</button>\n" +
            "      </div>\n" +
            "      <div class=\"hint\">Turns the laser fully off on pure black frames for true zero-light blackouts.</div>\n" +
            "      <div class=\"label\" style=\"margin-top:8px;margin-bottom:4px;\">Subtitle Mask</div>\n" +
            "      <div class=\"row\">\n" +
            "        <button data-set=\"subtitleMaskPct\" data-val=\"0\">0%</button>\n" +
            "        <button data-set=\"subtitleMaskPct\" data-val=\"8\">8%</button>\n" +
            "        <button data-set=\"subtitleMaskPct\" data-val=\"14\">14%</button>\n" +
            "        <button data-set=\"subtitleMaskPct\" data-val=\"20\">20%</button>\n" +
            "      </div>\n" +
            "      <div class=\"hint\" style=\"margin-bottom:0;\">Ignores bright subtitles in the bottom strip so they don&rsquo;t pump screen brightness.</div>\n" +
            "    </div>\n" +
            "    <details id=\"advDiagDrawer\" class=\"card-details\">\n" +
            "      <summary>\n" +
            "        <span class=\"sum-left\"><span class=\"sum-title\">Advanced &amp; Diagnostics</span><span class=\"tier t-adv\">Advanced</span></span>\n" +
            "        <span class=\"sum-right\"><span id=\"bSignal\" class=\"sum-badge\">Scopes &bull; Tuning &bull; Backup</span><span class=\"chev\">&#9654;</span></span>\n" +
            "      </summary>\n" +
            "      <div class=\"det-body\">\n" +
            "        <details id=\"scopesDrawer\" class=\"sub-details\" style=\"margin-top:0;\">\n" +
            "          <summary>\n" +
            "            <span class=\"sum-left\"><span class=\"sum-title\">Live Histogram, Waveform &amp; Telemetry</span><span class=\"tier t-adv\">Scope</span></span>\n" +
            "            <span class=\"sum-right\"><span id=\"lblScopeBadge\" class=\"sum-badge\">--</span><span class=\"chev\">&#9654;</span></span>\n" +
            "          </summary>\n" +
            "          <div class=\"det-body\">\n" +
            "            <div class=\"hdr\" style=\"margin-bottom:6px;flex-wrap:wrap;\">\n" +
            "              <span id=\"scopeTitle\" class=\"label\" style=\"margin:0;\">Live Histogram &amp; Active LUT</span>\n" +
            "              <div style=\"display:flex;align-items:center;gap:6px;\">\n" +
            "                <button id=\"sm_hist\" class=\"on\" onclick=\"setScopeMode('hist')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Histogram</button>\n" +
            "                <button id=\"sm_wave\" onclick=\"setScopeMode('wave')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Waveform</button>\n" +
            "              </div>\n" +
            "            </div>\n" +
            "            <canvas id=\"histCanvas\" width=\"640\" height=\"360\"></canvas>\n" +
            "            <div class=\"vid-bar\">\n" +
            "              <button id=\"btnPause\" style=\"flex:0 0 auto;\">Pause</button>\n" +
            "              <input id=\"scrub\" type=\"range\" min=\"0\" max=\"0\" value=\"0\">\n" +
            "              <span id=\"scrubInfo\" class=\"sub\" style=\"min-width:74px;text-align:right;\">LIVE</span>\n" +
            "              <button id=\"btnRec\" style=\"flex:0 0 auto;\">Record WebM</button>\n" +
            "            </div>\n" +
            "            <div class=\"pill-grid\" style=\"margin-top:8px;margin-bottom:0;\">\n" +
            "              <div class=\"stat\"><div class=\"k\">256-pt LUT &amp; Toe</div><div id=\"vLut\" class=\"v\" style=\"color:var(--cyan);\">--</div></div>\n" +
            "              <div class=\"stat\"><div class=\"k\">FFTB / Mode / Trim</div><div id=\"vFftb\" class=\"v\" style=\"color:var(--amber);\">--</div></div>\n" +
            "              <div class=\"stat\"><div class=\"k\">Scene &amp; Loop</div><div id=\"vDiag\" class=\"v\" style=\"color:var(--muted);\">--</div></div>\n" +
            "            </div>\n" +
            "          </div>\n" +
            "        </details>\n" +
            "        <div id=\"screenCalibSec\" class=\"adv-sec\">\n" +
            "          <div class=\"label\"><span id=\"profTag6\">SDR</span> Screen Size &amp; Gain Calibration</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "            <button id=\"scTabSdr\" onclick=\"selectTab('sdr',false)\">SDR</button>\n" +
            "            <button id=\"scTabHdr\" onclick=\"selectTab('hdr',false)\">HDR10</button>\n" +
            "            <button id=\"scTabHdr10p\" onclick=\"selectTab('hdr10p',false)\">HDR10+</button>\n" +
            "            <button id=\"scTabDv\" onclick=\"selectTab('dv',false)\">Dolby Vision</button>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;margin-bottom:2px;\">Screen Size (16:9 Diagonal)</div>\n" +
            "          <div class=\"sld-row\">\n" +
            "            <span class=\"sub\">100&Prime;</span>\n" +
            "            <input id=\"screenSizeSlider\" type=\"range\" min=\"100\" max=\"200\" step=\"5\" value=\"120\">\n" +
            "            <span class=\"sub\">200&Prime;</span>\n" +
            "            <span id=\"lblScreenSize\" class=\"sld-val\">120&Prime;</span>\n" +
            "          </div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:8px;\">\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"100\">100&Prime;</button>\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"120\">120&Prime;</button>\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"135\">135&Prime;</button>\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"150\">150&Prime;</button>\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"180\">180&Prime;</button>\n" +
            "            <button data-pset=\"ScreenSizeInches\" data-val=\"200\">200&Prime;</button>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-bottom:2px;\">Screen Gain</div>\n" +
            "          <div class=\"sld-row\">\n" +
            "            <span class=\"sub\">0.60</span>\n" +
            "            <input id=\"screenGainSlider\" type=\"range\" min=\"60\" max=\"150\" step=\"5\" value=\"100\">\n" +
            "            <span class=\"sub\">1.50</span>\n" +
            "            <span id=\"lblScreenGain\" class=\"sld-val\">1.00</span>\n" +
            "          </div>\n" +
            "          <div class=\"row\">\n" +
            "            <button data-pset=\"ScreenGainPct\" data-val=\"60\">0.6</button>\n" +
            "            <button data-pset=\"ScreenGainPct\" data-val=\"80\">0.8</button>\n" +
            "            <button data-pset=\"ScreenGainPct\" data-val=\"100\">1.0</button>\n" +
            "            <button data-pset=\"ScreenGainPct\" data-val=\"110\">1.1</button>\n" +
            "            <button data-pset=\"ScreenGainPct\" data-val=\"130\">1.3</button>\n" +
            "          </div>\n" +
            "          <div class=\"hint\" style=\"margin-bottom:0;\">Saved independently per mode (SDR, HDR10, HDR10+, Dolby Vision). Dolby Vision&rsquo;s setting also syncs directly to DM4 Tmax.</div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">Transition Speeds</div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;\">Brighten Speed (Dark &rarr; Bright)</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button data-set=\"brightenSpeed\" data-val=\"0\">Low (Smooth)</button>\n" +
            "            <button data-set=\"brightenSpeed\" data-val=\"1\">Medium</button>\n" +
            "            <button data-set=\"brightenSpeed\" data-val=\"2\">High (Fast)</button>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;\">Dim Speed (Bright &rarr; Dark)</div>\n" +
            "          <div class=\"row\">\n" +
            "            <button data-set=\"dimSpeed\" data-val=\"0\">Low (Smooth)</button>\n" +
            "            <button data-set=\"dimSpeed\" data-val=\"1\">Medium</button>\n" +
            "            <button data-set=\"dimSpeed\" data-val=\"2\">High (Fast)</button>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">FFTB Sensitivity &amp; Display Guard</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button data-set=\"fftbSensitivity\" data-val=\"0\">Strict</button>\n" +
            "            <button data-set=\"fftbSensitivity\" data-val=\"1\">Balanced</button>\n" +
            "            <button data-set=\"fftbSensitivity\" data-val=\"2\">VideoBlack</button>\n" +
            "            <button data-set=\"fftbSensitivity\" data-val=\"3\">Aggressive</button>\n" +
            "          </div>\n" +
            "          <div class=\"row\">\n" +
            "            <button id=\"btnBlockDble\" data-k=\"blockNativeDble\">Block Native DBLE: ON</button>\n" +
            "          </div>\n" +
            "          <div id=\"lblDbleLive\" class=\"sub\" style=\"margin-top:4px;\">DBLE --</div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">Low-Laser RGB Tint Trim (&lt; 250 / 1000)</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button data-set=\"rgbTrimMode\" data-val=\"0\">Uniform</button>\n" +
            "            <button data-set=\"rgbTrimMode\" data-val=\"1\">Shadow-Bias</button>\n" +
            "            <button onclick=\"resetRgbTrim()\">Reset R/G/B (0)</button>\n" +
            "          </div>\n" +
            "          <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#F87171;\">Red</span><input id=\"sldR\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblR\" class=\"sld-val\" style=\"color:#F87171;\">0%</span></div>\n" +
            "          <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#4ADE80;\">Green</span><input id=\"sldG\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblG\" class=\"sld-val\" style=\"color:#4ADE80;\">0%</span></div>\n" +
            "          <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#60A5FA;\">Blue</span><input id=\"sldB\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblB\" class=\"sld-val\" style=\"color:#60A5FA;\">0%</span></div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">Laser Diode Curve &amp; Scatter Guard</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button data-set=\"laserCurveMode\" data-val=\"0\">Linear</button>\n" +
            "            <button data-set=\"laserCurveMode\" data-val=\"1\">Diode Soft</button>\n" +
            "            <button data-set=\"laserCurveMode\" data-val=\"2\">Diode Deep</button>\n" +
            "          </div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button id=\"btnScatterGuard\" data-k=\"opticalScatterGuardEnabled\">ANSI Scatter Guard: OFF</button>\n" +
            "            <span id=\"lblScatterLive\" class=\"sub\" style=\"align-self:center;padding:0 6px;\">OFF</span>\n" +
            "          </div>\n" +
            "          <div id=\"scatterOpts\" class=\"hidden\">\n" +
            "            <div class=\"label\">Native Contrast (:1)</div>\n" +
            "            <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "              <button data-set=\"nativeContrastRatio\" data-val=\"2200\">2200</button>\n" +
            "              <button data-set=\"nativeContrastRatio\" data-val=\"3000\">3000</button>\n" +
            "              <button data-set=\"nativeContrastRatio\" data-val=\"3900\">3900</button>\n" +
            "              <button data-set=\"nativeContrastRatio\" data-val=\"4900\">4900</button>\n" +
            "              <button data-set=\"nativeContrastRatio\" data-val=\"6000\">6000</button>\n" +
            "            </div>\n" +
            "            <div class=\"label\">ANSI Contrast (:1)</div>\n" +
            "            <div class=\"row\">\n" +
            "              <button data-set=\"ansiContrastRatio\" data-val=\"600\">600</button>\n" +
            "              <button data-set=\"ansiContrastRatio\" data-val=\"680\">680</button>\n" +
            "              <button data-set=\"ansiContrastRatio\" data-val=\"760\">760</button>\n" +
            "              <button data-set=\"ansiContrastRatio\" data-val=\"830\">830</button>\n" +
            "              <button data-set=\"ansiContrastRatio\" data-val=\"900\">900</button>\n" +
            "            </div>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">Expert Curve &amp; LUT Overrides</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button id=\"btnSdrLut\" onclick=\"toggleLut('sdr')\">SDR LUT Comp: ON</button>\n" +
            "            <button id=\"btnHdrLut\" onclick=\"toggleLut('hdr')\">HDR10 LUT Comp: ON</button>\n" +
            "          </div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button id=\"btnHdr10pLut\" onclick=\"toggleLut('hdr10p')\">HDR10+ LUT Comp: ON</button>\n" +
            "            <button id=\"btnDvLut\" onclick=\"toggleLut('dv')\">Dolby Vision LUT: ON</button>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;\">SDR Curve Strategy</div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button data-set=\"sdrLutMode\" data-val=\"0\">Gain + Knee</button>\n" +
            "            <button data-set=\"sdrLutMode\" data-val=\"1\">Dynamic Gamma</button>\n" +
            "          </div>\n" +
            "          <div class=\"label\" style=\"margin-top:4px;\">HDR Peak Nits Override</div>\n" +
            "          <div class=\"row\">\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"100\">100</button>\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"140\">140</button>\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"170\">170</button>\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"200\">200</button>\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"250\">250</button>\n" +
            "            <button data-set=\"measuredPeakNits\" data-val=\"300\">300</button>\n" +
            "          </div>\n" +
            "        </div>\n" +
            "        <div id=\"updatesSec\" class=\"adv-sec\">\n" +
            "          <div class=\"label\">App Updates &amp; Version Manager<span id=\"lblCurVer\" style=\"float:right;color:var(--acc);text-transform:none;letter-spacing:0;\">Installed: v1.11.0</span></div>\n" +
            "          <div class=\"row\" style=\"margin-bottom:6px;\">\n" +
            "            <button id=\"btnCheckUpdates\" onclick=\"checkGitHubUpdates()\">Check GitHub for Updates</button>\n" +
            "          </div>\n" +
            "          <div id=\"lblUpdateStatus\" class=\"sub\">Tap Check GitHub to check for newer releases or browse all published versions.</div>\n" +
            "          <div id=\"releasePickerWrap\" class=\"hidden\" style=\"margin-top:8px;\">\n" +
            "            <div class=\"label\" style=\"margin-bottom:4px;\">Published Versions (GitHub Releases)</div>\n" +
            "            <select id=\"selReleaseVer\" class=\"txt-box\" style=\"margin-bottom:6px;\" onchange=\"renderSelectedRelease()\"></select>\n" +
            "            <div id=\"releaseNotesBox\" class=\"calc-box\" style=\"margin-top:0;margin-bottom:8px;\">\n" +
            "              <div id=\"relMetaLine\" class=\"calc-main\" style=\"font-size:12.5px;\">--</div>\n" +
            "              <div id=\"relNotesText\" class=\"calc-sub\" style=\"white-space:pre-wrap;margin-top:4px;\"></div>\n" +
            "              <div style=\"margin-top:6px;\"><a id=\"relDlLink\" href=\"#\" target=\"_blank\" rel=\"noopener noreferrer\" style=\"font-size:11.5px;color:var(--cyan);\">Direct APK Download</a></div>\n" +
            "            </div>\n" +
            "            <div class=\"row\">\n" +
            "              <button id=\"btnInstallVer\" class=\"primary\" onclick=\"installSelectedRelease()\">Install Selected Version</button>\n" +
            "              <button id=\"btnSaveApk1\" class=\"warn hidden\" onclick=\"saveSelectedApk1()\">Save .apk1 to Projector Downloads</button>\n" +
            "              <button id=\"btnUninstallCur\" class=\"danger hidden\" onclick=\"uninstallForDowngrade()\">Uninstall Current (for Downgrade)</button>\n" +
            "            </div>\n" +
            "            <div id=\"downgradeHint\" class=\"sub hidden\" style=\"margin-top:4px;color:var(--amber);\"></div>\n" +
            "          </div>\n" +
            "          <div id=\"updateProgressMsg\" class=\"sub\" style=\"margin-top:6px;\"></div>\n" +
            "        </div>\n" +
            "        <div class=\"adv-sec\">\n" +
            "          <div class=\"label\">Backup &amp; Restore</div>\n" +
            "          <div class=\"row\">\n" +
            "            <button id=\"btnBackup\">Download Backup</button>\n" +
            "            <button id=\"btnRestore\">Restore Backup</button>\n" +
            "            <input id=\"restoreFile\" type=\"file\" accept=\".json,application/json\" class=\"hidden\">\n" +
            "          </div>\n" +
            "          <div id=\"presetInfo\" class=\"sub\" style=\"margin-top:4px;\">Backups save all settings and named presets (except the PIN).</div>\n" +
            "        </div>\n" +
            "      </div>\n" +
            "    </details>\n" +
            "    <div id=\"appMsg\" class=\"msg\"></div>\n" +
            "  </div>\n" +
            "  <div id=\"stickyBar\" class=\"sticky-bar hidden\">\n" +
            "    <div class=\"sticky-in\">\n" +
            "      <div class=\"sb-info\">\n" +
            "        <span id=\"sbSig\" class=\"sb-sig\">--</span>\n" +
            "        <span id=\"sbLaser\" class=\"sb-laser\">--</span>\n" +
            "      </div>\n" +
            "      <button id=\"sbAbBtn\" onclick=\"toggleBypassSticky()\">A/B: APP</button>\n" +
            "    </div>\n" +
            "  </div>\n" +
            "</div>\n" +
            "";

    private static final String HTML_SCRIPT_1 =
            "<script>\n" +
            "let cfgState=null,frames=[],paused=false,scrubIdx=-1,telTimer=null,cfgTimer=null,recorder=null,recChunks=[];\n" +
            "let cfgEpoch=0,patchInFlight=0,pinEnabled=false,pinMsgSticky=false,updState=null,updPollTimer=null;\n" +
            "let animLuma=new Array(64).fill(0),animPeak=new Array(64).fill(0),lastTel=null;\n" +
            "let lowEndDragging=false,lowEndTimer=null,kneeDragging=false,kneeTimer=null,sizeDragging=false,sizeTimer=null,gainDragging=false,gainTimer=null;\n" +
            "let dtmMidDragging=false,dtmMidTimer=null,dtmHiDragging=false,dtmHiTimer=null;\n" +
            "let editProf='sdr',setupTab='global',followTv=true,eotfMode='eotf',scopeMode='hist';\n" +
            "let profilePresets=null,selectedSlot={sdr:1,hdr:1,hdr10p:1,dv:1};\n" +
            "const PROF_LIST=['sdr','hdr','hdr10p','dv'];\n" +
            "const PROF_META={sdr:{cap:'Sdr',lbl:'SDR',act:'sdrActive'},hdr:{cap:'Hdr',lbl:'HDR10',act:'hdrActive'},hdr10p:{cap:'Hdr10p',lbl:'HDR10+',act:'hdr10pActive'},dv:{cap:'Dv',lbl:'Dolby Vision',act:'dvActive'}};\n" +
            "const IRIS_LM=[3481,3008,2620,1830,811,2900];\n" +
            "const IRIS_LBL=['f/2.0','f/3.0','f/4.0','f/5.5','f/7.0','Dynamic'];\n" +
            "const LOOK_LBL=['Dark','Standard','Bright'];\n" +
            "const $=id=>document.getElementById(id);\n" +
            "function fmtSigned(v){v=Number(v)||0;return v>0?('+'+v):String(v);}\n" +
            "function setEotfMode(m){eotfMode=m;['eotf','toe','gamma'].forEach(k=>{const b=$('em_'+k);if(b)b.className=(k===m?'on':'');});}\n" +
            "function setScopeMode(m){scopeMode=m;$('sm_hist').className=(m==='hist'?'on':'');$('sm_wave').className=(m==='wave'?'on':'');$('scopeTitle').textContent=(m==='wave')?'Live Luma Waveform':'Live Histogram & Active LUT';}\n" +
            "function pKey(suffix){return (PROF_META[editProf]?editProf:'sdr')+suffix;}\n" +
            "function liveProfileFromTel(t){if(!t)return 'sdr';if(t.hdrType===2)return 'dv';if(t.hdrType===5||t.hdrType===6)return 'hdr10p';return t.hdr?'hdr':'sdr';}\n" +
            "function isProfName(p){return p==='sdr'||p==='hdr'||p==='hdr10p'||p==='dv';}\n" +
            "function selectTab(p,fromFollow){\n" +
            "  if(p==='global'||p==='presets'||p==='glossary'){\n" +
            "    setupTab=p;\n" +
            "    if(fromFollow==='scroll'&&$('setupCard'))$('setupCard').scrollIntoView({behavior:'smooth',block:'start'});\n" +
            "  }\n" +
            "  else if(isProfName(p)){editProf=p;followTv=!!fromFollow;}\n" +
            "  if(cfgState)renderCfg(cfgState);\n" +
            "}\n" +
            "function enableFollowTv(){\n" +
            "  followTv=true;\n" +
            "  const tel=lastTel||(cfgState&&cfgState.telemetry);\n" +
            "  editProf=liveProfileFromTel(tel);\n" +
            "  if(cfgState)renderCfg(cfgState);\n" +
            "}\n" +
            "function showAuth(ok,pinOn){\n" +
            "  if(pinOn!==undefined)pinEnabled=!!pinOn;\n" +
            "  $('loginView').classList.toggle('hidden',ok);\n" +
            "  $('appView').classList.toggle('hidden',!ok);\n" +
            "  const sb=$('stickyBar');if(sb)sb.classList.toggle('hidden',!ok);\n" +
            "  document.body.classList.toggle('has-sticky',!!ok);\n" +
            "  $('btnLogout').classList.toggle('hidden',!(ok&&pinEnabled));\n" +
            "  if(ok){pollTel();pollCfg();loadUpdateState();requestAnimationFrame(drawLoop);}else{clearTimeout(telTimer);clearTimeout(cfgTimer);clearTimeout(updPollTimer);}\n" +
            "}\n" +
            "function toggleBypassSticky(){if(!cfgState)return;patch({bypass:!cfgState.bypass});}\n" +
            "function fmtBytes(b){b=Number(b)||0;return b>=1048576?((b/1048576).toFixed(2)+' MB'):(Math.max(1,Math.round(b/1024))+' KB');}\n" +
            "async function loadUpdateState(){try{const d=await req('/api/updates');renderUpdateState(d);}catch(_){}}\n" +
            "async function checkGitHubUpdates(){\n" +
            "  const btn=$('btnCheckUpdates');if(btn){btn.disabled=true;btn.textContent='Checking GitHub...';}\n" +
            "  if($('lblUpdateStatus'))$('lblUpdateStatus').textContent='Fetching published releases from GitHub...';\n" +
            "  try{const d=await req('/api/updates?refresh=1');renderUpdateState(d);}\n" +
            "  catch(e){if($('lblUpdateStatus'))$('lblUpdateStatus').textContent='Update check failed: '+e.message;}\n" +
            "  finally{if(btn){btn.disabled=false;btn.textContent='Check GitHub for Updates';}}\n" +
            "}\n" +
            "function renderUpdateState(d){\n" +
            "  if(!d)return;updState=d;\n" +
            "  const cv=$('lblCurVer');if(cv)cv.textContent='Installed: v'+(d.currentVersion||'1.11.0');\n" +
            "  const stEl=$('lblUpdateStatus');\n" +
            "  const list=d.releases||[];\n" +
            "  if(stEl){\n" +
            "    if(d.updateAvailable&&d.latestTag){stEl.style.color='var(--acc)';stEl.textContent='Update available: '+d.latestTag+' (installed v'+d.currentVersion+').';}\n" +
            "    else if(list.length>0){stEl.style.color='var(--cyan)';stEl.textContent='Up to date (v'+d.currentVersion+'). '+list.length+' published version'+(list.length===1?'':'s')+' available below.';}\n" +
            "    else if(d.message){stEl.style.color=(d.state==='error'?'var(--bad)':'var(--muted)');stEl.textContent=d.message;}\n" +
            "  }\n" +
            "  const wrap=$('releasePickerWrap'),sel=$('selReleaseVer');\n" +
            "  if(wrap&&sel){\n" +
            "    wrap.classList.toggle('hidden',list.length===0);\n" +
            "    if(list.length>0){\n" +
            "      const prev=sel.value;\n" +
            "      sel.innerHTML='';\n" +
            "      list.forEach(r=>{\n" +
            "        const o=document.createElement('option');\n" +
            "        o.value=r.tagName;\n" +
            "        const badge=r.relation==='newer'?' (Newer)':(r.relation==='current'?' (Current)':' (Older)');\n" +
            "        o.textContent=r.tagName+badge+(r.prerelease?' [Pre]':'');\n" +
            "        sel.appendChild(o);\n" +
            "      });\n" +
            "      if(prev&&list.some(r=>r.tagName===prev))sel.value=prev;\n" +
            "      renderSelectedRelease();\n" +
            "    }\n" +
            "  }\n" +
            "  const pm=$('updateProgressMsg');\n" +
            "  if(pm){\n" +
            "    const active=(d.state==='downloading'||d.state==='verifying'||d.state==='checking'||d.state==='pending_confirm');\n" +
            "    pm.style.color=d.state==='error'?'var(--bad)':(d.state==='done'||d.state==='saved_apk1'?'var(--acc)':'var(--amber)');\n" +
            "    pm.textContent=d.message?(d.message+(d.state==='downloading'&&d.progressPct>0?(' ('+d.progressPct+'%)'):'')):'';\n" +
            "    clearTimeout(updPollTimer);\n" +
            "    if(active)updPollTimer=setTimeout(loadUpdateState,1000);\n" +
            "  }\n" +
            "}\n" +
            "function selectedReleaseObj(){const sel=$('selReleaseVer');if(!sel||!updState||!updState.releases)return null;return updState.releases.find(r=>r.tagName===sel.value)||null;}\n" +
            "function renderSelectedRelease(){\n" +
            "  const r=selectedReleaseObj();if(!r)return;\n" +
            "  const dt=(r.publishedAt||'').slice(0,10);\n" +
            "  const ml=$('relMetaLine');if(ml)ml.textContent=r.tagName+' • '+(r.relation==='newer'?'Newer Update':(r.relation==='current'?'Installed Version':'Older Release (Downgrade)'))+(dt?(' • '+dt):'')+' • '+fmtBytes(r.apkSize);\n" +
            "  const nt=$('relNotesText');if(nt)nt.textContent=r.body||'No release notes.';\n" +
            "  const dl=$('relDlLink');if(dl){dl.href=r.apkUrl||'#';dl.textContent='Direct Download: '+(r.apkName||'APK');}\n" +
            "  const isOlder=(r.relation==='older');\n" +
            "  const bi=$('btnInstallVer');if(bi){bi.classList.toggle('hidden',isOlder);bi.textContent=(r.relation==='current'?'Reinstall ':'Install ')+r.tagName;}\n" +
            "  const bs=$('btnSaveApk1');if(bs)bs.classList.toggle('hidden',!isOlder);\n" +
            "  const bu=$('btnUninstallCur');if(bu)bu.classList.toggle('hidden',!isOlder);\n" +
            "  const dh=$('downgradeHint');\n" +
            "  if(dh){dh.classList.toggle('hidden',!isOlder);if(isOlder)dh.textContent='Downgrade note: Android blocks in-place downgrades. 1) Tap Download Backup below. 2) Tap Save .apk1 above. 3) Uninstall Current and open the saved .apk1 in File Manager. (PC ADB alternative: adb install -r -d '+(r.apkName||'app.apk')+')';}\n" +
            "}\n" +
            "async function installSelectedRelease(){\n" +
            "  const r=selectedReleaseObj();if(!r)return;\n" +
            "  try{const d=await req('/api/updates',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:'install',tag:r.tagName})});renderUpdateState(d);}\n" +
            "  catch(e){if($('updateProgressMsg')){$('updateProgressMsg').style.color='var(--bad)';$('updateProgressMsg').textContent=e.message;}}\n" +
            "}\n" +
            "async function saveSelectedApk1(){\n" +
            "  const r=selectedReleaseObj();if(!r)return;\n" +
            "  try{const d=await req('/api/updates',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:'download_apk1',tag:r.tagName})});renderUpdateState(d);}\n" +
            "  catch(e){if($('updateProgressMsg')){$('updateProgressMsg').style.color='var(--bad)';$('updateProgressMsg').textContent=e.message;}}\n" +
            "}\n" +
            "async function uninstallForDowngrade(){\n" +
            "  if(!confirm('Open Android uninstall prompt on the projector?\\n\\nMake sure you tapped Download Backup and Save .apk1 first!'))return;\n" +
            "  try{const d=await req('/api/updates',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action:'uninstall'})});renderUpdateState(d);}\n" +
            "  catch(e){if($('updateProgressMsg')){$('updateProgressMsg').style.color='var(--bad)';$('updateProgressMsg').textContent=e.message;}}\n" +
            "}\n" +
            "async function req(url,opts){\n" +
            "  const r=await fetch(url,Object.assign({credentials:'same-origin'},opts||{}));\n" +
            "  if(r.status===401&&url!=='/api/login'){showAuth(false);throw new Error('Unauthorized');}\n" +
            "  const d=await r.json().catch(()=>({}));\n" +
            "  if(!r.ok)throw new Error(d.error||('HTTP '+r.status));\n" +
            "  return d;\n" +
            "}\n" +
            "function dbleLabel(v){return v===1?'ON':(v===3?'PAUSE':((v===0||v===2)?'OFF':'--'));}\n" +
            "function dtmLabel(v){return v===1?'ON':(v===0?'OFF':'--');}\n" +
            "function hwIrisLabel(v){return v===0?'Dynamic':(v===20?'f/2.0':(v===30?'f/3.0':(v===40?'f/4.0':(v===55?'f/5.5':(v===70?'f/7.0':'')))));}\n" +
            "function lookIdx(v){return (v!=null&&v!==''&&!isNaN(Number(v)))?Math.max(0,Math.min(2,Number(v))):1;}\n" +
            "function calcFlNits(sz,gp,im){\n" +
            "  const idx=(im!=null&&im!==''&&!isNaN(Number(im)))?Math.max(0,Math.min(5,Number(im))):2;\n" +
            "  const lm=IRIS_LM[idx];\n" +
            "  const area=(sz*sz)/337.0;\n" +
            "  const fl=(lm*(gp/100.0))/area;\n" +
            "  return {lm:lm,fl:fl,nits:fl*3.42626};\n" +
            "}\n" +
            "function calcBaselinePreview(sz,gp,im,isHdr,look){\n" +
            "  const c=calcFlNits(sz,gp,im);\n" +
            "  const u=Math.max(0,Math.min(1,Math.log(Math.max(15,c.nits)/15)/Math.log(450/15)));\n" +
            "  const fS=isHdr?(90-78*u):(75-65*u),gS=isHdr?(3.5+3.5*u):(4.0+3.5*u),kS=86-16*u;\n" +
            "  let fl=fS,gn=gS,kn=kS;\n" +
            "  if(look===0){fl=Math.max(6,Math.min(150,Math.round(fS*0.50)));gn=Math.min(8,gS+1.50);kn=Math.max(55,Math.min(90,Math.round(kS-5)));}\n" +
            "  else if(look===2){fl=Math.max(25,Math.min(240,Math.round(fS*1.90)));gn=Math.max(2.8,gS-1.50);kn=Math.max(55,Math.min(90,Math.round(kS+6)));}\n" +
            "  else{fl=Math.max(10,Math.min(180,Math.round(fS)));kn=Math.max(55,Math.min(90,Math.round(kS)));}\n" +
            "  if(Number(im)===5){fl=Math.max(45,fl);gn=Math.min(4.5,gn);}\n" +
            "  return {nits:c.nits,fl:c.fl,lm:c.lm,floor:fl,gain:gn,knee:kn};\n" +
            "}\n" +
            "function slotMetaShort(sl){\n" +
            "  const im=(sl.irisMode!=null)?Math.max(0,Math.min(5,Number(sl.irisMode))):2;\n" +
            "  const tStr=sl.lowEndLutLiftPct?(' • Toe '+fmtSigned(sl.lowEndLutLiftPct)+(sl.toeMode===1?'D':'')):'';\n" +
            "  const dStr=sl.hdr10UseNativeDtm?' • NDTM':(sl.hdr10St2084TrackEnabled?' • ST2084':'');\n" +
            "  return IRIS_LBL[im]+' • '+LOOK_LBL[lookIdx(sl.lookMode)]+tStr+dStr;\n" +
            "}\n" +
            "function slotMetaFull(sl){\n" +
            "  const im=(sl.irisMode!=null)?Math.max(0,Math.min(5,Number(sl.irisMode))):2;\n" +
            "  const tm=(sl.toeMode===1)?' Dyn':'';\n" +
            "  const kn=sl.kneeMode===1?('MK '+sl.manualKneeInputPct+'%'):('K '+sl.highlightKneePct+'%');\n" +
            "  const dStr=sl.hdr10UseNativeDtm?(' • Native DTM '+fmtSigned(sl.hdr10NativeDtmMidtonePct||0)+'/'+fmtSigned(sl.hdr10NativeDtmHighlightPct||0)):(sl.hdr10St2084TrackEnabled?' • ST.2084':'');\n" +
            "  return IRIS_LBL[im]+' • '+LOOK_LBL[lookIdx(sl.lookMode)]+' • Toe '+fmtSigned(sl.lowEndLutLiftPct||0)+tm+' • '+kn+dStr;\n" +
            "}\n" +
            "function renderProfilePresets(){\n" +
            "  if(!profilePresets)return;\n" +
            "  const ep=isProfName(editProf)?editProf:'sdr';\n" +
            "  const arr=profilePresets[ep]||[];\n" +
            "  const activeIdx=Number(profilePresets[PROF_META[ep].act]);\n" +
            "  if(activeIdx>=0&&activeIdx<=2)selectedSlot[ep]=activeIdx;\n" +
            "  const sel=selectedSlot[ep];\n" +
            "  for(let i=0;i<3;i++){\n" +
            "    const sl=arr[i];if(!sl)continue;\n" +
            "    $('slotName'+i).textContent=sl.name;\n" +
            "    $('slotMeta'+i).textContent=slotMetaShort(sl);\n" +
            "    $('slotBtn'+i).className='slot'+(i===activeIdx?' on':(i===sel?' warn':''));\n" +
            "  }\n" +
            "  PROF_LIST.forEach(prof=>{\n" +
            "    const meta=PROF_META[prof],list=profilePresets[prof]||[],aIdx=Number(profilePresets[meta.act]);\n" +
            "    if(aIdx>=0&&aIdx<=2)selectedSlot[prof]=aIdx;\n" +
            "    const pSel=selectedSlot[prof];\n" +
            "    for(let i=0;i<3;i++){\n" +
            "      const sl=list[i];if(!sl)continue;\n" +
            "      $('p'+meta.cap+'Name'+i).textContent=sl.name;\n" +
            "      $('p'+meta.cap+'Meta'+i).textContent=slotMetaFull(sl);\n" +
            "      $('p'+meta.cap+'Btn'+i).className='slot'+(i===aIdx?' on':(i===pSel?' warn':''));\n" +
            "    }\n" +
            "    const inp=$('p'+meta.cap+'NameInput');\n" +
            "    if(inp&&document.activeElement!==inp&&list[pSel])inp.value=list[pSel].name;\n" +
            "    const sb=$('btnSave'+meta.cap+'Slot');if(sb)sb.textContent='Save '+meta.lbl+' + Iris to Slot '+(pSel+1);\n" +
            "  });\n" +
            "  const pc=$('lblPresetsCurrent');\n" +
            "  if(pc&&cfgState&&cfgState.settings){\n" +
            "    const s=cfgState.settings;\n" +
            "    const im=(s.irisMode!=null)?Math.max(0,Math.min(5,Number(s.irisMode))):2;\n" +
            "    pc.textContent='Iris: '+IRIS_LBL[im]+'  •  SDR: '+LOOK_LBL[lookIdx(s.sdrLookMode)]+'  •  HDR10: '+LOOK_LBL[lookIdx(s.hdrLookMode)]+'  •  HDR10+: '+LOOK_LBL[lookIdx(s.hdr10pLookMode)]+'  •  DV: '+LOOK_LBL[lookIdx(s.dvLookMode)];\n" +
            "  }\n" +
            "}\n" +
            "async function applyProfileSlot(prof,slotIdx){\n" +
            "  prof=isProfName(prof)?prof:editProf;\n" +
            "  const cap=PROF_META[prof].cap;\n" +
            "  selectedSlot[prof]=slotIdx;\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    profilePresets=await req('/api/profile-presets',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({profile:prof,slot:slotIdx,action:'apply'})});\n" +
            "    const st=await req('/api/status');\n" +
            "    if(myEp===cfgEpoch)renderCfg(st);\n" +
            "    const sl=(profilePresets[prof]||[])[slotIdx];\n" +
            "    const msg='Loaded: '+sl.name+' ('+slotMetaFull(sl)+')';\n" +
            "    if($('slotMsg'))$('slotMsg').textContent=msg;\n" +
            "    if($('p'+cap+'Msg'))$('p'+cap+'Msg').textContent=msg;\n" +
            "  }catch(e){\n" +
            "    if($('slotMsg'))$('slotMsg').textContent=e.message;\n" +
            "    if($('p'+cap+'Msg'))$('p'+cap+'Msg').textContent=e.message;\n" +
            "  }finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "async function saveProfileSlot(prof){\n" +
            "  prof=isProfName(prof)?prof:editProf;\n" +
            "  const cap=PROF_META[prof].cap;\n" +
            "  const slotIdx=selectedSlot[prof];\n" +
            "  const nm=$('p'+cap+'NameInput').value.trim();\n" +
            "  const msgEl=$('p'+cap+'Msg');\n" +
            "  if(!nm){msgEl.textContent='Enter a preset name first.';return;}\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    profilePresets=await req('/api/profile-presets',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({profile:prof,slot:slotIdx,action:'save',name:nm})});\n" +
            "    const st=await req('/api/status');\n" +
            "    if(myEp===cfgEpoch)renderCfg(st);\n" +
            "    else renderProfilePresets();\n" +
            "    const sl=(profilePresets[prof]||[])[slotIdx];\n" +
            "    msgEl.textContent='Saved slot '+(slotIdx+1)+' as \"'+nm+'\" ('+slotMetaFull(sl)+').';\n" +
            "  }catch(e){msgEl.textContent=e.message;}\n" +
            "  finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "async function resetToDefaults(){\n" +
            "  if(!confirm('Reset all picture, screen, iris, and dimming settings to factory defaults?\\n\\nYour Web Remote PIN and saved presets will be kept.'))return;\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    const st=await req('/api/reset',{method:'POST'});\n" +
            "    if(myEp===cfgEpoch)renderCfg(st);\n" +
            "    if($('resetMsg'))$('resetMsg').textContent='All settings restored to factory defaults (120″, 1.00G, f/4.0, Standard).';\n" +
            "  }catch(e){$('appMsg').textContent=e.message;}\n" +
            "  finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "function togglePinInput(show){\n" +
            "  const row=$('pinSetupRow');if(!row)return;\n" +
            "  row.classList.toggle('hidden',!show);\n" +
            "  if(show){pinMsgSticky=false;$('newPinInput').value='';$('newPinInput').focus();}\n" +
            "  else{pinMsgSticky=false;$('newPinInput').value='';if(cfgState&&cfgState.settings)renderPinState(cfgState.settings);}\n" +
            "}\n" +
            "function renderPinState(s){\n" +
            "  pinEnabled=!!s.webUiPinEnabled;\n" +
            "  const lo=$('btnLogout');if(lo)lo.classList.toggle('hidden',!pinEnabled);\n" +
            "  const bt=$('btnPinToggle');if(bt){bt.textContent=pinEnabled?'PIN: ON (Remove)':'PIN: OFF (Add)';bt.className=pinEnabled?'on':'';}\n" +
            "  const bc=$('btnChangePin');if(bc)bc.classList.toggle('hidden',!pinEnabled);\n" +
            "  const pm=$('pinMsg');\n" +
            "  if(pm&&!pinMsgSticky){\n" +
            "    pm.style.color='';\n" +
            "    pm.classList.toggle('hidden',!pinEnabled);\n" +
            "    if(pinEnabled)pm.textContent='PIN Lock is active. Change or remove it here, or from the TV app if forgotten.';\n" +
            "  }else if(pm&&pinMsgSticky){pm.classList.remove('hidden');}\n" +
            "}\n" +
            "async function onPinToggleClick(){\n" +
            "  if(!pinEnabled){togglePinInput(true);return;}\n" +
            "  if(!confirm('Remove Web Remote PIN lock? Anyone on your local network will be able to open this remote without a PIN.'))return;\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    const st=await req('/api/pin',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({enabled:false})});\n" +
            "    togglePinInput(false);\n" +
            "    pinMsgSticky=true;\n" +
            "    if($('pinMsg')){$('pinMsg').style.color='var(--acc)';$('pinMsg').textContent='PIN lock removed. No PIN required.';}\n" +
            "    if(myEp===cfgEpoch)renderCfg(st);\n" +
            "  }catch(e){pinMsgSticky=true;if($('pinMsg')){$('pinMsg').style.color='var(--bad)';$('pinMsg').textContent=e.message;}}\n" +
            "  finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "async function saveCustomPin(){\n" +
            "  const pin=($('newPinInput').value||'').trim();\n" +
            "  if(!/^\\d{4,8}$/.test(pin)){\n" +
            "    pinMsgSticky=true;\n" +
            "    if($('pinMsg')){$('pinMsg').style.color='var(--bad)';$('pinMsg').textContent='PIN must be 4 to 8 numeric digits (0-9).';}\n" +
            "    return;\n" +
            "  }\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    const st=await req('/api/pin',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({enabled:true,pin:pin})});\n" +
            "    $('newPinInput').value='';\n" +
            "    $('pinSetupRow').classList.add('hidden');\n" +
            "    pinMsgSticky=true;\n" +
            "    if($('pinMsg')){$('pinMsg').style.color='var(--acc)';$('pinMsg').textContent='Custom PIN enabled. You stay signed in on this device.';}\n" +
            "    if(myEp===cfgEpoch)renderCfg(st);\n" +
            "  }catch(e){pinMsgSticky=true;if($('pinMsg')){$('pinMsg').style.color='var(--bad)';$('pinMsg').textContent=e.message;}}\n" +
            "  finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "async function setDolbyMode(m){\n" +
            "  try{\n" +
            "    const st=await req('/api/dolby-mode',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({mode:m})});\n" +
            "    renderCfg(st);\n" +
            "  }catch(e){$('appMsg').textContent=e.message;}\n" +
            "}\n" +
            "function profScreenSize(s,p){const k=(p||'sdr')+'ScreenSizeInches';return Number((s&&s[k]!=null)?s[k]:((s&&s.screenSizeInches!=null)?s.screenSizeInches:120));}\n" +
            "function profScreenGain(s,p){const k=(p||'sdr')+'ScreenGainPct';return Number((s&&s[k]!=null)?s[k]:((s&&s.screenGainPct!=null)?s.screenGainPct:100));}\n" +
            "function renderBaselineLabels(s){\n" +
            "  const ep=isProfName(editProf)?editProf:'sdr';\n" +
            "  const sz=sizeDragging?Number($('screenSizeSlider').value):profScreenSize(s,ep);\n" +
            "  const gp=gainDragging?Number($('screenGainSlider').value):profScreenGain(s,ep);\n" +
            "  const im=(s.irisMode!=null)?Number(s.irisMode):2;\n" +
            "  if(!sizeDragging){$('screenSizeSlider').value=sz;}\n" +
            "  $('lblScreenSize').textContent=sz+'\"';\n" +
            "  if(!gainDragging){$('screenGainSlider').value=gp;}\n" +
            "  $('lblScreenGain').textContent=(gp/100).toFixed(2);\n" +
            "  const hLk=lookIdx(s.hdrLookMode),sLk=lookIdx(s.sdrLookMode);\n" +
            "  const hb=calcBaselinePreview(ep==='hdr'?sz:profScreenSize(s,'hdr'),ep==='hdr'?gp:profScreenGain(s,'hdr'),im,true,hLk);\n" +
            "  const sb=calcBaselinePreview(ep==='sdr'?sz:profScreenSize(s,'sdr'),ep==='sdr'?gp:profScreenGain(s,'sdr'),im,false,sLk);\n" +
            "  const lk=lookIdx(s[pKey('LookMode')]);\n" +
            "  const b=calcBaselinePreview(sz,gp,im,ep!=='sdr',lk);\n" +
            "  if(ep==='hdr10p'||ep==='dv')b.knee=Math.min(90,b.knee+4);\n" +
            "  const pk=$('lblBaselinePeak');\n" +
            "  if(pk)pk.textContent=PROF_META[ep].lbl+' Est. Peak: ~'+Math.round(b.nits)+' nits ('+b.fl.toFixed(1)+' fL) • '+IRIS_LBL[im]+' ('+b.lm.toLocaleString()+' lm)';\n" +
            "  const bc=$('lblBaselineCalc');\n" +
            "  if(bc)bc.textContent='HDR10 '+LOOK_LBL[hLk]+': Floor '+hb.floor+' / '+hb.gain.toFixed(1)+'x  •  SDR '+LOOK_LBL[sLk]+': Floor '+sb.floor+' / '+sb.gain.toFixed(1)+'x';\n" +
            "  const ld=$('lblLookDerived');\n" +
            "  if(ld){\n" +
            "    ld.textContent=sz+'\" '+(gp/100).toFixed(2)+'G @ '+IRIS_LBL[im]+' (~'+Math.round(b.nits)+' nits) → '+PROF_META[ep].lbl+' '+LOOK_LBL[lk]+': Floor '+b.floor+' • Max '+b.gain.toFixed(1)+'x • Rec Knee '+b.knee+'%';\n" +
            "  }\n" +
            "}\n" +
            "function renderCfg(d){\n" +
            "  cfgState=d;const s=d.settings||{},t=d.telemetry||{},bypass=!!d.bypass;\n" +
            "  const liveTel=lastTel||t;\n" +
            "  const liveProf=liveProfileFromTel(liveTel);\n" +
            "  if(followTv){editProf=liveProf;}\n" +
            "  const isGlobal=(setupTab==='global'),isPresets=(setupTab==='presets'),isGloss=(setupTab==='glossary');\n" +
            "  const pfx=PROF_META[editProf]?PROF_META[editProf].lbl:'SDR';\n" +
            "  ['profTag1','profTag2','profTag3','profTag5','profTag6'].forEach(id=>{const el=$(id);if(el)el.textContent=pfx;});\n" +
            "  $('tabSdr').textContent='SDR'+(liveProf==='sdr'?' •':'');$('tabSdr').className=(editProf==='sdr')?'on':'';\n" +
            "  $('tabHdr').textContent='HDR10'+(liveProf==='hdr'?' •':'');$('tabHdr').className=(editProf==='hdr')?'on':'';\n" +
            "  $('tabHdr10p').textContent='HDR10+'+(liveProf==='hdr10p'?' •':'');$('tabHdr10p').className=(editProf==='hdr10p')?'on':'';\n" +
            "  $('tabDv').textContent='Dolby Vision'+(liveProf==='dv'?' •':'');$('tabDv').className=(editProf==='dv')?'on':'';\n" +
            "  if($('scTabSdr'))$('scTabSdr').className=(editProf==='sdr')?'on':'';\n" +
            "  if($('scTabHdr'))$('scTabHdr').className=(editProf==='hdr')?'on':'';\n" +
            "  if($('scTabHdr10p'))$('scTabHdr10p').className=(editProf==='hdr10p')?'on':'';\n" +
            "  if($('scTabDv'))$('scTabDv').className=(editProf==='dv')?'on':'';\n" +
            "  $('tabGlobal').className=isGlobal?'on':'';\n" +
            "  $('tabPresets').className=isPresets?'on':'';\n" +
            "  $('tabGlossary').className=isGloss?'on':'';\n" +
            "  $('btnFollowTv').className=followTv?'on':'';\n" +
            "  $('globalPane').classList.toggle('hidden',!isGlobal);\n" +
            "  $('presetsPane').classList.toggle('hidden',!isPresets);\n" +
            "  $('glossaryPane').classList.toggle('hidden',!isGloss);\n" +
            "  const h10t=$('hdr10ToneCard');if(h10t)h10t.classList.toggle('hidden',editProf!=='hdr');\n" +
            "  const h10Dtm=!!s.hdr10UseNativeDtm,h10St=!!s.hdr10St2084TrackEnabled;\n" +
            "  const bDe=$('btnHdrDtmEngine'),bDn=$('btnHdrDtmNative');\n" +
            "  if(bDe)bDe.className=!h10Dtm?'on':'';\n" +
            "  if(bDn)bDn.className=h10Dtm?'on':'';\n" +
            "  const stRow=$('hdr10St2084Row');if(stRow)stRow.classList.toggle('hidden',h10Dtm);\n" +
            "  const dtmSld=$('hdr10NativeDtmSliders');if(dtmSld)dtmSld.classList.toggle('hidden',!h10Dtm);\n" +
            "  const dMid=Number(s.hdr10NativeDtmMidtonePct||0),dHi=Number(s.hdr10NativeDtmHighlightPct||0);\n" +
            "  if(!dtmMidDragging&&$('dtmMidSlider')){$('dtmMidSlider').value=dMid;$('lblDtmMid').textContent=fmtSigned(dMid);}\n" +
            "  if(!dtmHiDragging&&$('dtmHiSlider')){$('dtmHiSlider').value=dHi;$('lblDtmHi').textContent=fmtSigned(dHi);}\n" +
            "  const bEs=$('btnHdrEotfStock'),bEt=$('btnHdrEotfSt2084');\n" +
            "  if(bEs)bEs.className=!h10St?'on':'';\n" +
            "  if(bEt)bEt.className=h10St?'on':'';\n" +
            "  const th=$('lblHdr10ToneHint');\n" +
            "  if(th){\n" +
            "    th.textContent=h10Dtm\n" +
            "      ?'XGIMI Native DTM ON: projector handles upstream 717-4,000+ nit highlight compression while our engine runs laser dimming with a gentler adaptive knee (no double compression).'\n" +
            "      :(h10St\n" +
            "        ?'ST.2084 Track ON: inverts Titan Noir H0063 static HDR.ini curve so 0-717 nits track true ST.2084 PQ for your screen brightness (highlights above 717 nits clip upstream).'\n" +
            "        :'Engine DTM (Stock H0063 curve): native DTM OFF; keeps upstream H0063 static EOTF (hard-clips at 717 nits) and adds dynamic laser dimming + highlight shoulder.');\n" +
            "  }\n" +
            "  const dc=$('dvModeCard');if(dc)dc.classList.toggle('hidden',editProf!=='dv');\n" +
            "  const h10n=$('hdr10pNote');if(h10n)h10n.classList.toggle('hidden',editProf!=='hdr10p');\n" +
            "  const diff=(editProf!==liveProf);\n" +
            "  $('tabNotice').classList.toggle('hidden',!diff);\n" +
            "  const liveHdrLabel=liveTel.hdrLabel||PROF_META[liveProf].lbl;\n" +
            "  if(diff){$('tabNotice').style.color='var(--amber)';$('tabNotice').textContent='Editing '+pfx+' profile while projector is currently outputting '+liveHdrLabel+'.';}\n" +
            "  $('eotfModeBar').classList.toggle('hidden',editProf!=='sdr');\n" +
            "  if(editProf!=='sdr'&&eotfMode!=='eotf'){setEotfMode('eotf');}\n" +
            "  $('kneeBlock').classList.toggle('hidden',editProf==='sdr'&&Number(s.sdrLutMode||0)===1);\n" +
            "  $('btnMaster').textContent='Engine: '+(s.enabled?'ON':'OFF');$('btnMaster').className='big '+(s.enabled?'on':'danger');\n" +
            "  $('btnBypass').textContent=bypass?'A/B: STOCK (DBLE+DTM ON)':'A/B: APP (DBLE+DTM OFF)';$('btnBypass').className='big '+(bypass?'warn':'on');\n" +
            "  const sbAb=$('sbAbBtn');if(sbAb){sbAb.textContent=bypass?'A/B: STOCK':'A/B: APP';sbAb.className=bypass?'warn':'on';}\n" +
            "  const bai=$('btnAutoIris');if(bai){bai.textContent='Auto-Iris per Format: '+(s.autoIrisPerFormat?'ON':'OFF');bai.className=s.autoIrisPerFormat?'on':'';}\n" +
            "  const am=$('lblAutoIrisMap');if(am){const il=v=>IRIS_LBL[Math.max(0,Math.min(5,v!=null?Number(v):2))];am.textContent='SDR: '+il(s.sdrIrisMode)+' • HDR10: '+il(s.hdrIrisMode)+' • HDR10+: '+il(s.hdr10pIrisMode)+' • DV: '+il(s.dvIrisMode);}\n" +
            "  $('btnHud').textContent='TV Top HUD: '+(s.hudEnabled?'ON':'OFF');$('btnHud').className=s.hudEnabled?'on':'';\n" +
            "  $('btnBlockDble').textContent='Block Native DBLE: '+(s.blockNativeDble?'ON':'OFF');$('btnBlockDble').className=s.blockNativeDble?'on':'';\n" +
            "  $('btnScatterGuard').textContent='ANSI Scatter Guard: '+(s.opticalScatterGuardEnabled?'ON':'OFF');$('btnScatterGuard').className=s.opticalScatterGuardEnabled?'on':'';\n" +
            "  $('scatterOpts').classList.toggle('hidden',!s.opticalScatterGuardEnabled);\n" +
            "  $('btnSdrLut').textContent='SDR LUT Comp: '+(s.sdrLutCompensationEnabled?'ON':'OFF');$('btnSdrLut').className=s.sdrLutCompensationEnabled?'on':'';\n" +
            "  $('btnHdrLut').textContent='HDR10 LUT Comp: '+(s.hdrLutCompensationEnabled?'ON':'OFF');$('btnHdrLut').className=s.hdrLutCompensationEnabled?'on':'';\n" +
            "  $('btnHdr10pLut').textContent='HDR10+ LUT Comp: '+(s.hdr10pLutCompensationEnabled?'ON':'OFF');$('btnHdr10pLut').className=s.hdr10pLutCompensationEnabled?'on':'';\n" +
            "  $('btnDvLut').textContent='Dolby Vision LUT: '+(s.dvLutCompensationEnabled?'ON':'OFF');$('btnDvLut').className=s.dvLutCompensationEnabled?'on':'';\n" +
            "  $('btnFftb').textContent='Fade-to-Black (FFTB): '+(s.fftbEnabled?'ON':'OFF');$('btnFftb').className=s.fftbEnabled?'on':'';\n" +
            "  const acr=$('antiClipRow');if(acr)acr.classList.toggle('hidden',editProf==='sdr');\n" +
            "  const bac=$('btnAntiClip');if(bac){bac.textContent='Anti-Clip: '+(s.hdrAntiClipEnabled?'ON':'OFF');bac.className=s.hdrAntiClipEnabled?'on':'';}\n" +
            "  renderPinState(s);\n" +
            "  const le=s[pKey('LowEndLutLiftPct')]||0;\n" +
            "  if(!lowEndDragging){$('lowEndSlider').value=le;$('lblLowEnd').textContent=fmtSigned(le);}\n" +
            "  const kMode=Number(s[pKey('KneeMode')]||0);\n" +
            "  $('lblKneeMin').textContent=kMode===1?'25%':'55%';\n" +
            "  $('lblKneeMax').textContent=kMode===1?'85%':'90%';\n" +
            "  const sl=$('kneeSlider');\n" +
            "  sl.min=kMode===1?'25':'55';sl.max=kMode===1?'85':'90';\n" +
            "  const kn=s[pKey(kMode===1?'ManualKneeInputPct':'HighlightKneePct')]||(kMode===1?50:75);\n" +
            "  if(!kneeDragging){sl.value=kn;$('lblKnee').textContent=kn+'%';}\n" +
            "  $('sldR').value=s.lowLaserRedTrimPct||0;$('lblR').textContent=fmtSigned(s.lowLaserRedTrimPct||0)+'%';\n" +
            "  $('sldG').value=s.lowLaserGreenTrimPct||0;$('lblG').textContent=fmtSigned(s.lowLaserGreenTrimPct||0)+'%';\n" +
            "  $('sldB').value=s.lowLaserBlueTrimPct||0;$('lblB').textContent=fmtSigned(s.lowLaserBlueTrimPct||0)+'%';\n" +
            "  document.querySelectorAll('button[data-pset]').forEach(b=>{\n" +
            "    const k=pKey(b.getAttribute('data-pset')),v=Number(b.getAttribute('data-val'));\n" +
            "    b.classList.toggle('on',s[k]===v);\n" +
            "  });\n" +
            "  document.querySelectorAll('button[data-set]').forEach(b=>{\n" +
            "    const k=b.getAttribute('data-set'),v=Number(b.getAttribute('data-val'));\n" +
            "    b.classList.toggle('on',s[k]===v);\n" +
            "  });\n" +
            "  renderBaselineLabels(s);\n" +
            "  renderProfilePresets();\n" +
            "  updateReadout(lastTel||t);\n" +
            "}\n" +
            "function pushFrame(t){\n" +
            "  lastTel=t;\n" +
            "  frames.push(t);if(frames.length>120)frames.shift();\n" +
            "  const sb=$('scrub');sb.max=Math.max(0,frames.length-1);\n" +
            "  if(!paused){sb.value=sb.max;$('scrubInfo').textContent='LIVE ('+frames.length+')';}\n" +
            "  updateReadout(t);\n" +
            "}\n" +
            "function updateReadout(t){\n" +
            "  if(!t)return;\n" +
            "  if(followTv&&cfgState&&editProf!==liveProfileFromTel(t)){renderCfg(cfgState);return;}\n" +
            "  const lp=t.ceil>0?Math.round(100*t.laser/t.ceil):0;\n" +
            "  const sig=t.hdrLabel||(t.hdr?'HDR10':'SDR');\n" +
            "  const modeStr=t.bypass?'Stock Mode':(t.running?'App Active':'Engine Off');\n" +
            "  const vs=$('vSigState');if(vs){vs.textContent=sig+' • '+modeStr;vs.style.color=t.bypass?'var(--amber)':(t.running?'var(--cyan)':'var(--muted)');}\n" +
            "  const vl=$('vLaser');if(vl){vl.textContent=t.bypass?('Native DBLE (Base '+(t.ceil||1000)+')'):(t.blanked?'Blackout (0%)':(t.ceil>0?(lp+'% ('+t.laser+'/'+t.ceil+')'):'--'));vl.style.color=t.bypass?'var(--amber)':'var(--acc)';}\n" +
            "  const sbs=$('sbSig');if(sbs)sbs.textContent=sig+(t.bypass?' • STOCK':'');\n" +
            "  const sbl=$('sbLaser');if(sbl)sbl.textContent=t.bypass?'Native DBLE':(t.blanked?'Blackout':(t.ceil>0?(lp+'% ('+t.laser+')'):'--'));\n" +
            "  const fl=(t.cut?' [CUT]':'')+(t.dissolveActive?' [DIS]':'');\n" +
            "  const db=dbleLabel(t.nativeDble),dt=t.hdr?dtmLabel(t.hdrDyTone):'SDR';\n" +
            "  const dh=$('lblHdrDtmHw');if(dh)dh.textContent=(t.hdrDyTone===1||t.hdrDyTone===0)?('HW DTM: '+dtmLabel(t.hdrDyTone)):'';\n" +
            "  const vn=$('vNativeState');if(vn){vn.textContent='DBLE '+db+' • DTM '+dt;vn.style.color=(t.nativeDble===1||t.hdrDyTone===1)?'var(--amber)':'var(--acc)';}\n" +
            "  const dbBlk=(t.dbleSuppressed>0)?(' (blk '+t.dbleSuppressed+')'):'';\n" +
            "  const sb=$('lblScopeBadge');if(sb)sb.textContent=sig+' | '+(t.vssOpen?t.vssBackend:'WAIT')+(t.loopMs?(' '+t.loopMs.toFixed(0)+'ms'):'')+fl;\n" +
            "  $('vLut').textContent=t.bypass?('Native ('+(t.hdr?'DBLE+DTM':'DBLE')+')'):((t.gain||1).toFixed(2)+'x | Toe '+fmtSigned(t.lowEndLift||0));\n" +
            "  $('vFftb').textContent=(t.bypass?'STOCK':t.fftb)+' | Trim '+t.trimBlend+'%';\n" +
            "  const vd=$('vDiag');if(vd)vd.textContent='APL '+(t.apl||0).toFixed(1)+'% • P99 '+Math.round(t.p995||0)+'%'+fl;\n" +
            "  const dl=$('lblDbleLive');if(dl)dl.textContent='DBLE '+db+dbBlk;\n" +
            "  const hl=hwIrisLabel(t.hwIris);\n" +
            "  ['lblHwIris','lblHwIrisProf'].forEach(id=>{const el=$(id);if(el)el.textContent=hl?('HW: '+hl):'';});\n" +
            "  const dvStr=(t.dvTmaxSize>0&&t.dvTmaxGain>0)?('DV HW: '+t.dvTmaxSize+'\" / '+(t.dvTmaxGain/10).toFixed(1)+'G'):'';\n" +
            "  const dt1=$('lblDvTmax');if(dt1)dt1.textContent=dvStr;\n" +
            "  const dt2=$('lblDvTmaxProf');if(dt2)dt2.textContent=dvStr;\n" +
            "  [0,1,2].forEach(i=>{const b=$('dvBtn'+i);if(b)b.classList.toggle('on',t.dvPicMode===i);});\n" +
            "  const sl=$('lblScatterLive');if(sl)sl.textContent=(cfgState&&cfgState.settings&&cfgState.settings.opticalScatterGuardEnabled)?((t.scatterNits||0).toFixed(4)+' nits'):'OFF';\n" +
            "}\n" +
            "function drawLoop(){\n" +
            "  const t=paused&&frames.length>0?frames[Math.max(0,Math.min(frames.length-1,scrubIdx))]:lastTel;\n" +
            "  const ad=$('advDiagDrawer'),sd=$('scopesDrawer');\n" +
            "  if(ad&&ad.open&&sd&&sd.open){drawScope(t);}\n" +
            "  if(!$('profilePane').classList.contains('hidden')){drawEotf(t);}\n" +
            "  if(!$('appView').classList.contains('hidden'))requestAnimationFrame(drawLoop);\n" +
            "}\n" +
            "function drawScope(t){\n" +
            "  const cv=$('histCanvas'),ctx=cv.getContext('2d'),W=cv.width,H=cv.height;\n" +
            "  ctx.fillStyle='#05080D';ctx.fillRect(0,0,W,H);\n" +
            "  const hx=14,hy=54,hw=W-28,hh=188;\n" +
            "  ctx.strokeStyle='#172030';ctx.lineWidth=1;\n" +
            "  for(let i=0;i<=4;i++){const gx=hx+(hw*i/4),gy=hy+(hh*i/4);ctx.beginPath();ctx.moveTo(gx,hy);ctx.lineTo(gx,hy+hh);ctx.moveTo(hx,gy);ctx.lineTo(hx+hw,gy);ctx.stroke();}\n" +
            "  ctx.save();ctx.setLineDash([4,4]);ctx.strokeStyle='rgba(148,163,184,0.22)';ctx.beginPath();ctx.moveTo(hx,hy+hh);ctx.lineTo(hx+hw,hy);ctx.stroke();ctx.restore();\n" +
            "  if(t){\n" +
            "    if(scopeMode==='wave'){\n" +
            "      ctx.font='9px monospace';ctx.fillStyle='#64748B';\n" +
            "      [100,75,50,25,0].forEach(p=>{const gy=hy+hh-(p/100)*hh;ctx.fillText(p+'%',hx+2,Math.max(hy+9,gy-2));});\n" +
            "      const wf=t.wf||'',wp=t.wfPeak||[];\n" +
            "      const bw=hw/64,bh=hh/32;\n" +
            "      if(wf.length>=2048){\n" +
            "        for(let col=0;col<64;col++){\n" +
            "          const cx=hx+col*bw,base=col*32;\n" +
            "          for(let bin=0;bin<32;bin++){\n" +
            "            const v=parseInt(wf[base+bin],16);\n" +
            "            if(!v)continue;\n" +
            "            const f=v/15;\n" +
            "            ctx.fillStyle=f>0.65?('rgba(165,243,252,'+(0.35+0.55*f).toFixed(2)+')'):('rgba(37,211,182,'+(0.14+0.68*f).toFixed(2)+')');\n" +
            "            ctx.fillRect(cx,hy+hh-(bin+1)*bh,bw+0.4,bh+0.4);\n" +
            "          }\n" +
            "        }\n" +
            "      }\n" +
            "      if(wp.length>=64){\n" +
            "        ctx.beginPath();ctx.strokeStyle='#FBBF24';ctx.lineWidth=1.5;\n" +
            "        for(let i=0;i<64;i++){const px=hx+(i+0.5)*bw,py=hy+hh-(Math.max(0,Math.min(255,wp[i]||0))/255)*hh;if(i===0)ctx.moveTo(px,py);else ctx.lineTo(px,py);}\n" +
            "        ctx.stroke();\n" +
            "      }\n" +
            "      const hLine=(pct,col,lbl)=>{const ly=hy+hh-Math.max(0,Math.min(1,pct))*hh;ctx.save();ctx.setLineDash([4,3]);ctx.strokeStyle=col;ctx.beginPath();ctx.moveTo(hx,ly);ctx.lineTo(hx+hw,ly);ctx.stroke();ctx.restore();ctx.font='bold 9px monospace';ctx.fillStyle=col;ctx.fillText(lbl,hx+hw-62,Math.max(hy+9,ly-2));};\n" +
            "      const aplCode=t.hdr?nitsToPq((t.apl||0)/100*(t.peakNits||170)):Math.pow(Math.max(0,t.apl||0)/100,1/2.2);\n" +
            "      hLine(aplCode,'#38BDF8','APL '+(t.apl||0).toFixed(1)+'%');\n" +
            "      hLine((t.p995||0)/100,'#F87171','P99.5 '+Math.round(t.p995||0)+'%');\n" +
            "      if(!t.bypass&&!t.blanked&&t.lutComp&&(t.gain>1.02)&&(t.hdr||t.sdrLutMode===0)){\n" +
            "        const cs=Math.max(1.0,t.codeScale||1.0),ek=(t.effKnee!=null?t.effKnee:0.75);\n" +
            "        const dK=Math.min(1.0,ek/cs);\n" +
            "        const kY=t.hdr?nitsToPq((t.peakNits||170)*Math.pow(dK,2.2)):dK;\n" +
            "        hLine(kY,'#FBBF24','KNEE '+Math.round(kY*100)+'%');\n" +
            "      }\n" +
            "    }else{\n" +
            "      const lh=t.lumaHist||[],ph=t.peakHist||[],lc=t.lutCurve||[];\n" +
            "      const bw=hw/64;\n" +
            "      const grad=ctx.createLinearGradient(0,hy,0,hy+hh);\n" +
            "      grad.addColorStop(0,'rgba(37,211,182,0.92)');grad.addColorStop(1,'rgba(20,90,120,0.42)');\n" +
            "      for(let i=0;i<64;i++){\n" +
            "        const ty=Math.min(1,Math.sqrt((lh[i]||0)/350));\n" +
            "        const tp=Math.min(1,Math.sqrt((ph[i]||0)/350));\n" +
            "        animLuma[i]=paused?ty:(animLuma[i]+0.45*(ty-animLuma[i]));\n" +
            "        animPeak[i]=paused?tp:(animPeak[i]+0.45*(tp-animPeak[i]));\n" +
            "        const bh=animLuma[i]*hh;\n" +
            "        ctx.fillStyle=grad;ctx.fillRect(hx+i*bw+0.5,hy+hh-bh,Math.max(1,bw-1.5),bh);\n" +
            "      }\n" +
            "      ctx.beginPath();ctx.strokeStyle='#FBBF24';ctx.lineWidth=1.7;\n" +
            "      for(let i=0;i<64;i++){const px=hx+(i+0.5)*bw,py=hy+hh-animPeak[i]*hh;if(i===0)ctx.moveTo(px,py);else ctx.lineTo(px,py);}\n" +
            "      ctx.stroke();\n" +
            "      if(lc.length>=65){\n" +
            "        ctx.beginPath();ctx.strokeStyle='#38BDF8';ctx.lineWidth=2.0;\n" +
            "        for(let i=0;i<65;i++){const lx=hx+(i/64)*hw,ly=hy+hh-(Math.max(0,Math.min(4095,lc[i]||0))/4095)*hh;if(i===0)ctx.moveTo(lx,ly);else ctx.lineTo(lx,ly);}\n" +
            "        ctx.stroke();\n" +
            "      }\n" +
            "      const marks=[[t.apl,'#38BDF8','APL'],[t.p90,'#A78BFA','P90'],[t.p95,'#FBBF24','P95'],[t.p995,'#F87171','P99.5']];\n" +
            "      ctx.font='bold 10px monospace';\n" +
            "      marks.forEach(([v,c,lbl],idx)=>{\n" +
            "        const mx=hx+Math.max(0,Math.min(100,v||0))/100*hw;\n" +
            "        ctx.save();ctx.setLineDash([3,3]);ctx.strokeStyle=c;ctx.beginPath();ctx.moveTo(mx,hy);ctx.lineTo(mx,hy+hh);ctx.stroke();ctx.restore();\n" +
            "        ctx.fillStyle=c;ctx.fillText(lbl,Math.min(hx+hw-34,mx+2),hy+12+(idx%2)*11);\n" +
            "";

    private static final String HTML_SCRIPT_2 =
            "      });\n" +
            "    }\n" +
            "    ctx.fillStyle='rgba(10,15,24,0.88)';ctx.fillRect(hx,8,hw,38);\n" +
            "    ctx.font='bold 12px monospace';\n" +
            "    const lp=t.ceil>0?Math.round(100*t.laser/t.ceil):0;\n" +
            "    ctx.fillStyle=t.blanked?'#F87171':(t.bypass?'#FBBF24':'#25D3B6');\n" +
            "    ctx.fillText(t.bypass?('LASER: NATIVE DBLE (BASE '+(t.ceil||1000)+')'):('LASER: '+(t.blanked?'BLANKED':(t.laser+'/'+t.ceil+' ('+lp+'%)'))),hx+8,24);\n" +
            "    ctx.fillStyle='#38BDF8';\n" +
            "    ctx.fillText(t.bypass?('LUT: NATIVE '+(t.hdr?'DTM':'STOCK')):('LUT: '+(t.gain||1).toFixed(2)+'x  TOE: '+fmtSigned(t.lowEndLift||0)),hx+250,24);\n" +
            "    ctx.fillStyle='#FBBF24';\n" +
            "    const stTag=t.bypass?'STOCK':(t.staticHold?'HOLD':t.fftb);\n" +
            "    ctx.fillText(stTag+(t.cut?' [CUT]':'')+(t.dissolveActive?' [DIS]':'')+(t.antiPump>0.35?' [AP]':''),hx+450,24);\n" +
            "    ctx.font='11px monospace';ctx.fillStyle='#94A3B8';\n" +
            "    const rgb=t.hwRgb||[0,0,0];\n" +
            "    ctx.fillText('APL '+(t.apl||0).toFixed(1)+'%  P99.5 '+(t.p995||0).toFixed(1)+'%  PeakRGB P99.5 '+(t.p995Peak||0).toFixed(1)+'%  DAC['+rgb[0]+','+rgb[1]+','+rgb[2]+']',hx+8,40);\n" +
            "  } else {ctx.fillStyle='#64748B';ctx.font='14px sans-serif';ctx.fillText('Waiting for live Titan Noir histogram frames...',hx+130,hy+95);}\n" +
            "  const tx=14,ty=262,tw=W-28,th=84;\n" +
            "  ctx.fillStyle='#090D15';ctx.fillRect(tx,ty,tw,th);ctx.strokeStyle='#1E293B';ctx.strokeRect(tx,ty,tw,th);\n" +
            "  ctx.font='10px monospace';ctx.fillStyle='#64748B';ctx.fillText('15s TIMELINE  Teal=Laser%  Cyan=LUTGain  Amber=APL%  Red=Cut  Violet=Dis',tx+6,ty+12);\n" +
            "  if(frames.length>1){\n" +
            "    frames.forEach((f,i)=>{if(f.cut){ctx.fillStyle='rgba(248,113,113,0.45)';ctx.fillRect(tx+(i/119)*tw,ty+14,2,th-16);}\n" +
            "      else if(f.dissolveActive){ctx.fillStyle='rgba(167,139,250,0.45)';ctx.fillRect(tx+(i/119)*tw,ty+14,2,th-16);}\n" +
            "      if(f.blanked||f.bypass){ctx.fillStyle='rgba(167,139,250,0.22)';ctx.fillRect(tx+(i/119)*tw,ty+th-6,Math.max(2,tw/119),4);}});\n" +
            "    const plot=(fn,col,dash)=>{ctx.save();if(dash)ctx.setLineDash([4,3]);ctx.strokeStyle=col;ctx.lineWidth=1.6;ctx.beginPath();\n" +
            "      frames.forEach((f,i)=>{const x=tx+(i/119)*tw,y=ty+th-4-Math.max(0,Math.min(1,fn(f)))*(th-20);if(i===0)ctx.moveTo(x,y);else ctx.lineTo(x,y);});ctx.stroke();ctx.restore();};\n" +
            "    plot(f=>f.ceil>0?(f.laser/f.ceil):0,'#25D3B6',false);\n" +
            "    plot(f=>Math.min(1,Math.max(0,((f.gain||1)-1)/7)),'#38BDF8',false);\n" +
            "    plot(f=>Math.min(1,(f.apl||0)/40),'#FBBF24',true);\n" +
            "    const pi=paused?Math.max(0,Math.min(frames.length-1,scrubIdx)):(frames.length-1);\n" +
            "    const px=tx+(pi/119)*tw;ctx.strokeStyle='rgba(255,255,255,0.55)';ctx.beginPath();ctx.moveTo(px,ty);ctx.lineTo(px,ty+th);ctx.stroke();\n" +
            "  }\n" +
            "  if(recorder&&recorder.state==='recording'){ctx.fillStyle='#EF4444';ctx.beginPath();ctx.arc(W-24,22,5,0,6.28);ctx.fill();}\n" +
            "}\n" +
            "const PQ_M1=2610/16384,PQ_M2=(2523/4096)*128,PQ_C1=3424/4096,PQ_C2=(2413/4096)*32,PQ_C3=(2392/4096)*32;\n" +
            "const H0063_TMO_65=[0.0000,0.0117,0.0196,0.0235,0.0313,0.0391,0.0469,0.0547,0.0626,0.0704,0.0821,0.0938,0.1017,0.1134,0.1290,0.1408,0.1564,0.1730,0.1887,0.2043,0.2239,0.2434,0.2630,0.2864,0.3099,0.3333,0.3607,0.3881,0.4194,0.4506,0.4819,0.5220,0.5572,0.6002,0.6393,0.6862,0.7331,0.7840,0.8358,0.8788,0.9101,0.9413,0.9609,0.9765,0.9883,0.9961,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000,1.0000];\n" +
            "function h0063StockD(pqX){\n" +
            "  const pos=Math.max(0,Math.min(63.75,(Math.max(0,Math.min(1,pqX))*1023)/16));\n" +
            "  const i0=Math.min(63,Math.floor(pos)),f=pos-i0;\n" +
            "  return H0063_TMO_65[i0]+f*(H0063_TMO_65[i0+1]-H0063_TMO_65[i0]);\n" +
            "}\n" +
            "function pqNits(x){x=Math.max(0,Math.min(1,x));if(x<=0)return 0;const ep=Math.pow(x,1/PQ_M2);const num=Math.max(0,ep-PQ_C1);const den=Math.max(1e-6,PQ_C2-PQ_C3*ep);return 10000*Math.pow(num/den,1/PQ_M1);}\n" +
            "function nitsToPq(n){const l=Math.max(0,Math.min(1,n/10000));if(l<=0)return 0;const lm=Math.pow(l,PQ_M1);return Math.pow((PQ_C1+PQ_C2*lm)/(1+PQ_C3*lm),PQ_M2);}\n" +
            "function sampleLut(x,c65,low16){\n" +
            "  x=Math.max(0,Math.min(1,x));\n" +
            "  if(low16&&low16.length>=16&&x<=15/255){const p=x*255,i0=Math.min(14,Math.floor(p)),f=p-i0;return (low16[i0]+f*(low16[i0+1]-low16[i0]))/4095;}\n" +
            "  if(!c65||c65.length<65)return x;\n" +
            "  const pos=(x*255)/4;\n" +
            "  if(pos<=63){const i0=Math.min(62,Math.floor(pos)),f=pos-i0;return (c65[i0]+f*(c65[i0+1]-c65[i0]))/4095;}\n" +
            "  const f=Math.min(1,(pos-63)/0.75);return (c65[63]+f*(c65[64]-c65[63]))/4095;\n" +
            "}\n" +
            "function applyToeOnly(x,liftPct){\n" +
            "  if(!liftPct||x<=0)return Math.max(0,Math.min(1,x));\n" +
            "  const c=(liftPct/20)*0.65,toe=x*Math.exp(-Math.pow(x/0.09,1.35));\n" +
            "  return Math.max(0,Math.min(1,x+c*toe));\n" +
            "}\n" +
            "function applyNativeDtmShaping(x,midPct,hiPct){\n" +
            "  let y=Math.max(0,Math.min(1,x));\n" +
            "  if(midPct&&y>0&&y<1){\n" +
            "    const cMid=(midPct/20)*1.45;\n" +
            "    y=Math.max(0,Math.min(1,y+cMid*Math.pow(y,1.5)*Math.pow(1-y,1.2)));\n" +
            "  }\n" +
            "  if(hiPct&&y>0.51&&y<1){\n" +
            "    const h=Math.max(0,Math.min(1,(y-0.51)/0.49));\n" +
            "    const p=hiPct/20;\n" +
            "    const alpha=Math.pow(2.8,-p);\n" +
            "    const hOut=h/(h+(1-h)*alpha);\n" +
            "    y=Math.max(0,Math.min(1,0.51+0.49*hOut));\n" +
            "  }\n" +
            "  return y;\n" +
            "}\n" +
            "function evalCurve(x,isHdr,peakNits,optL,c65,low16,bypass,useH0063){\n" +
            "  if(!isHdr){const ref=Math.pow(x,2.2);if(bypass)return{ref:ref,y:ref};const o=sampleLut(x,c65,low16);return{ref:ref,y:optL*Math.pow(o,2.2)};}\n" +
            "  const pq=pqNits(x),ref=Math.min(peakNits,pq);\n" +
            "  const d=useH0063?h0063StockD(x):Math.pow(Math.min(1,ref/peakNits),1/2.2);\n" +
            "  if(bypass)return{ref:ref,y:peakNits*Math.pow(d,2.2)};\n" +
            "  const o=sampleLut(d,c65,low16);\n" +
            "  return{ref:ref,y:peakNits*optL*Math.pow(o,2.2)};\n" +
            "}\n" +
            "function solveShoulderOut(d,cs,effKnee){\n" +
            "  const u=cs*d;\n" +
            "  if(cs<=1.0005||u<=effKnee)return Math.max(0,Math.min(1,u));\n" +
            "  const spanIn=cs-effKnee,spanOut=1.0-effKnee;\n" +
            "  const tt=Math.max(0,Math.min(1,(u-effKnee)/spanIn));\n" +
            "  const m=spanIn/spanOut;\n" +
            "  return effKnee+spanOut*((m*tt)/(1+(m-1)*tt));\n" +
            "}\n" +
            "function evalPreviewCurve(x,isHdr,peakNits,optL,cs,effKnee,isDynGamma,toeVal,dtmMid,dtmHi){\n" +
            "  const gDyn=isDynGamma?Math.max(1.45,Math.min(2.2,2.2-Math.log(Math.max(1,Math.pow(cs,2.2)))/Math.log(1/0.18))):2.2;\n" +
            "  const evalPanel=d=>{let dp=applyToeOnly(d,toeVal);if(dtmMid||dtmHi)dp=applyNativeDtmShaping(dp,dtmMid,dtmHi);if(isDynGamma)return Math.pow(dp,gDyn/2.2);return solveShoulderOut(dp,cs,effKnee);};\n" +
            "  if(!isHdr){const ref=Math.pow(x,2.2),o=evalPanel(x);return{ref:ref,y:optL*Math.pow(o,2.2)};}\n" +
            "  const pq=pqNits(x),ref=Math.min(peakNits,pq),d=Math.pow(Math.min(1,ref/peakNits),1/2.2);\n" +
            "  const o=evalPanel(d);return{ref:ref,y:peakNits*optL*Math.pow(o,2.2)};\n" +
            "}\n" +
            "function drawEotf(t){\n" +
            "  const cv=$('eotfCanvas');if(!cv)return;\n" +
            "  const ctx=cv.getContext('2d'),W=cv.width,H=cv.height;\n" +
            "  ctx.fillStyle='#05080D';ctx.fillRect(0,0,W,H);\n" +
            "  const s=(cfgState&&cfgState.settings)?cfgState.settings:{};\n" +
            "  const liveMatch=!!(t&&t.running&&liveProfileFromTel(t)===editProf);\n" +
            "  const live=liveMatch,isHdr=(editProf!=='sdr');\n" +
            "  const isDynHdr=(editProf==='dv'||editProf==='hdr10p'||(editProf==='hdr'&&!!s.hdr10UseNativeDtm));\n" +
            "  const useH0063=(editProf==='hdr'&&!s.hdr10UseNativeDtm);\n" +
            "  const st2084Preview=(useH0063&&!!s.hdr10St2084TrackEnabled);\n" +
            "  const effMode=isHdr?'eotf':eotfMode;\n" +
            "  const bypass=live&&!!(t&&t.bypass),blank=live&&!!(t&&t.blanked);\n" +
            "  const estPeak=(editProf==='hdr')?(s.measuredPeakNits||170):calcBaselinePreview(profScreenSize(s,editProf),profScreenGain(s,editProf),(s.irisMode!=null)?Number(s.irisMode):2,isHdr,lookIdx(s[pKey('LookMode')])).nits;\n" +
            "  const peakNits=Math.max(15,(live?t.peakNits:estPeak)||170);\n" +
            "  const curSdrMode=live?(t.sdrLutMode||0):(s.sdrLutMode||0);\n" +
            "  const isDynGamma=!isHdr&&curSdrMode===1;\n" +
            "  const optL=live?(blank?0:(bypass?1:(t.optRatio||1))):1;\n" +
            "  const kMode=Number(s[pKey('KneeMode')]!=null?s[pKey('KneeMode')]:(live?(t.kneeMode||0):0));\n" +
            "  const kVal=kneeDragging?Number($('kneeSlider').value):(kMode===1?Number(s[pKey('ManualKneeInputPct')]||50):Number(s[pKey('HighlightKneePct')]||(isDynHdr?80:75)));\n" +
            "  const csLive=live?Math.max(1.0,t.codeScale||1.0):1.0;\n" +
            "  let effKnee=0.75,kneeX=1.0,manualClamped=false;\n" +
            "  if(kMode===1){\n" +
            "    const xIn=Math.max(0.25,Math.min(0.85,kVal/100));\n" +
            "    const dIn=isHdr?Math.pow(Math.min(1,pqNits(xIn)/peakNits),1/2.2):xIn;\n" +
            "    const rawK=csLive*dIn;\n" +
            "    effKnee=Math.max(0.20,Math.min(0.92,rawK));\n" +
            "    manualClamped=(csLive>1.005&&rawK>0.92);\n" +
            "    const dEff=Math.min(1.0,effKnee/csLive);\n" +
            "    kneeX=(csLive>1.005)?(isHdr?nitsToPq(peakNits*Math.pow(dEff,2.2)):dEff):xIn;\n" +
            "  }else{\n" +
            "    effKnee=Math.max(0.50,Math.min(0.92,kVal/100));\n" +
            "    if(isHdr&&isDynHdr){\n" +
            "      effKnee=Math.max(effKnee,Math.min(0.90,effKnee+0.08));\n" +
            "    }else if(isHdr&&csLive>1.35){\n" +
            "      const df=Math.max(0,Math.min(1,(csLive-1.35)/1.15));\n" +
            "      effKnee=Math.max(0.45,Math.min(effKnee,effKnee-0.16*df));\n" +
            "    }\n" +
            "    const dEff=Math.min(1.0,effKnee/csLive);\n" +
            "    kneeX=isHdr?nitsToPq(peakNits*Math.pow(dEff,2.2)):dEff;\n" +
            "  }\n" +
            "  const ki=$('lblKneeInfo');\n" +
            "  if(ki){\n" +
            "    if(kMode===1){\n" +
            "      ki.textContent=(csLive>1.02)?(manualClamped?('Manual target '+kVal+'% clamped to '+Math.round(kneeX*100)+'% input (prevents highlight clipping)'):('Manual roll-off starts right at '+Math.round(kneeX*100)+'% input'))\n" +
            "        :('Manual target '+kVal+'% input (engages as laser dims)');\n" +
            "    }else{\n" +
            "      ki.textContent=(csLive>1.02)?('Adaptive headroom '+kVal+'% — live roll-off @ '+Math.round(kneeX*100)+'% input')\n" +
            "        :('Adaptive headroom '+kVal+'% — auto-scales as laser dims');\n" +
            "    }\n" +
            "  }\n" +
            "  const tMode=Number(s[pKey('ToeMode')]!=null?s[pKey('ToeMode')]:(live?(t.toeMode||0):0));\n" +
            "  const toeScale=(tMode===1)?(live?Math.max(0,Math.min(1,(1-optL)*2)):1.0):1.0;\n" +
            "  const rawToeVal=live?(lowEndDragging?Number($('lowEndSlider').value):(t.lowEndLift||0)):Number($('lowEndSlider').value||0);\n" +
            "  const toeVal=rawToeVal*toeScale;\n" +
            "  const ti=$('lblToeInfo');\n" +
            "  if(ti){\n" +
            "    if(tMode===1){\n" +
            "      ti.textContent=live?('Dynamic (dark scenes) — '+Math.round(toeScale*100)+'% active (eff Toe '+fmtSigned(Math.round(toeVal))+'; bright scenes stay at 0)')\n" +
            "        :'Dynamic (dark scenes) — fades in smoothly as the laser dims (bright scenes stay at 0).';\n" +
            "    }else{\n" +
            "      ti.textContent='Constant — applies '+fmtSigned(rawToeVal)+' to all scenes while keeping pure black at zero.';\n" +
            "    }\n" +
            "  }\n" +
            "  const px=42,py=38,pw=W-56,ph=H-72;\n" +
            "  ctx.strokeStyle='#172030';ctx.lineWidth=1;\n" +
            "  const xMax=(effMode==='toe')?0.20:((effMode==='gamma')?0.95:1.0);\n" +
            "  const xMin=(effMode==='gamma')?0.02:0.0;\n" +
            "  const yLogMin=Math.log10(0.005),yLogMax=Math.log10((effMode==='toe'&&isHdr)?25:peakNits);\n" +
            "  const normY=v=>{\n" +
            "    if(effMode==='gamma'){\n" +
            "      if(!isHdr)return Math.max(0,Math.min(1,(v-1.4)/1.6));\n" +
            "      return Math.max(0,Math.min(1,(v-25)/175));\n" +
            "    }\n" +
            "    if(isHdr)return Math.max(0,Math.min(1,(Math.log10(Math.max(0.005,v))-yLogMin)/(yLogMax-yLogMin)));\n" +
            "    if(effMode==='toe')return Math.max(0,Math.min(1,(Math.pow(Math.max(0,v),1/2.2))/0.25));\n" +
            "    return Math.max(0,Math.min(1,v));\n" +
            "  };\n" +
            "  const yLabels=(effMode==='gamma')?(isHdr?[25,75,100,150,200]:[1.4,1.8,2.2,2.6,3.0])\n" +
            "    :(isHdr?((effMode==='toe')?[0.01,0.1,1,10]:[0.01,0.1,1,10].concat(peakNits>=115?[100,peakNits]:[peakNits])):((effMode==='toe')?[0,5,10,15,20,25]:[0,25,50,75,100]));\n" +
            "  ctx.font='10px monospace';\n" +
            "  yLabels.forEach(lbl=>{\n" +
            "    const vNorm=(effMode==='gamma'||isHdr)?normY(lbl):(lbl/((effMode==='toe')?25:100));\n" +
            "    const gy=py+ph-vNorm*ph;\n" +
            "    ctx.strokeStyle='#172030';ctx.beginPath();ctx.moveTo(px,gy);ctx.lineTo(px+pw,gy);ctx.stroke();\n" +
            "    ctx.fillStyle='#64748B';ctx.fillText(isHdr&&effMode!=='gamma'?(lbl>=1?(Math.round(lbl)+'n'):(lbl+'n')):(effMode==='gamma'?(isHdr?(lbl+'%'):lbl.toFixed(1)):(lbl+'%')),4,gy+3);\n" +
            "  });\n" +
            "  const xTicks=(effMode==='toe')?[0,0.05,0.10,0.15,0.20]:[0.10,0.25,0.50,0.75,0.95];\n" +
            "  xTicks.forEach(xv=>{\n" +
            "    const gx=px+((xv-xMin)/(xMax-xMin))*pw;\n" +
            "    ctx.strokeStyle='#172030';ctx.beginPath();ctx.moveTo(gx,py);ctx.lineTo(gx,py+ph);ctx.stroke();\n" +
            "    ctx.fillStyle='#64748B';ctx.fillText(Math.round(xv*100)+'%',Math.min(px+pw-24,gx-8),py+ph+12);\n" +
            "  });\n" +
            "  const showKneeMark=effMode!=='toe'&&!isDynGamma&&!bypass&&!blank&&((live&&t.lutComp&&t.gain>1.02)||(kMode===1));\n" +
            "  if(showKneeMark&&kneeX>=xMin&&kneeX<=xMax){\n" +
            "    const kx=px+((kneeX-xMin)/(xMax-xMin))*pw;\n" +
            "    const kActive=(live&&t.lutComp&&t.gain>1.02);\n" +
            "    ctx.save();ctx.setLineDash([3,3]);ctx.strokeStyle=kActive?'rgba(251,191,36,0.75)':'rgba(251,191,36,0.35)';ctx.beginPath();ctx.moveTo(kx,py);ctx.lineTo(kx,py+ph);ctx.stroke();ctx.restore();\n" +
            "    ctx.fillStyle='#FBBF24';ctx.fillText('KNEE '+Math.round(kneeX*100)+'%',Math.min(px+pw-60,kx+3),py+11);\n" +
            "  }\n" +
            "  const N=96,refArr=[],baseArr=[],liveArr=[];\n" +
            "  const dtmMidVal=(editProf==='hdr'&&s.hdr10UseNativeDtm)?(dtmMidDragging?Number($('dtmMidSlider').value):Number(s.hdr10NativeDtmMidtonePct||0)):0;\n" +
            "  const dtmHiVal=(editProf==='hdr'&&s.hdr10UseNativeDtm)?(dtmHiDragging?Number($('dtmHiSlider').value):Number(s.hdr10NativeDtmHighlightPct||0)):0;\n" +
            "  const usePreview=(!live||lowEndDragging||kneeDragging||dtmMidDragging||dtmHiDragging);\n" +
            "  for(let i=0;i<=N;i++){\n" +
            "    const x=xMin+(i/N)*(xMax-xMin);\n" +
            "    let rb,bl,lv;\n" +
            "    if(!live){\n" +
            "      const xp=applyToeOnly(x,toeVal);\n" +
            "      if(!isHdr){const r=Math.pow(x,2.2),y=Math.pow(xp,2.2);rb=r;bl=r;lv=y;}\n" +
            "      else if(useH0063){\n" +
            "        const pq=Math.min(peakNits,pqNits(x)),d=h0063StockD(x);\n" +
            "        const stockY=peakNits*Math.pow(d,2.2);\n" +
            "        rb=pq;bl=stockY;\n" +
            "        if(st2084Preview){\n" +
            "          const pRef=Math.max(100,Math.min(340.5,peakNits));\n" +
            "          const uRaw=Math.min(716.5,pqNits(x))/pRef;\n" +
            "          const uMax=Math.pow(716.5/pRef,1/2.2);\n" +
            "          let u=Math.pow(Math.max(0,uRaw),1/2.2);\n" +
            "          if(toeVal!==0&&u>0)u=applyToeOnly(Math.min(1,u),toeVal);\n" +
            "          const yOut=solveShoulderOut(u,uMax,effKnee);\n" +
            "          lv=peakNits*Math.pow(yOut,2.2);\n" +
            "        }else{\n" +
            "          lv=peakNits*Math.pow(applyToeOnly(d,toeVal),2.2);\n" +
            "        }\n" +
            "      }\n" +
            "      else{const pq=Math.min(peakNits,pqNits(x)),d=Math.pow(pq/peakNits,1/2.2);let dp=applyToeOnly(d,toeVal);if(dtmMidVal||dtmHiVal)dp=applyNativeDtmShaping(dp,dtmMidVal,dtmHiVal);rb=pq;bl=pq;lv=peakNits*Math.pow(dp,2.2);}\n" +
            "    }else{\n" +
            "      const b=evalCurve(x,isHdr,peakNits,optL,t.baseCurve,t.baseLow16,bypass,useH0063);\n" +
            "      const l=usePreview?evalPreviewCurve(x,isHdr,peakNits,optL,csLive,effKnee,isDynGamma,toeVal,dtmMidVal,dtmHiVal)\n" +
            "        :evalCurve(x,isHdr,peakNits,optL,t.lutCurve,t.lutLow16,bypass,useH0063);\n" +
            "      rb=b.ref;bl=b.y;lv=l.y;\n" +
            "    }\n" +
            "    const mapM=(v,rf)=>{\n" +
            "      if(effMode==='gamma'){\n" +
            "        if(!isHdr)return (x>0.005&&v>1e-7)?(Math.log(v)/Math.log(x)):2.2;\n" +
            "        return (rf>0.002)?(100*v/rf):100;\n" +
            "      }\n" +
            "      return v;\n" +
            "    };\n" +
            "    refArr.push(normY(mapM(rb,rb)));baseArr.push(normY(mapM(bl,rb)));liveArr.push(normY(mapM(lv,rb)));\n" +
            "  }\n" +
            "  if(toeVal!==0&&!bypass&&!blank){\n" +
            "    ctx.fillStyle=toeVal>0?'rgba(251,191,36,0.22)':'rgba(96,165,250,0.24)';\n" +
            "    ctx.beginPath();\n" +
            "    for(let i=0;i<=N;i++){const gx=px+(i/N)*pw,gy=py+ph-liveArr[i]*ph;if(i===0)ctx.moveTo(gx,gy);else ctx.lineTo(gx,gy);}\n" +
            "    for(let i=N;i>=0;i--){const gx=px+(i/N)*pw,gy=py+ph-baseArr[i]*ph;ctx.lineTo(gx,gy);}\n" +
            "    ctx.closePath();ctx.fill();\n" +
            "  }\n" +
            "  const strokeArr=(arr,col,lw,dash)=>{ctx.save();if(dash)ctx.setLineDash(dash);ctx.strokeStyle=col;ctx.lineWidth=lw;ctx.beginPath();\n" +
            "    arr.forEach((v,i)=>{const gx=px+(i/N)*pw,gy=py+ph-v*ph;if(i===0)ctx.moveTo(gx,gy);else ctx.lineTo(gx,gy);});ctx.stroke();ctx.restore();};\n" +
            "  strokeArr(refArr,'rgba(148,163,184,0.5)',1.3,[4,4]);\n" +
            "  strokeArr(baseArr,'#A78BFA',1.6,[3,3]);\n" +
            "  strokeArr(liveArr,'#25D3B6',2.2,null);\n" +
            "  ctx.fillStyle='rgba(10,15,24,0.88)';ctx.fillRect(px,6,pw,26);\n" +
            "  ctx.font='bold 11px monospace';ctx.fillStyle=isHdr?'#FBBF24':'#38BDF8';\n" +
            "  const gainStr=live?((t.gain||1).toFixed(2)+'x'):'1.00x';\n" +
            "  const sdrLbl=(curSdrMode===1)?'SDR DYN-GAMMA':'SDR GAMMA 2.2';\n" +
            "  const hdrTag=(PROF_META[editProf]?PROF_META[editProf].lbl:'HDR10')+' PQ '+peakNits+'n';\n" +
            "  ctx.fillText((isHdr?hdrTag:sdrLbl)+'  L='+optL.toFixed(2)+'  LUT='+gainStr+'  TOE='+fmtSigned(Math.round(toeVal))+(tMode===1?'D':'')+(live?(bypass?' [STOCK — NATIVE DBLE/DTM]':(blank?' [BLANK]':'')):' [PREVIEW]'),px+8,23);\n" +
            "  if(live&&bypass){\n" +
            "    ctx.fillStyle='rgba(15,23,42,0.84)';ctx.fillRect(px+44,py+ph/2-18,pw-88,36);\n" +
            "    ctx.strokeStyle='rgba(251,191,36,0.55)';ctx.strokeRect(px+44,py+ph/2-18,pw-88,36);\n" +
            "    ctx.font='bold 11px sans-serif';ctx.fillStyle='#FBBF24';ctx.textAlign='center';\n" +
            "    ctx.fillText('Stock mode: FPGA DBLE & DTM active (no HAL curve readback)',px+pw/2,py+ph/2+4);\n" +
            "    ctx.textAlign='left';\n" +
            "  }\n" +
            "  const ptY=x=>{if(!live){const r=evalCurve(x,isHdr,peakNits,1,null,null,true,useH0063).ref;if(!isHdr)return Math.pow(applyToeOnly(x,toeVal),2.2);const d=applyToeOnly(useH0063?h0063StockD(x):Math.pow(r/peakNits,1/2.2),toeVal);return peakNits*Math.pow(d,2.2);}\n" +
            "    return (usePreview?evalCurve(applyToeOnly(x,toeVal),isHdr,peakNits,optL,t.baseCurve,t.baseLow16,bypass,useH0063):evalCurve(x,isHdr,peakNits,optL,t.lutCurve,t.lutLow16,bypass,useH0063)).y;};\n" +
            "  const e5=ptY(0.05),e10=ptY(0.10),e50=ptY(0.50);\n" +
            "  ctx.font='10px monospace';ctx.fillStyle='#94A3B8';\n" +
            "  const statStr=isHdr?('@10%='+e10.toFixed(2)+'n  @50%='+Math.round(e50)+'n')\n" +
            "    :('Eff g: @5%='+(e5>1e-6?(Math.log(e5)/Math.log(0.05)).toFixed(2):'--')+' @10%='+(e10>1e-6?(Math.log(e10)/Math.log(0.10)).toFixed(2):'--')+' @50%='+(e50>1e-6?(Math.log(e50)/Math.log(0.50)).toFixed(2):'--'));\n" +
            "  ctx.fillText('Gray=Ref  Violet=DynBase(0)  Teal=Live   |   '+statStr,px,H-6);\n" +
            "}\n" +
            "async function pollTel(){\n" +
            "  if(!paused){try{const t=await req('/api/telemetry');pushFrame(t);$('appMsg').textContent='';}catch(e){if(e.message!=='Unauthorized')$('appMsg').textContent=e.message;}}\n" +
            "  if(!$('appView').classList.contains('hidden'))telTimer=setTimeout(pollTel,125);\n" +
            "}\n" +
            "async function pollCfg(){\n" +
            "  const ep=cfgEpoch;\n" +
            "  try{\n" +
            "    const d=await req('/api/status');\n" +
            "    const pp=await req('/api/profile-presets');\n" +
            "    if(ep===cfgEpoch&&patchInFlight===0&&!sizeDragging&&!gainDragging&&!lowEndDragging&&!kneeDragging&&!dtmMidDragging&&!dtmHiDragging){\n" +
            "      profilePresets=pp;\n" +
            "      renderCfg(d);\n" +
            "    }\n" +
            "  }catch(e){}\n" +
            "  if(!$('appView').classList.contains('hidden'))cfgTimer=setTimeout(pollCfg,1500);\n" +
            "}\n" +
            "$('btnBackup').onclick=async()=>{\n" +
            "  try{const d=await req('/api/backup');const a=document.createElement('a');a.href=URL.createObjectURL(new Blob([JSON.stringify(d,null,1)],{type:'application/json'}));a.download='xgimi-dynamic-engine-backup-'+new Date().toISOString().slice(0,10)+'.json';a.click();$('presetInfo').textContent='Backup downloaded.';}\n" +
            "  catch(e){$('presetInfo').textContent=e.message;}\n" +
            "};\n" +
            "$('btnRestore').onclick=()=>$('restoreFile').click();\n" +
            "$('restoreFile').onchange=async()=>{\n" +
            "  const f=$('restoreFile').files[0];$('restoreFile').value='';if(!f)return;\n" +
            "  if(!confirm('Restore \"'+f.name+'\"? This replaces all current settings and presets.'))return;\n" +
            "  try{await req('/api/backup',{method:'POST',headers:{'Content-Type':'application/json'},body:await f.text()});profilePresets=await req('/api/profile-presets');renderCfg(await req('/api/status'));$('presetInfo').textContent='Backup restored.';}\n" +
            "  catch(e){$('presetInfo').textContent=e.message;}\n" +
            "};\n" +
            "async function patch(obj){\n" +
            "  const myEp=++cfgEpoch;patchInFlight++;\n" +
            "  try{\n" +
            "    const d=await req('/api/config',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(obj)});\n" +
            "    if(myEp===cfgEpoch)renderCfg(d);\n" +
            "    $('appMsg').textContent='';\n" +
            "  }catch(e){$('appMsg').textContent=e.message;}\n" +
            "  finally{patchInFlight=Math.max(0,patchInFlight-1);}\n" +
            "}\n" +
            "function toggleLut(p){if(!cfgState)return;const k=p+'LutCompensationEnabled';const o={};o[k]=!cfgState.settings[k];patch(o);}\n" +
            "function setLowEnd(v){$('lowEndSlider').value=v;$('lblLowEnd').textContent=fmtSigned(v);const o={};o[pKey('LowEndLutLiftPct')]=v;patch(o);}\n" +
            "function setDtmMid(v){$('dtmMidSlider').value=v;$('lblDtmMid').textContent=fmtSigned(v);patch({hdr10NativeDtmMidtonePct:v});}\n" +
            "function setDtmHi(v){$('dtmHiSlider').value=v;$('lblDtmHi').textContent=fmtSigned(v);patch({hdr10NativeDtmHighlightPct:v});}\n" +
            "function kneePatchKey(){const m=(cfgState&&cfgState.settings)?Number(cfgState.settings[pKey('KneeMode')]||0):0;return pKey(m===1?'ManualKneeInputPct':'HighlightKneePct');}\n" +
            "function resetKnee(){const m=(cfgState&&cfgState.settings)?Number(cfgState.settings[pKey('KneeMode')]||0):0;const v=m===1?50:75;$('kneeSlider').value=v;$('lblKnee').textContent=v+'%';const o={};o[kneePatchKey()]=v;patch(o);}\n" +
            "function resetRgbTrim(){patch({lowLaserRedTrimPct:0,lowLaserGreenTrimPct:0,lowLaserBlueTrimPct:0});}\n" +
            "function syncDataSetButtons(key,val){\n" +
            "  document.querySelectorAll('button[data-set=\"'+key+'\"]').forEach(b=>b.classList.toggle('on',Number(b.getAttribute('data-val'))===val));\n" +
            "}\n" +
            "function syncDataPsetButtons(suffix,val){\n" +
            "  document.querySelectorAll('button[data-pset=\"'+suffix+'\"]').forEach(b=>b.classList.toggle('on',Number(b.getAttribute('data-val'))===val));\n" +
            "}\n" +
            "function finishSizeDrag(force){\n" +
            "  if(!sizeDragging&&!force)return;\n" +
            "  sizeDragging=false;clearTimeout(sizeTimer);\n" +
            "  const v=Number($('screenSizeSlider').value);\n" +
            "  const k=pKey('ScreenSizeInches');\n" +
            "  if(force||!cfgState||!cfgState.settings||cfgState.settings[k]!==v){const o={};o[k]=v;patch(o);}\n" +
            "}\n" +
            "function finishGainDrag(force){\n" +
            "  if(!gainDragging&&!force)return;\n" +
            "  gainDragging=false;clearTimeout(gainTimer);\n" +
            "  const v=Number($('screenGainSlider').value);\n" +
            "  const k=pKey('ScreenGainPct');\n" +
            "  if(force||!cfgState||!cfgState.settings||cfgState.settings[k]!==v){const o={};o[k]=v;patch(o);}\n" +
            "}\n" +
            "$('screenSizeSlider').oninput=()=>{\n" +
            "  sizeDragging=true;\n" +
            "  const v=Number($('screenSizeSlider').value);\n" +
            "  syncDataPsetButtons('ScreenSizeInches',v);\n" +
            "  if(cfgState)renderBaselineLabels(cfgState.settings);\n" +
            "  clearTimeout(sizeTimer);sizeTimer=setTimeout(()=>{const o={};o[pKey('ScreenSizeInches')]=Number($('screenSizeSlider').value);patch(o);},90);\n" +
            "};\n" +
            "$('screenSizeSlider').onchange=()=>finishSizeDrag(true);\n" +
            "$('screenSizeSlider').onpointerup=()=>finishSizeDrag(false);\n" +
            "$('screenSizeSlider').ontouchend=()=>finishSizeDrag(false);\n" +
            "$('screenSizeSlider').onblur=()=>finishSizeDrag(false);\n" +
            "$('screenGainSlider').oninput=()=>{\n" +
            "  gainDragging=true;\n" +
            "  const v=Number($('screenGainSlider').value);\n" +
            "  syncDataPsetButtons('ScreenGainPct',v);\n" +
            "  if(cfgState)renderBaselineLabels(cfgState.settings);\n" +
            "  clearTimeout(gainTimer);gainTimer=setTimeout(()=>{const o={};o[pKey('ScreenGainPct')]=Number($('screenGainSlider').value);patch(o);},90);\n" +
            "};\n" +
            "$('screenGainSlider').onchange=()=>finishGainDrag(true);\n" +
            "$('screenGainSlider').onpointerup=()=>finishGainDrag(false);\n" +
            "$('screenGainSlider').ontouchend=()=>finishGainDrag(false);\n" +
            "$('screenGainSlider').onblur=()=>finishGainDrag(false);\n" +
            "$('lowEndSlider').oninput=()=>{\n" +
            "  lowEndDragging=true;\n" +
            "  const v=Number($('lowEndSlider').value);\n" +
            "  $('lblLowEnd').textContent=fmtSigned(v);\n" +
            "  clearTimeout(lowEndTimer);lowEndTimer=setTimeout(()=>{const o={};o[pKey('LowEndLutLiftPct')]=v;patch(o);},80);\n" +
            "};\n" +
            "$('lowEndSlider').onchange=()=>{lowEndDragging=false;clearTimeout(lowEndTimer);const o={};o[pKey('LowEndLutLiftPct')]=Number($('lowEndSlider').value);patch(o);};\n" +
            "$('kneeSlider').oninput=()=>{\n" +
            "  kneeDragging=true;\n" +
            "  const v=Number($('kneeSlider').value);\n" +
            "  $('lblKnee').textContent=v+'%';\n" +
            "  clearTimeout(kneeTimer);kneeTimer=setTimeout(()=>{const o={};o[kneePatchKey()]=v;patch(o);},80);\n" +
            "};\n" +
            "$('kneeSlider').onchange=()=>{kneeDragging=false;clearTimeout(kneeTimer);const o={};o[kneePatchKey()]=Number($('kneeSlider').value);patch(o);};\n" +
            "$('dtmMidSlider').oninput=()=>{\n" +
            "  dtmMidDragging=true;\n" +
            "  const v=Number($('dtmMidSlider').value);\n" +
            "  $('lblDtmMid').textContent=fmtSigned(v);\n" +
            "  clearTimeout(dtmMidTimer);dtmMidTimer=setTimeout(()=>patch({hdr10NativeDtmMidtonePct:v}),80);\n" +
            "};\n" +
            "$('dtmMidSlider').onchange=()=>{dtmMidDragging=false;clearTimeout(dtmMidTimer);patch({hdr10NativeDtmMidtonePct:Number($('dtmMidSlider').value)});};\n" +
            "$('dtmHiSlider').oninput=()=>{\n" +
            "  dtmHiDragging=true;\n" +
            "  const v=Number($('dtmHiSlider').value);\n" +
            "  $('lblDtmHi').textContent=fmtSigned(v);\n" +
            "  clearTimeout(dtmHiTimer);dtmHiTimer=setTimeout(()=>patch({hdr10NativeDtmHighlightPct:v}),80);\n" +
            "};\n" +
            "$('dtmHiSlider').onchange=()=>{dtmHiDragging=false;clearTimeout(dtmHiTimer);patch({hdr10NativeDtmHighlightPct:Number($('dtmHiSlider').value)});};\n" +
            "[['sldR','lblR','lowLaserRedTrimPct'],['sldG','lblG','lowLaserGreenTrimPct'],['sldB','lblB','lowLaserBlueTrimPct']].forEach(([sid,lid,key])=>{\n" +
            "  $(sid).oninput=()=>$(lid).textContent=fmtSigned($(sid).value)+'%';\n" +
            "  $(sid).onchange=()=>{const o={};o[key]=Number($(sid).value);patch(o);};\n" +
            "});\n" +
            "$('glossarySearch').oninput=()=>{\n" +
            "  const q=$('glossarySearch').value.trim().toLowerCase();\n" +
            "  const list=$('glossaryList');let shown=0;\n" +
            "  let curSec=null,secHas=false;\n" +
            "  Array.from(list.children).forEach(el=>{\n" +
            "    if(el.classList.contains('gloss-sec')){\n" +
            "      if(curSec)curSec.classList.toggle('hidden',!secHas);\n" +
            "      curSec=el;secHas=false;\n" +
            "    }else if(el.classList.contains('gloss-item')){\n" +
            "      const hit=!q||el.textContent.toLowerCase().indexOf(q)>=0;\n" +
            "      el.classList.toggle('hidden',!hit);\n" +
            "      if(hit){secHas=true;shown++;}\n" +
            "    }\n" +
            "  });\n" +
            "  if(curSec)curSec.classList.toggle('hidden',!secHas);\n" +
            "  $('glossaryEmpty').classList.toggle('hidden',shown>0);\n" +
            "};\n" +
            "$('btnPause').onclick=()=>{paused=!paused;$('btnPause').textContent=paused?'Resume Live':'Pause';$('btnPause').className=paused?'warn':'';if(paused){scrubIdx=frames.length-1;$('scrubInfo').textContent='PAUSED ('+(scrubIdx+1)+'/'+frames.length+')';}else{$('scrubInfo').textContent='LIVE';}};\n" +
            "$('scrub').oninput=()=>{paused=true;$('btnPause').textContent='Resume Live';$('btnPause').className='warn';scrubIdx=Number($('scrub').value);$('scrubInfo').textContent='FRAME '+(scrubIdx+1)+'/'+frames.length;};\n" +
            "$('btnRec').onclick=()=>{\n" +
            "  if(recorder&&recorder.state==='recording'){recorder.stop();$('btnRec').textContent='Record WebM';$('btnRec').className='';return;}\n" +
            "  if(!window.MediaRecorder||!$('histCanvas').captureStream){$('appMsg').textContent='WebM MediaRecorder unavailable on this browser.';return;}\n" +
            "  recChunks=[];const st=$('histCanvas').captureStream(15);recorder=new MediaRecorder(st,{mimeType:'video/webm'});\n" +
            "  recorder.ondataavailable=e=>{if(e.data&&e.data.size>0)recChunks.push(e.data);};\n" +
            "  recorder.onstop=()=>{const a=document.createElement('a');a.href=URL.createObjectURL(new Blob(recChunks,{type:'video/webm'}));a.download='xgimi-titan-noir-histogram.webm';a.click();};\n" +
            "  recorder.start(250);$('btnRec').textContent='Stop Rec';$('btnRec').className='danger';\n" +
            "};\n" +
            "$('btnLogin').onclick=async()=>{\n" +
            "  $('loginMsg').textContent='';\n" +
            "  try{const d=await req('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin:$('pinInput').value.trim()})});$('pinInput').value='';showAuth(true,d.pinEnabled!==false);}\n" +
            "  catch(e){$('loginMsg').textContent=e.message;}\n" +
            "};\n" +
            "$('pinInput').addEventListener('keydown',e=>{if(e.key==='Enter')$('btnLogin').click();});\n" +
            "$('newPinInput').addEventListener('keydown',e=>{if(e.key==='Enter')saveCustomPin();});\n" +
            "$('btnLogout').onclick=async()=>{const d=await fetch('/api/logout',{method:'POST',credentials:'same-origin'}).then(r=>r.json()).catch(()=>({}));showAuth(!!d.authenticated,!!d.pinEnabled);};\n" +
            "['btnMaster','btnBypass','btnHud','btnBlockDble','btnScatterGuard','btnFftb','btnAutoIris','btnAntiClip'].forEach(id=>{\n" +
            "  $(id).onclick=()=>{if(!cfgState)return;const k=$(id).getAttribute('data-k');const o={};o[k]=(k==='bypass')?!cfgState.bypass:!cfgState.settings[k];patch(o);};\n" +
            "});\n" +
            "document.querySelectorAll('button[data-pset]').forEach(b=>{\n" +
            "  b.onclick=()=>{const k=pKey(b.getAttribute('data-pset')),v=Number(b.getAttribute('data-val'));const o={};o[k]=v;patch(o);};\n" +
            "});\n" +
            "document.querySelectorAll('button[data-set]').forEach(b=>{\n" +
            "  b.onclick=()=>{\n" +
            "    const k=b.getAttribute('data-set'),v=Number(b.getAttribute('data-val'));\n" +
            "    if(k==='screenSizeInches'){sizeDragging=false;clearTimeout(sizeTimer);$('screenSizeSlider').value=v;if(cfgState&&cfgState.settings){cfgState.settings.screenSizeInches=v;renderBaselineLabels(cfgState.settings);}syncDataSetButtons(k,v);}\n" +
            "    else if(k==='screenGainPct'){gainDragging=false;clearTimeout(gainTimer);$('screenGainSlider').value=v;if(cfgState&&cfgState.settings){cfgState.settings.screenGainPct=v;renderBaselineLabels(cfgState.settings);}syncDataSetButtons(k,v);}\n" +
            "    else if(k==='irisMode'&&cfgState&&cfgState.settings){cfgState.settings.irisMode=v;renderBaselineLabels(cfgState.settings);syncDataSetButtons(k,v);}\n" +
            "    const o={};o[k]=v;\n" +
            "    if(k==='irisMode'){o.activeProfile=editProf;if(cfgState&&cfgState.settings){cfgState.settings[editProf+'IrisMode']=v;}}\n" +
            "    patch(o);\n" +
            "  };\n" +
            "});\n" +
            "req('/api/auth').then(d=>showAuth(!!d.authenticated,!!d.pinEnabled)).catch(()=>showAuth(false,true));\n" +
            "</script>\n" +
            "</body>\n" +
            "</html>\n" +
            "";
}
