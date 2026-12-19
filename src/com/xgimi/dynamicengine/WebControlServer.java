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
    }

    private static final String COOKIE_NAME = "XGIMI_SID";
    private static final int MAX_SESSIONS = 16;
    private static final long SESSION_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_BAD_ATTEMPTS = 5;
    private static final long LOCKOUT_MS = 60_000L;
    private static final int MAX_REQUEST_BYTES = 16 * 1024;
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
                }
            }

            if (contentLength < 0 || contentLength > MAX_REQUEST_BYTES) {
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

            String sid = extractCookie(cookieHeader, COOKIE_NAME);

            if ("GET".equals(method) && "/".equals(path)) {
                sendHtml(out, 200, HTML_PAGE);
                return;
            }
            if ("GET".equals(method) && "/api/auth".equals(path)) {
                boolean authed = isSessionValid(sid);
                sendJson(out, 200, "{\"authenticated\":" + authed + ",\"version\":\"1.5.2\"}", null);
                return;
            }
            if ("POST".equals(method) && "/api/login".equals(path)) {
                handleLogin(out, remoteIp, body);
                return;
            }
            if ("POST".equals(method) && "/api/logout".equals(path)) {
                if (sid != null) sessions.remove(sid);
                String clearCookie = COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0";
                sendJson(out, 200, "{\"authenticated\":false}", clearCookie);
                return;
            }
            if ("GET".equals(method) && "/api/status".equals(path)) {
                if (!isSessionValid(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                        backend.isBypassActive()), null);
                return;
            }
            if ("GET".equals(method) && "/api/telemetry".equals(path)) {
                if (!isSessionValid(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                sendJson(out, 200, buildTelemetryJson(backend.getTelemetry()), null);
                return;
            }
            if ("POST".equals(method) && "/api/config".equals(path)) {
                if (!isSessionValid(sid)) {
                    sendJson(out, 401, "{\"error\":\"Unauthorized\"}", null);
                    return;
                }
                handleUpdateConfig(out, body);
                return;
            }

            sendJson(out, 404, "{\"error\":\"Not found\"}", null);
        } catch (Exception ignored) {
            // Client dropped or timed out cleanly
        }
    }

    private void handleLogin(OutputStream out, String remoteIp, String body) throws IOException {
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
                    && submittedPin.length() == 6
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
        sendJson(out, 200, "{\"authenticated\":true}", setCookie);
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

        boolean settingsChanged = false;
        if (json.containsKey("bypass")) {
            Boolean v = asBool(json.get("bypass"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid bypass\"}", null); return; }
            backend.setBypassActive(v);
        }
        if (json.containsKey("enabled")) {
            Boolean v = asBool(json.get("enabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid enabled\"}", null); return; }
            next.enabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("sdrDimmingFloor")) {
            Integer v = asInt(json.get("sdrDimmingFloor"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrDimmingFloor\"}", null); return; }
            next.sdrDimmingFloor = ConfigStore.clamp(v, 3, 300);
            settingsChanged = true;
        }
        if (json.containsKey("sdrDimmingStrength")) {
            Integer v = asInt(json.get("sdrDimmingStrength"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrDimmingStrength\"}", null); return; }
            next.sdrDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.sdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.sdrDimmingStrength);
            settingsChanged = true;
        }
        if (json.containsKey("sdrLutCompensationEnabled")) {
            Boolean v = asBool(json.get("sdrLutCompensationEnabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrLutCompensationEnabled\"}", null); return; }
            next.sdrLutCompensationEnabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("sdrHighlightKneePct")) {
            Integer v = asInt(json.get("sdrHighlightKneePct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrHighlightKneePct\"}", null); return; }
            next.sdrHighlightKneePct = ConfigStore.snapKnee(v);
            settingsChanged = true;
        }
        if (json.containsKey("sdrKneeMode")) {
            Integer v = asInt(json.get("sdrKneeMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrKneeMode\"}", null); return; }
            next.sdrKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
            settingsChanged = true;
        }
        if (json.containsKey("sdrManualKneeInputPct")) {
            Integer v = asInt(json.get("sdrManualKneeInputPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrManualKneeInputPct\"}", null); return; }
            next.sdrManualKneeInputPct = ConfigStore.clampManualKnee(v);
            settingsChanged = true;
        }
        if (json.containsKey("sdrLowEndLutLiftPct")) {
            Integer v = asInt(json.get("sdrLowEndLutLiftPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrLowEndLutLiftPct\"}", null); return; }
            next.sdrLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("sdrLutMode")) {
            Integer v = asInt(json.get("sdrLutMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid sdrLutMode\"}", null); return; }
            next.sdrLutMode = ConfigStore.clamp(v, ConfigStore.SDR_LUT_KNEE_COMP, ConfigStore.SDR_LUT_DYNAMIC_GAMMA);
            settingsChanged = true;
        }
        if (json.containsKey("hdrDimmingFloor")) {
            Integer v = asInt(json.get("hdrDimmingFloor"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrDimmingFloor\"}", null); return; }
            next.hdrDimmingFloor = ConfigStore.clamp(v, 3, 300);
            settingsChanged = true;
        }
        if (json.containsKey("hdrDimmingStrength")) {
            Integer v = asInt(json.get("hdrDimmingStrength"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrDimmingStrength\"}", null); return; }
            next.hdrDimmingStrength = ConfigStore.clamp(v, ConfigStore.STRENGTH_SUBTLE, ConfigStore.STRENGTH_DEEP);
            next.hdrMaxLinearGain = (float) ConfigStore.defaultMaxGainForStrength(next.hdrDimmingStrength);
            settingsChanged = true;
        }
        if (json.containsKey("hdrLutCompensationEnabled")) {
            Boolean v = asBool(json.get("hdrLutCompensationEnabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrLutCompensationEnabled\"}", null); return; }
            next.hdrLutCompensationEnabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("hdrHighlightKneePct")) {
            Integer v = asInt(json.get("hdrHighlightKneePct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrHighlightKneePct\"}", null); return; }
            next.hdrHighlightKneePct = ConfigStore.snapKnee(v);
            settingsChanged = true;
        }
        if (json.containsKey("hdrKneeMode")) {
            Integer v = asInt(json.get("hdrKneeMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrKneeMode\"}", null); return; }
            next.hdrKneeMode = ConfigStore.clamp(v, ConfigStore.KNEE_MODE_ADAPTIVE, ConfigStore.KNEE_MODE_MANUAL_INPUT);
            settingsChanged = true;
        }
        if (json.containsKey("hdrManualKneeInputPct")) {
            Integer v = asInt(json.get("hdrManualKneeInputPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrManualKneeInputPct\"}", null); return; }
            next.hdrManualKneeInputPct = ConfigStore.clampManualKnee(v);
            settingsChanged = true;
        }
        if (json.containsKey("hdrLowEndLutLiftPct")) {
            Integer v = asInt(json.get("hdrLowEndLutLiftPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hdrLowEndLutLiftPct\"}", null); return; }
            next.hdrLowEndLutLiftPct = ConfigStore.clamp(v, ConfigStore.LOW_END_LUT_MIN, ConfigStore.LOW_END_LUT_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("laserCurveMode")) {
            Integer v = asInt(json.get("laserCurveMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid laserCurveMode\"}", null); return; }
            next.laserCurveMode = ConfigStore.clamp(v, ConfigStore.LASER_CURVE_LINEAR, ConfigStore.LASER_CURVE_DEEP_DIODE);
            settingsChanged = true;
        }
        if (json.containsKey("measuredPeakNits")) {
            Integer v = asInt(json.get("measuredPeakNits"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid measuredPeakNits\"}", null); return; }
            next.measuredPeakNits = ConfigStore.clamp(v, ConfigStore.PEAK_NITS_MIN, ConfigStore.PEAK_NITS_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("rgbTrimMode")) {
            Integer v = asInt(json.get("rgbTrimMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid rgbTrimMode\"}", null); return; }
            next.rgbTrimMode = ConfigStore.clamp(v, ConfigStore.TRIM_MODE_UNIFORM, ConfigStore.TRIM_MODE_SHADOW_BIAS);
            settingsChanged = true;
        }
        if (json.containsKey("lowLaserRedTrimPct")) {
            Integer v = asInt(json.get("lowLaserRedTrimPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid lowLaserRedTrimPct\"}", null); return; }
            next.lowLaserRedTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("lowLaserGreenTrimPct")) {
            Integer v = asInt(json.get("lowLaserGreenTrimPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid lowLaserGreenTrimPct\"}", null); return; }
            next.lowLaserGreenTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("lowLaserBlueTrimPct")) {
            Integer v = asInt(json.get("lowLaserBlueTrimPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid lowLaserBlueTrimPct\"}", null); return; }
            next.lowLaserBlueTrimPct = ConfigStore.clamp(v, ConfigStore.RGB_TRIM_MIN, ConfigStore.RGB_TRIM_MAX);
            settingsChanged = true;
        }
        if (json.containsKey("fftbEnabled")) {
            Boolean v = asBool(json.get("fftbEnabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid fftbEnabled\"}", null); return; }
            next.fftbEnabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("fftbSensitivity")) {
            Integer v = asInt(json.get("fftbSensitivity"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid fftbSensitivity\"}", null); return; }
            next.fftbSensitivity = ConfigStore.clamp(v, ConfigStore.FFTB_STRICT, ConfigStore.FFTB_AGGRESSIVE);
            settingsChanged = true;
        }
        if (json.containsKey("fftbFadeMode")) {
            Integer v = asInt(json.get("fftbFadeMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid fftbFadeMode\"}", null); return; }
            next.fftbFadeMode = ConfigStore.clamp(v, ConfigStore.FFTB_FADE_INSTANT, ConfigStore.FFTB_FADE_SLOW);
            settingsChanged = true;
        }
        if (json.containsKey("subtitleMaskPct")) {
            Integer v = asInt(json.get("subtitleMaskPct"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid subtitleMaskPct\"}", null); return; }
            next.subtitleMaskPct = ConfigStore.clamp(v, 0, 25);
            settingsChanged = true;
        }
        if (json.containsKey("hudEnabled")) {
            Boolean v = asBool(json.get("hudEnabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid hudEnabled\"}", null); return; }
            next.hudEnabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("blockNativeDble")) {
            Boolean v = asBool(json.get("blockNativeDble"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid blockNativeDble\"}", null); return; }
            next.blockNativeDble = v;
            settingsChanged = true;
        }
        if (json.containsKey("transitionSpeed")) {
            Integer v = asInt(json.get("transitionSpeed"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid transitionSpeed\"}", null); return; }
            next.transitionSpeed = ConfigStore.clamp(v, ConfigStore.TRANSITION_LOW, ConfigStore.TRANSITION_HIGH);
            settingsChanged = true;
        }
        if (json.containsKey("opticalScatterGuardEnabled")) {
            Boolean v = asBool(json.get("opticalScatterGuardEnabled"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid opticalScatterGuardEnabled\"}", null); return; }
            next.opticalScatterGuardEnabled = v;
            settingsChanged = true;
        }
        if (json.containsKey("irisMode")) {
            Integer v = asInt(json.get("irisMode"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid irisMode\"}", null); return; }
            next.applyIrisPreset(v);
            settingsChanged = true;
        }
        if (json.containsKey("nativeContrastRatio")) {
            Integer v = asInt(json.get("nativeContrastRatio"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid nativeContrastRatio\"}", null); return; }
            next.nativeContrastRatio = ConfigStore.clamp(v, ConfigStore.NATIVE_CR_MIN, ConfigStore.NATIVE_CR_MAX);
            next.ansiContrastRatio = ConfigStore.clamp(next.ansiContrastRatio, ConfigStore.ANSI_CR_MIN,
                    Math.min(ConfigStore.ANSI_CR_MAX, next.nativeContrastRatio - 100));
            settingsChanged = true;
        }
        if (json.containsKey("ansiContrastRatio")) {
            Integer v = asInt(json.get("ansiContrastRatio"));
            if (v == null) { sendJson(out, 400, "{\"error\":\"Invalid ansiContrastRatio\"}", null); return; }
            next.ansiContrastRatio = ConfigStore.clamp(v, ConfigStore.ANSI_CR_MIN,
                    Math.min(ConfigStore.ANSI_CR_MAX, next.nativeContrastRatio - 100));
            settingsChanged = true;
        }

        if (settingsChanged) {
            backend.updateSettings(next);
        }
        sendJson(out, 200, buildStatusJson(backend.getSettings(), backend.getTelemetry(),
                backend.isBypassActive()), null);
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
            case 400: reason = "Bad Request"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 413: reason = "Payload Too Large"; break;
            case 429: reason = "Too Many Requests"; break;
            default: reason = "Internal Server Error"; break;
        }
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        hdr.append("X-Content-Type-Options: nosniff\r\n");
        hdr.append("X-Frame-Options: DENY\r\n");
        hdr.append("Referrer-Policy: no-referrer\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        if (setCookie != null && !setCookie.isEmpty()) {
            hdr.append("Set-Cookie: ").append(setCookie).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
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
        sb.append(",\"pictureMode\":").append(t.pictureMode);
        sb.append(",\"hdrDyTone\":").append(t.hdrDyTone);
        sb.append(",\"nativeDble\":").append(t.nativeDbleType);
        sb.append(",\"dbleSuppressed\":").append(t.dbleSuppressCount);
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
        sb.append("{\"version\":\"1.5.2\",\"bypass\":").append(bypassActive).append(",\"settings\":{");
        sb.append("\"enabled\":").append(s.enabled);
        sb.append(",\"bypass\":").append(bypassActive);
        sb.append(",\"sdrDimmingFloor\":").append(s.sdrDimmingFloor);
        sb.append(",\"sdrDimmingStrength\":").append(s.sdrDimmingStrength);
        sb.append(",\"sdrMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.sdrMaxLinearGain));
        sb.append(",\"sdrLutCompensationEnabled\":").append(s.sdrLutCompensationEnabled);
        sb.append(",\"sdrHighlightKneePct\":").append(s.sdrHighlightKneePct);
        sb.append(",\"sdrKneeMode\":").append(s.sdrKneeMode);
        sb.append(",\"sdrManualKneeInputPct\":").append(s.sdrManualKneeInputPct);
        sb.append(",\"sdrLowEndLutLiftPct\":").append(s.sdrLowEndLutLiftPct);
        sb.append(",\"sdrLutMode\":").append(s.sdrLutMode);
        sb.append(",\"hdrDimmingFloor\":").append(s.hdrDimmingFloor);
        sb.append(",\"hdrDimmingStrength\":").append(s.hdrDimmingStrength);
        sb.append(",\"hdrMaxLinearGain\":").append(String.format(Locale.US, "%.2f", s.hdrMaxLinearGain));
        sb.append(",\"hdrLutCompensationEnabled\":").append(s.hdrLutCompensationEnabled);
        sb.append(",\"hdrHighlightKneePct\":").append(s.hdrHighlightKneePct);
        sb.append(",\"hdrKneeMode\":").append(s.hdrKneeMode);
        sb.append(",\"hdrManualKneeInputPct\":").append(s.hdrManualKneeInputPct);
        sb.append(",\"hdrLowEndLutLiftPct\":").append(s.hdrLowEndLutLiftPct);
        sb.append(",\"measuredPeakNits\":").append(s.measuredPeakNits);
        sb.append(",\"laserCurveMode\":").append(s.laserCurveMode);
        sb.append(",\"transitionSpeed\":").append(s.transitionSpeed);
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
        sb.append(",\"nativeContrastRatio\":").append(s.nativeContrastRatio);
        sb.append(",\"ansiContrastRatio\":").append(s.ansiContrastRatio);
        sb.append(",\"webUiEnabled\":").append(s.webUiEnabled);
        sb.append(",\"webUiPort\":").append(s.webUiPort);
        sb.append("},\"telemetry\":{");
        appendTelemetryFields(sb, t);
        sb.append("}}");
        return sb.toString();
    }

    private static String jsonEscape(String s) {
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

    private static Integer asInt(Object o) {
        if (o instanceof Long) {
            long l = (Long) o;
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
        }
        return null;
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

    private static final String HTML_PAGE =
            "<!doctype html>\n"
            + "<html lang=\"en\">\n"
            + "<head>\n"
            + "<meta charset=\"utf-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">\n"
            + "<title>XGIMI Titan Noir Dynamic Engine &amp; Live Histogram</title>\n"
            + "<style>\n"
            + ":root{--bg:#080B10;--card:#111722;--border:#212C3D;--acc:#25D3B6;--cyan:#38BDF8;--amber:#FBBF24;--violet:#A78BFA;--text:#E6EDF5;--muted:#8899AB;--bad:#F87171;}\n"
            + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}\n"
            + "body{margin:0;background:var(--bg);color:var(--text);font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;padding:12px;}\n"
            + ".wrap{max-width:740px;margin:0 auto;}\n"
            + ".hdr{display:flex;align-items:center;justify-content:space-between;margin-bottom:10px;gap:8px;}\n"
            + ".title{font-size:18px;font-weight:700;color:var(--acc);}\n"
            + ".sub{font-size:12px;color:var(--muted);}\n"
            + ".card{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:12px;margin-bottom:12px;}\n"
            + ".label{font-size:11px;font-weight:700;letter-spacing:.7px;color:var(--muted);text-transform:uppercase;margin-bottom:7px;}\n"
            + ".row{display:flex;flex-wrap:wrap;gap:6px;margin-bottom:6px;}\n"
            + "button{appearance:none;border:1px solid var(--border);background:#182130;color:var(--text);border-radius:9px;padding:9px 10px;font-size:13px;font-weight:600;cursor:pointer;flex:1 1 auto;min-width:60px;}\n"
            + "button:active{transform:scale(.97);}\n"
            + "button.on{background:#113530;border-color:var(--acc);color:var(--acc);}\n"
            + "button.warn{background:#2E2411;border-color:var(--amber);color:var(--amber);}\n"
            + "button.danger{background:#32171D;border-color:#7A2B37;color:#FF8C96;}\n"
            + "button.primary{background:var(--acc);border-color:var(--acc);color:#061815;font-weight:700;}\n"
            + ".pin-box{width:100%;font-size:28px;letter-spacing:10px;text-align:center;padding:12px;border-radius:10px;border:1px solid var(--border);background:#0A0E14;color:var(--text);margin-bottom:12px;}\n"
            + "canvas{width:100%;height:auto;display:block;border-radius:10px;border:1px solid #1E293B;background:#05080D;}\n"
            + ".vid-bar{display:flex;align-items:center;gap:8px;margin-top:8px;flex-wrap:wrap;}\n"
            + ".vid-bar input[type=range],.sld-row input[type=range]{flex:1 1 160px;accent-color:var(--acc);cursor:pointer;}\n"
            + ".sld-row{display:flex;align-items:center;gap:10px;margin:6px 0 8px;}\n"
            + ".sld-val{min-width:48px;text-align:right;font-weight:700;font-variant-numeric:tabular-nums;color:var(--cyan);}\n"
            + ".pill-grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-top:8px;}\n"
            + "@media(max-width:520px){.pill-grid{grid-template-columns:1fr;}}\n"
            + ".stat{background:#0B1018;border:1px solid var(--border);border-radius:10px;padding:8px 10px;}\n"
            + ".stat .k{font-size:10px;color:var(--muted);text-transform:uppercase;}\n"
            + ".stat .v{font-size:14px;font-weight:700;margin-top:2px;font-variant-numeric:tabular-nums;}\n"
            + ".msg{font-size:13px;color:var(--bad);min-height:18px;margin-top:6px;text-align:center;}\n"
            + ".hidden{display:none!important;}\n"
            + "</style>\n"
            + "</head>\n"
            + "<body>\n"
            + "<div class=\"wrap\">\n"
            + "  <div class=\"hdr\">\n"
            + "    <div><div class=\"title\">XGIMI Titan Noir Dynamic Engine</div><div class=\"sub\">Live Histogram, EOTF/Gamma &amp; HDR10/SDR Remote &bull; v1.5.2</div></div>\n"
            + "    <button id=\"btnLogout\" class=\"hidden\" style=\"flex:0 0 auto;padding:7px 12px;font-size:12px;\">Lock</button>\n"
            + "  </div>\n"
            + "  <div id=\"loginView\" class=\"card\">\n"
            + "    <div class=\"label\">Projector PIN Required</div>\n"
            + "    <p style=\"font-size:13px;color:var(--muted);margin:0 0 12px;\">Enter the 6-digit PIN shown on the XGIMI Dynamic Engine TV screen.</p>\n"
            + "    <input id=\"pinInput\" class=\"pin-box\" type=\"password\" inputmode=\"numeric\" pattern=\"[0-9]*\" maxlength=\"6\" placeholder=\"&bull;&bull;&bull;&bull;&bull;&bull;\" autocomplete=\"one-time-code\">\n"
            + "    <button id=\"btnLogin\" class=\"primary\" style=\"width:100%;\">Unlock Remote &amp; Live Histogram</button>\n"
            + "    <div id=\"loginMsg\" class=\"msg\"></div>\n"
            + "  </div>\n"
            + "  <div id=\"appView\" class=\"hidden\">\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"hdr\" style=\"margin-bottom:6px;flex-wrap:wrap;\">\n"
            + "        <span id=\"scopeTitle\" class=\"label\" style=\"margin:0;\">Live Histogram &amp; Active LUT (Teal=Luma &bull; Amber=PeakRGB &bull; Cyan=LUT)</span>\n"
            + "        <div style=\"display:flex;align-items:center;gap:6px;\">\n"
            + "          <span id=\"bSignal\" class=\"sub\">--</span>\n"
            + "          <button id=\"sm_hist\" class=\"on\" onclick=\"setScopeMode('hist')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Histogram</button>\n"
            + "          <button id=\"sm_wave\" onclick=\"setScopeMode('wave')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Waveform</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "      <canvas id=\"histCanvas\" width=\"640\" height=\"360\"></canvas>\n"
            + "      <div class=\"vid-bar\">\n"
            + "        <button id=\"btnPause\" style=\"flex:0 0 auto;\">Pause</button>\n"
            + "        <input id=\"scrub\" type=\"range\" min=\"0\" max=\"0\" value=\"0\">\n"
            + "        <span id=\"scrubInfo\" class=\"sub\" style=\"min-width:74px;text-align:right;\">LIVE</span>\n"
            + "        <button id=\"btnRec\" style=\"flex:0 0 auto;\">Record WebM</button>\n"
            + "      </div>\n"
            + "      <div class=\"pill-grid\">\n"
            + "        <div class=\"stat\"><div class=\"k\">Laser Output</div><div id=\"vLaser\" class=\"v\" style=\"color:var(--acc);\">--</div></div>\n"
            + "        <div class=\"stat\"><div class=\"k\">256-pt LUT &amp; Toe Lift</div><div id=\"vLut\" class=\"v\" style=\"color:var(--cyan);\">--</div></div>\n"
            + "        <div class=\"stat\"><div class=\"k\">FFTB / Bypass / Trim</div><div id=\"vFftb\" class=\"v\" style=\"color:var(--amber);\">--</div></div>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\">Quick Master Controls</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button id=\"btnMaster\" data-k=\"enabled\">Engine: OFF</button>\n"
            + "        <button id=\"btnBypass\" data-k=\"bypass\">A/B Bypass: OFF</button>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\">Mode &amp; Settings Tabs (HDR10 &bull; SDR &bull; Global)</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button id=\"tabHdr\" onclick=\"selectTab('hdr',false)\">HDR10</button>\n"
            + "        <button id=\"tabSdr\" onclick=\"selectTab('sdr',false)\">SDR</button>\n"
            + "        <button id=\"tabGlobal\" onclick=\"selectTab('global',false)\">Global</button>\n"
            + "        <button id=\"btnFollowTv\" onclick=\"enableFollowTv()\" style=\"flex:0.7;\">Auto-Follow</button>\n"
            + "      </div>\n"
            + "      <div id=\"tabNotice\" class=\"sub hidden\" style=\"color:var(--amber);margin-top:4px;\"></div>\n"
            + "    </div>\n"
            + "    <div id=\"profilePane\">\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"hdr\" style=\"margin-bottom:6px;\">\n"
            + "        <span class=\"label\" style=\"margin:0;\"><span id=\"profTag1\">SDR</span> Dynamic EOTF / Gamma &amp; Curve Shaping</span>\n"
            + "        <div id=\"eotfModeBar\" style=\"display:flex;gap:4px;\">\n"
            + "          <button id=\"em_eotf\" class=\"on\" onclick=\"setEotfMode('eotf')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">EOTF/Gamma</button>\n"
            + "          <button id=\"em_toe\" onclick=\"setEotfMode('toe')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">0-20% Toe</button>\n"
            + "          <button id=\"em_gamma\" onclick=\"setEotfMode('gamma')\" style=\"padding:4px 8px;font-size:11px;min-width:0;\">Eff Gamma</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "      <canvas id=\"eotfCanvas\" width=\"640\" height=\"270\" style=\"margin-bottom:8px;\"></canvas>\n"
            + "      <div class=\"label\" style=\"margin-bottom:4px;\">Shadow Toe (Low-End LUT Brightness, tap value to reset)</div>\n"
            + "      <div class=\"sld-row\">\n"
            + "        <span class=\"sub\">-20</span>\n"
            + "        <input id=\"lowEndSlider\" type=\"range\" min=\"-20\" max=\"20\" step=\"1\" value=\"0\">\n"
            + "        <span class=\"sub\">+20</span>\n"
            + "        <span id=\"lblLowEnd\" class=\"sld-val\" style=\"cursor:pointer;\" onclick=\"setLowEnd(0)\" title=\"Tap to reset to 0\">0</span>\n"
            + "      </div>\n"
            + "      <div class=\"sub\">Shapes 1%&ndash;15% shadow toe while pinning black code 0 at 0 and leaving midtones/highlights untouched.</div>\n"
            + "      <div id=\"kneeBlock\" style=\"border-top:1px solid var(--border);margin-top:10px;padding-top:10px;\">\n"
            + "        <div class=\"label\" style=\"margin-bottom:6px;\"><span id=\"profTag5\">SDR</span> Highlight Knee (tap value to reset)</div>\n"
            + "        <div class=\"row\" style=\"margin-bottom:8px;\">\n"
            + "          <button data-pset=\"KneeMode\" data-val=\"0\">Adaptive (Headroom)</button>\n"
            + "          <button data-pset=\"KneeMode\" data-val=\"1\">Manual (Input %)</button>\n"
            + "        </div>\n"
            + "        <div class=\"sld-row\">\n"
            + "          <span id=\"lblKneeMin\" class=\"sub\">55%</span>\n"
            + "          <input id=\"kneeSlider\" type=\"range\" min=\"55\" max=\"90\" step=\"1\" value=\"75\">\n"
            + "          <span id=\"lblKneeMax\" class=\"sub\">90%</span>\n"
            + "          <span id=\"lblKnee\" class=\"sld-val\" style=\"color:var(--amber);cursor:pointer;\" onclick=\"resetKnee()\" title=\"Tap to reset\">75%</span>\n"
            + "        </div>\n"
            + "        <div id=\"lblKneeInfo\" class=\"sub\">Adaptive headroom &mdash; auto-scales with laser dimming.</div>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\"><span id=\"profTag2\">SDR</span> Laser Dimming Strength</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-pset=\"DimmingStrength\" data-val=\"0\">Subtle (4x)</button>\n"
            + "        <button data-pset=\"DimmingStrength\" data-val=\"1\">Cinema (6x)</button>\n"
            + "        <button data-pset=\"DimmingStrength\" data-val=\"2\">Deep (8x)</button>\n"
            + "      </div>\n"
            + "      <div class=\"label\" style=\"margin-top:8px;\"><span id=\"profTag3\">SDR</span> Dimming Floor (3..300 / 1000)</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"3\">3</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"15\">15</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"25\">25</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"45\">45</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"75\">75</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"120\">120</button>\n"
            + "        <button data-pset=\"DimmingFloor\" data-val=\"200\">200</button>\n"
            + "      </div>\n"
            + "      <div id=\"hdrPeakBlock\" class=\"hidden\">\n"
            + "        <div class=\"label\" style=\"margin-top:8px;\">HDR10 Measured Peak Nits (ST.2084 PQ Reference)</div>\n"
            + "        <div class=\"row\">\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"100\">100</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"140\">140</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"170\">170</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"200\">200</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"250\">250</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"300\">300</button>\n"
            + "          <button data-set=\"measuredPeakNits\" data-val=\"400\">400</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\"><span id=\"profTag4\">SDR</span> 256-Point Gamma LUT Compensation</div>\n"
            + "      <div class=\"row\" style=\"margin-bottom:8px;\">\n"
            + "        <button id=\"btnLut\" onclick=\"toggleProfLut()\">LUT Comp: ON</button>\n"
            + "      </div>\n"
            + "      <div id=\"sdrCurveBlock\">\n"
            + "        <div class=\"label\">SDR Curve Strategy</div>\n"
            + "        <div class=\"row\" style=\"margin-bottom:4px;\">\n"
            + "          <button data-set=\"sdrLutMode\" data-val=\"0\">Gain + Knee</button>\n"
            + "          <button data-set=\"sdrLutMode\" data-val=\"1\">Dynamic Gamma</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    </div>\n"
            + "    <div id=\"globalPane\" class=\"hidden\">\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\">Transitions &amp; Laser Response</div>\n"
            + "      <div class=\"label\" style=\"margin-top:4px;\">Transition Speed (Anti-Flicker / Pumping)</div>\n"
            + "      <div class=\"row\" style=\"margin-bottom:6px;\">\n"
            + "        <button data-set=\"transitionSpeed\" data-val=\"0\">Low (Smooth)</button>\n"
            + "        <button data-set=\"transitionSpeed\" data-val=\"1\">Medium</button>\n"
            + "        <button data-set=\"transitionSpeed\" data-val=\"2\">High (Fast)</button>\n"
            + "      </div>\n"
            + "      <div class=\"sub\" style=\"margin-bottom:10px;\">Balances invisible dimming against fast cut response across bright&harr;dark transitions with bounded per-tick slew caps and reversal hold.</div>\n"
            + "      <div class=\"label\">Laser Diode Curve Compensation</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-set=\"laserCurveMode\" data-val=\"0\">Linear</button>\n"
            + "        <button data-set=\"laserCurveMode\" data-val=\"1\">Diode Soft</button>\n"
            + "        <button data-set=\"laserCurveMode\" data-val=\"2\">Diode Deep</button>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\">Fade-To-Black (FFTB) &amp; Subtitle Mask</div>\n"
            + "      <div class=\"row\" style=\"margin-bottom:8px;\">\n"
            + "        <button id=\"btnFftb\" data-k=\"fftbEnabled\">FFTB: ON</button>\n"
            + "      </div>\n"
            + "      <div class=\"label\">FFTB Sensitivity</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-set=\"fftbSensitivity\" data-val=\"0\">Strict</button>\n"
            + "        <button data-set=\"fftbSensitivity\" data-val=\"1\">Balanced</button>\n"
            + "        <button data-set=\"fftbSensitivity\" data-val=\"2\">VideoBlack</button>\n"
            + "        <button data-set=\"fftbSensitivity\" data-val=\"3\">Aggressive</button>\n"
            + "      </div>\n"
            + "      <div class=\"label\" style=\"margin-top:8px;\">FFTB Fade-to-Black Time</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-set=\"fftbFadeMode\" data-val=\"0\">Instant (0s)</button>\n"
            + "        <button data-set=\"fftbFadeMode\" data-val=\"1\">Fast (0.5s)</button>\n"
            + "        <button data-set=\"fftbFadeMode\" data-val=\"2\">Cinema (1.0s)</button>\n"
            + "        <button data-set=\"fftbFadeMode\" data-val=\"3\">Slow (2.0s)</button>\n"
            + "      </div>\n"
            + "      <div class=\"label\" style=\"margin-top:8px;\">Subtitle Mask</div>\n"
            + "      <div class=\"row\">\n"
            + "        <button data-set=\"subtitleMaskPct\" data-val=\"0\">0%</button>\n"
            + "        <button data-set=\"subtitleMaskPct\" data-val=\"8\">8%</button>\n"
            + "        <button data-set=\"subtitleMaskPct\" data-val=\"14\">14%</button>\n"
            + "        <button data-set=\"subtitleMaskPct\" data-val=\"20\">20%</button>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"label\">Low-Laser RGB Tint Trim (&lt; 250 / 1000)</div>\n"
            + "      <div class=\"row\" style=\"margin-bottom:8px;\">\n"
            + "        <button data-set=\"rgbTrimMode\" data-val=\"0\">Uniform</button>\n"
            + "        <button data-set=\"rgbTrimMode\" data-val=\"1\">Shadow-Bias</button>\n"
            + "        <button onclick=\"resetRgbTrim()\">Reset R/G/B (0)</button>\n"
            + "      </div>\n"
            + "      <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#F87171;\">Red</span><input id=\"sldR\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblR\" class=\"sld-val\" style=\"color:#F87171;\">0%</span></div>\n"
            + "      <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#4ADE80;\">Green</span><input id=\"sldG\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblG\" class=\"sld-val\" style=\"color:#4ADE80;\">0%</span></div>\n"
            + "      <div class=\"sld-row\"><span class=\"sub\" style=\"min-width:44px;color:#60A5FA;\">Blue</span><input id=\"sldB\" type=\"range\" min=\"-10\" max=\"10\" step=\"2\" value=\"0\"><span id=\"lblB\" class=\"sld-val\" style=\"color:#60A5FA;\">0%</span></div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"hdr\" style=\"margin-bottom:6px;\">\n"
            + "        <span class=\"label\" style=\"margin:0;\">Optional ANSI Optical Scatter Guard &amp; Iris Profile</span>\n"
            + "        <span id=\"lblScatterLive\" class=\"sub\">--</span>\n"
            + "      </div>\n"
            + "      <div class=\"row\" style=\"margin-bottom:6px;\">\n"
            + "        <button id=\"btnScatterGuard\" data-k=\"opticalScatterGuardEnabled\">ANSI Scatter Guard: OFF</button>\n"
            + "      </div>\n"
            + "      <div id=\"scatterOpts\" class=\"hidden\">\n"
            + "        <div class=\"sub\" style=\"margin-bottom:6px;\">Stops dimming once black leakage drops below intra-frame ANSI glare; Dynamic Iris coordinates floor (&ge;4.5%) &amp; gain (&le;4.5x).</div>\n"
            + "        <div class=\"row\" style=\"margin-bottom:6px;\">\n"
            + "          <button data-set=\"irisMode\" data-val=\"0\">f/2.0</button>\n"
            + "          <button data-set=\"irisMode\" data-val=\"1\">f/3.0</button>\n"
            + "          <button data-set=\"irisMode\" data-val=\"2\">f/4.0</button>\n"
            + "          <button data-set=\"irisMode\" data-val=\"3\">f/5.5</button>\n"
            + "          <button data-set=\"irisMode\" data-val=\"4\">f/7.0</button>\n"
            + "          <button data-set=\"irisMode\" data-val=\"5\">Dynamic Iris</button>\n"
            + "        </div>\n"
            + "        <div class=\"label\">Native On/Off Contrast (:1)</div>\n"
            + "        <div class=\"row\" style=\"margin-bottom:6px;\">\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"2200\">2200</button>\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"3000\">3000</button>\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"4000\">4000</button>\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"5000\">5000</button>\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"6000\">6000</button>\n"
            + "          <button data-set=\"nativeContrastRatio\" data-val=\"8000\">8000</button>\n"
            + "        </div>\n"
            + "        <div class=\"label\">ANSI Contrast (:1)</div>\n"
            + "        <div class=\"row\">\n"
            + "          <button data-set=\"ansiContrastRatio\" data-val=\"500\">500</button>\n"
            + "          <button data-set=\"ansiContrastRatio\" data-val=\"650\">650</button>\n"
            + "          <button data-set=\"ansiContrastRatio\" data-val=\"750\">750</button>\n"
            + "          <button data-set=\"ansiContrastRatio\" data-val=\"900\">900</button>\n"
            + "          <button data-set=\"ansiContrastRatio\" data-val=\"1100\">1100</button>\n"
            + "        </div>\n"
            + "      </div>\n"
            + "    </div>\n"
            + "    <div class=\"card\">\n"
            + "      <div class=\"hdr\" style=\"margin-bottom:6px;\">\n"
            + "        <span class=\"label\" style=\"margin:0;\">Display Overlay &amp; Native DBLE Guard</span>\n"
            + "        <span id=\"lblDbleLive\" class=\"sub\">DBLE --</span>\n"
            + "      </div>\n"
            + "      <div class=\"row\">\n"
            + "        <button id=\"btnHud\" data-k=\"hudEnabled\">TV HUD: ON</button>\n"
            + "        <button id=\"btnBlockDble\" data-k=\"blockNativeDble\">Block Native DBLE: ON</button>\n"
            + "      </div>\n"
            + "      <div class=\"sub\" style=\"margin-top:4px;\">Automatically suppresses native projector DBLE (zero toast) if firmware re-enables it across picture modes or HDMI inputs.</div>\n"
            + "    </div>\n"
            + "    </div>\n"
            + "    <div id=\"appMsg\" class=\"msg\"></div>\n"
            + "  </div>\n"
            + "</div>\n"
            + "<script>\n"
            + "let cfgState=null,frames=[],paused=false,scrubIdx=-1,telTimer=null,cfgTimer=null,recorder=null,recChunks=[];\n"
            + "let animLuma=new Array(64).fill(0),animPeak=new Array(64).fill(0),lastTel=null,lowEndDragging=false,lowEndTimer=null,kneeDragging=false,kneeTimer=null;\n"
            + "let editProf='sdr',activeTab='sdr',followTv=true,eotfMode='eotf',scopeMode='hist';\n"
            + "const $=id=>document.getElementById(id);\n"
            + "function fmtSigned(v){v=Number(v)||0;return v>0?('+'+v):String(v);}\n"
            + "function setEotfMode(m){eotfMode=m;['eotf','toe','gamma'].forEach(k=>{const b=$('em_'+k);if(b)b.className=(k===m?'on':'');});}\n"
            + "function setScopeMode(m){scopeMode=m;$('sm_hist').className=(m==='hist'?'on':'');$('sm_wave').className=(m==='wave'?'on':'');$('scopeTitle').textContent=(m==='wave')?'Live Luma Waveform (Teal=Density • Amber=PeakRGB • Dash=Knee/APL)':'Live Histogram & Active LUT (Teal=Luma • Amber=PeakRGB • Cyan=LUT)';}\n"
            + "function pKey(suffix){return (editProf==='hdr'?'hdr':'sdr')+suffix;}\n"
            + "function selectTab(p,fromFollow){\n"
            + "  if(p==='global'){activeTab='global';followTv=false;}\n"
            + "  else if(p==='hdr'||p==='sdr'){activeTab=p;editProf=p;followTv=!!fromFollow;}\n"
            + "  if(cfgState)renderCfg(cfgState);\n"
            + "}\n"
            + "function enableFollowTv(){\n"
            + "  followTv=true;\n"
            + "  const liveHdr=!!((lastTel&&lastTel.hdr)||(cfgState&&cfgState.telemetry&&cfgState.telemetry.hdr));\n"
            + "  editProf=liveHdr?'hdr':'sdr';\n"
            + "  activeTab=editProf;\n"
            + "  if(cfgState)renderCfg(cfgState);\n"
            + "}\n"
            + "function showAuth(ok){\n"
            + "  $('loginView').classList.toggle('hidden',ok);\n"
            + "  $('appView').classList.toggle('hidden',!ok);\n"
            + "  $('btnLogout').classList.toggle('hidden',!ok);\n"
            + "  if(ok){pollTel();pollCfg();requestAnimationFrame(drawLoop);}else{clearTimeout(telTimer);clearTimeout(cfgTimer);}\n"
            + "}\n"
            + "async function req(url,opts){\n"
            + "  const r=await fetch(url,Object.assign({credentials:'same-origin'},opts||{}));\n"
            + "  if(r.status===401&&url!=='/api/login'){showAuth(false);throw new Error('Unauthorized');}\n"
            + "  const d=await r.json().catch(()=>({}));\n"
            + "  if(!r.ok)throw new Error(d.error||('HTTP '+r.status));\n"
            + "  return d;\n"
            + "}\n"
            + "function renderCfg(d){\n"
            + "  cfgState=d;const s=d.settings||{},t=d.telemetry||{},bypass=!!d.bypass;\n"
            + "  const liveHdr=!!((lastTel&&lastTel.hdr)||t.hdr);\n"
            + "  if(followTv){editProf=liveHdr?'hdr':'sdr';activeTab=editProf;}\n"
            + "  const isGlobal=(activeTab==='global');\n"
            + "  const pfx=editProf==='hdr'?'HDR10':'SDR';\n"
            + "  for(let i=1;i<=5;i++)$('profTag'+i).textContent=pfx;\n"
            + "  $('tabHdr').textContent='HDR10'+(liveHdr?' [ACTIVE]':'');$('tabHdr').className=(!isGlobal&&editProf==='hdr')?'on':'';\n"
            + "  $('tabSdr').textContent='SDR'+(!liveHdr?' [ACTIVE]':'');$('tabSdr').className=(!isGlobal&&editProf==='sdr')?'on':'';\n"
            + "  $('tabGlobal').className=isGlobal?'on':'';\n"
            + "  $('btnFollowTv').className=followTv?'on':'';\n"
            + "  $('profilePane').classList.toggle('hidden',isGlobal);\n"
            + "  $('globalPane').classList.toggle('hidden',!isGlobal);\n"
            + "  const diff=!isGlobal&&((editProf==='hdr')!==liveHdr);\n"
            + "  $('tabNotice').classList.toggle('hidden',!isGlobal&&!diff);\n"
            + "  if(isGlobal){$('tabNotice').style.color='var(--cyan)';$('tabNotice').textContent='Global settings apply to both HDR10 and SDR profiles.';}\n"
            + "  else if(diff){$('tabNotice').style.color='var(--amber)';$('tabNotice').textContent='Editing '+pfx+' profile while projector is currently outputting '+(liveHdr?'HDR10':'SDR')+'.';}\n"
            + "  $('hdrPeakBlock').classList.toggle('hidden',editProf!=='hdr');\n"
            + "  $('sdrCurveBlock').classList.toggle('hidden',editProf!=='sdr');\n"
            + "  $('eotfModeBar').classList.toggle('hidden',editProf==='hdr');\n"
            + "  if(editProf==='hdr'&&eotfMode!=='eotf'){setEotfMode('eotf');}\n"
            + "  $('kneeBlock').classList.toggle('hidden',editProf==='sdr'&&Number(s.sdrLutMode||0)===1);\n"
            + "  $('btnMaster').textContent='Engine: '+(s.enabled?'ON':'OFF');$('btnMaster').className=s.enabled?'on':'danger';\n"
            + "  $('btnBypass').textContent='A/B Bypass: '+(bypass?'BYPASSED':'OFF (ACTIVE)');$('btnBypass').className=bypass?'warn':'';\n"
            + "  $('btnHud').textContent='TV Top HUD: '+(s.hudEnabled?'ON':'OFF');$('btnHud').className=s.hudEnabled?'on':'';\n"
            + "  $('btnBlockDble').textContent='Block Native DBLE: '+(s.blockNativeDble?'ON':'OFF');$('btnBlockDble').className=s.blockNativeDble?'on':'';\n"
            + "  $('btnScatterGuard').textContent='ANSI Scatter Guard: '+(s.opticalScatterGuardEnabled?'ON':'OFF');$('btnScatterGuard').className=s.opticalScatterGuardEnabled?'on':'';\n"
            + "  $('scatterOpts').classList.toggle('hidden',!s.opticalScatterGuardEnabled);\n"
            + "  const lutOn=!!s[pKey('LutCompensationEnabled')];\n"
            + "  $('btnLut').textContent=pfx+' LUT Comp: '+(lutOn?'ON':'OFF');$('btnLut').className=lutOn?'on':'';\n"
            + "  $('btnFftb').textContent='FFTB: '+(s.fftbEnabled?'ON':'OFF');$('btnFftb').className=s.fftbEnabled?'on':'';\n"
            + "  const le=s[pKey('LowEndLutLiftPct')]||0;\n"
            + "  if(!lowEndDragging){$('lowEndSlider').value=le;$('lblLowEnd').textContent=fmtSigned(le);}\n"
            + "  const kMode=Number(s[pKey('KneeMode')]||0);\n"
            + "  $('lblKneeMin').textContent=kMode===1?'25%':'55%';\n"
            + "  $('lblKneeMax').textContent=kMode===1?'85%':'90%';\n"
            + "  const sl=$('kneeSlider');\n"
            + "  sl.min=kMode===1?'25':'55';sl.max=kMode===1?'85':'90';\n"
            + "  const kn=s[pKey(kMode===1?'ManualKneeInputPct':'HighlightKneePct')]||(kMode===1?50:75);\n"
            + "  if(!kneeDragging){sl.value=kn;$('lblKnee').textContent=kn+'%';}\n"
            + "  $('sldR').value=s.lowLaserRedTrimPct||0;$('lblR').textContent=fmtSigned(s.lowLaserRedTrimPct||0)+'%';\n"
            + "  $('sldG').value=s.lowLaserGreenTrimPct||0;$('lblG').textContent=fmtSigned(s.lowLaserGreenTrimPct||0)+'%';\n"
            + "  $('sldB').value=s.lowLaserBlueTrimPct||0;$('lblB').textContent=fmtSigned(s.lowLaserBlueTrimPct||0)+'%';\n"
            + "  document.querySelectorAll('button[data-pset]').forEach(b=>{\n"
            + "    const k=pKey(b.getAttribute('data-pset')),v=Number(b.getAttribute('data-val'));\n"
            + "    b.classList.toggle('on',s[k]===v);\n"
            + "  });\n"
            + "  document.querySelectorAll('button[data-set]').forEach(b=>{\n"
            + "    const k=b.getAttribute('data-set'),v=Number(b.getAttribute('data-val'));\n"
            + "    b.classList.toggle('on',s[k]===v);\n"
            + "  });\n"
            + "}\n"
            + "function pushFrame(t){\n"
            + "  lastTel=t;\n"
            + "  frames.push(t);if(frames.length>120)frames.shift();\n"
            + "  const sb=$('scrub');sb.max=Math.max(0,frames.length-1);\n"
            + "  if(!paused){sb.value=sb.max;$('scrubInfo').textContent='LIVE ('+frames.length+')';}\n"
            + "}\n"
            + "function updateReadout(t){\n"
            + "  if(!t)return;\n"
            + "  if(followTv&&cfgState&&editProf!==(t.hdr?'hdr':'sdr')){renderCfg(cfgState);}\n"
            + "  const lp=t.ceil>0?Math.round(100*t.laser/t.ceil):0;\n"
            + "  const dbTag=t.nativeDble===1?'DBLE ON!':(t.nativeDble===3?'DBLE PAUSE':((t.nativeDble===0||t.nativeDble===2)?'DBLE OFF':'DBLE --'));\n"
            + "  const dbBlk=(t.dbleSuppressed>0)?(' (blk '+t.dbleSuppressed+')'):'';\n"
            + "  $('bSignal').textContent=(t.hdr?'HDR10':'SDR')+' | '+(t.vssOpen?t.vssBackend:'VSS WAIT')+(t.loopMs?(' '+t.loopMs.toFixed(1)+'ms'):'')+' | '+dbTag+dbBlk;\n"
            + "  $('vLaser').textContent=t.blanked?'FFTB BLANKED (0)':(t.laser+' / '+t.ceil+' ('+lp+'%)');\n"
            + "  $('vLut').textContent=((t.gain||1).toFixed(2)+'x | Toe '+fmtSigned(t.lowEndLift||0));\n"
            + "  $('vFftb').textContent=(t.bypass?'BYPASS':t.fftb)+' | Trim '+t.trimBlend+'%';\n"
            + "  const dl=$('lblDbleLive');if(dl)dl.textContent=dbTag+dbBlk;\n"
            + "  const sl=$('lblScatterLive');if(sl)sl.textContent=(cfgState&&cfgState.settings&&cfgState.settings.opticalScatterGuardEnabled)?('Scatter: '+(t.scatterNits||0).toFixed(4)+' nits'):'OFF';\n"
            + "}\n"
            + "function drawLoop(){\n"
            + "  const cv=$('histCanvas'),ctx=cv.getContext('2d'),W=cv.width,H=cv.height;\n"
            + "  const t=paused&&frames.length>0?frames[Math.max(0,Math.min(frames.length-1,scrubIdx))]:lastTel;\n"
            + "  ctx.fillStyle='#05080D';ctx.fillRect(0,0,W,H);\n"
            + "  const hx=14,hy=54,hw=W-28,hh=188;\n"
            + "  ctx.strokeStyle='#172030';ctx.lineWidth=1;\n"
            + "  for(let i=0;i<=4;i++){const gx=hx+(hw*i/4),gy=hy+(hh*i/4);ctx.beginPath();ctx.moveTo(gx,hy);ctx.lineTo(gx,hy+hh);ctx.moveTo(hx,gy);ctx.lineTo(hx+hw,gy);ctx.stroke();}\n"
            + "  ctx.save();ctx.setLineDash([4,4]);ctx.strokeStyle='rgba(148,163,184,0.22)';ctx.beginPath();ctx.moveTo(hx,hy+hh);ctx.lineTo(hx+hw,hy);ctx.stroke();ctx.restore();\n"
            + "  if(t){\n"
            + "    updateReadout(t);\n"
            + "    if(scopeMode==='wave'){\n"
            + "      ctx.font='9px monospace';ctx.fillStyle='#64748B';\n"
            + "      [100,75,50,25,0].forEach(p=>{const gy=hy+hh-(p/100)*hh;ctx.fillText(p+'%',hx+2,Math.max(hy+9,gy-2));});\n"
            + "      const wf=t.wf||'',wp=t.wfPeak||[];\n"
            + "      const bw=hw/64,bh=hh/32;\n"
            + "      if(wf.length>=2048){\n"
            + "        for(let col=0;col<64;col++){\n"
            + "          const cx=hx+col*bw,base=col*32;\n"
            + "          for(let bin=0;bin<32;bin++){\n"
            + "            const v=parseInt(wf[base+bin],16);\n"
            + "            if(!v)continue;\n"
            + "            const f=v/15;\n"
            + "            ctx.fillStyle=f>0.65?('rgba(165,243,252,'+(0.35+0.55*f).toFixed(2)+')'):('rgba(37,211,182,'+(0.14+0.68*f).toFixed(2)+')');\n"
            + "            ctx.fillRect(cx,hy+hh-(bin+1)*bh,bw+0.4,bh+0.4);\n"
            + "          }\n"
            + "        }\n"
            + "      }\n"
            + "      if(wp.length>=64){\n"
            + "        ctx.beginPath();ctx.strokeStyle='#FBBF24';ctx.lineWidth=1.5;\n"
            + "        for(let i=0;i<64;i++){const px=hx+(i+0.5)*bw,py=hy+hh-(Math.max(0,Math.min(255,wp[i]||0))/255)*hh;if(i===0)ctx.moveTo(px,py);else ctx.lineTo(px,py);}\n"
            + "        ctx.stroke();\n"
            + "      }\n"
            + "      const hLine=(pct,col,lbl)=>{const ly=hy+hh-Math.max(0,Math.min(1,pct))*hh;ctx.save();ctx.setLineDash([4,3]);ctx.strokeStyle=col;ctx.beginPath();ctx.moveTo(hx,ly);ctx.lineTo(hx+hw,ly);ctx.stroke();ctx.restore();ctx.font='bold 9px monospace';ctx.fillStyle=col;ctx.fillText(lbl,hx+hw-62,Math.max(hy+9,ly-2));};\n"
            + "      const aplCode=t.hdr?nitsToPq((t.apl||0)/100*(t.peakNits||170)):Math.pow(Math.max(0,t.apl||0)/100,1/2.2);\n"
            + "      hLine(aplCode,'#38BDF8','APL '+(t.apl||0).toFixed(1)+'%');\n"
            + "      hLine((t.p995||0)/100,'#F87171','P99.5 '+Math.round(t.p995||0)+'%');\n"
            + "      if(!t.bypass&&!t.blanked&&t.lutComp&&(t.gain>1.02)&&(t.hdr||t.sdrLutMode===0)){\n"
            + "        const cs=Math.max(1.0,t.codeScale||1.0),ek=(t.effKnee!=null?t.effKnee:0.75);\n"
            + "        const dK=Math.min(1.0,ek/cs);\n"
            + "        const kY=t.hdr?nitsToPq((t.peakNits||170)*Math.pow(dK,2.2)):dK;\n"
            + "        hLine(kY,'#FBBF24','KNEE '+Math.round(kY*100)+'%');\n"
            + "      }\n"
            + "    }else{\n"
            + "      const lh=t.lumaHist||[],ph=t.peakHist||[],lc=t.lutCurve||[];\n"
            + "      const bw=hw/64;\n"
            + "      const grad=ctx.createLinearGradient(0,hy,0,hy+hh);\n"
            + "      grad.addColorStop(0,'rgba(37,211,182,0.92)');grad.addColorStop(1,'rgba(20,90,120,0.42)');\n"
            + "      for(let i=0;i<64;i++){\n"
            + "        const ty=Math.min(1,Math.sqrt((lh[i]||0)/350));\n"
            + "        const tp=Math.min(1,Math.sqrt((ph[i]||0)/350));\n"
            + "        animLuma[i]=paused?ty:(animLuma[i]+0.45*(ty-animLuma[i]));\n"
            + "        animPeak[i]=paused?tp:(animPeak[i]+0.45*(tp-animPeak[i]));\n"
            + "        const bh=animLuma[i]*hh;\n"
            + "        ctx.fillStyle=grad;ctx.fillRect(hx+i*bw+0.5,hy+hh-bh,Math.max(1,bw-1.5),bh);\n"
            + "      }\n"
            + "      ctx.beginPath();ctx.strokeStyle='#FBBF24';ctx.lineWidth=1.7;\n"
            + "      for(let i=0;i<64;i++){const px=hx+(i+0.5)*bw,py=hy+hh-animPeak[i]*hh;if(i===0)ctx.moveTo(px,py);else ctx.lineTo(px,py);}\n"
            + "      ctx.stroke();\n"
            + "      if(lc.length>=65){\n"
            + "        ctx.beginPath();ctx.strokeStyle='#38BDF8';ctx.lineWidth=2.0;\n"
            + "        for(let i=0;i<65;i++){const lx=hx+(i/64)*hw,ly=hy+hh-(Math.max(0,Math.min(4095,lc[i]||0))/4095)*hh;if(i===0)ctx.moveTo(lx,ly);else ctx.lineTo(lx,ly);}\n"
            + "        ctx.stroke();\n"
            + "      }\n"
            + "      const marks=[[t.apl,'#38BDF8','APL'],[t.p90,'#A78BFA','P90'],[t.p95,'#FBBF24','P95'],[t.p995,'#F87171','P99.5']];\n"
            + "      ctx.font='bold 10px monospace';\n"
            + "      marks.forEach(([v,c,lbl],idx)=>{\n"
            + "        const mx=hx+Math.max(0,Math.min(100,v||0))/100*hw;\n"
            + "        ctx.save();ctx.setLineDash([3,3]);ctx.strokeStyle=c;ctx.beginPath();ctx.moveTo(mx,hy);ctx.lineTo(mx,hy+hh);ctx.stroke();ctx.restore();\n"
            + "        ctx.fillStyle=c;ctx.fillText(lbl,Math.min(hx+hw-34,mx+2),hy+12+(idx%2)*11);\n"
            + "      });\n"
            + "    }\n"
            + "    ctx.fillStyle='rgba(10,15,24,0.88)';ctx.fillRect(hx,8,hw,38);\n"
            + "    ctx.font='bold 12px monospace';\n"
            + "    const lp=t.ceil>0?Math.round(100*t.laser/t.ceil):0;\n"
            + "    ctx.fillStyle=t.blanked?'#F87171':(t.bypass?'#FBBF24':'#25D3B6');\n"
            + "    ctx.fillText('LASER: '+(t.blanked?'BLANKED':(t.laser+'/'+t.ceil+' ('+lp+'%)')),hx+8,24);\n"
            + "    ctx.fillStyle='#38BDF8';\n"
            + "    ctx.fillText('LUT: '+(t.gain||1).toFixed(2)+'x  TOE: '+fmtSigned(t.lowEndLift||0),hx+225,24);\n"
            + "    ctx.fillStyle='#FBBF24';\n"
            + "    const stTag=t.bypass?'BYPASS':(t.staticHold?'HOLD':t.fftb);\n"
            + "    ctx.fillText(stTag+(t.cut?' [CUT]':'')+(t.antiPump>0.35?' [AP]':''),hx+450,24);\n"
            + "    ctx.font='11px monospace';ctx.fillStyle='#94A3B8';\n"
            + "    const rgb=t.hwRgb||[0,0,0];\n"
            + "    ctx.fillText('APL '+(t.apl||0).toFixed(1)+'%  P99.5 '+(t.p995||0).toFixed(1)+'%  PeakRGB P99.5 '+(t.p995Peak||0).toFixed(1)+'%  DAC['+rgb[0]+','+rgb[1]+','+rgb[2]+']',hx+8,40);\n"
            + "  } else {ctx.fillStyle='#64748B';ctx.font='14px sans-serif';ctx.fillText('Waiting for live Titan Noir histogram frames...',hx+130,hy+95);}\n"
            + "  const tx=14,ty=262,tw=W-28,th=84;\n"
            + "  ctx.fillStyle='#090D15';ctx.fillRect(tx,ty,tw,th);ctx.strokeStyle='#1E293B';ctx.strokeRect(tx,ty,tw,th);\n"
            + "  ctx.font='10px monospace';ctx.fillStyle='#64748B';ctx.fillText('15s TIMELINE  Teal=Laser%  Cyan=LUTGain  Amber=APL%  Red=Cut',tx+6,ty+12);\n"
            + "  if(frames.length>1){\n"
            + "    frames.forEach((f,i)=>{if(f.cut){ctx.fillStyle='rgba(248,113,113,0.45)';ctx.fillRect(tx+(i/119)*tw,ty+14,2,th-16);}\n"
            + "      if(f.blanked||f.bypass){ctx.fillStyle='rgba(167,139,250,0.22)';ctx.fillRect(tx+(i/119)*tw,ty+th-6,Math.max(2,tw/119),4);}});\n"
            + "    const plot=(fn,col,dash)=>{ctx.save();if(dash)ctx.setLineDash([4,3]);ctx.strokeStyle=col;ctx.lineWidth=1.6;ctx.beginPath();\n"
            + "      frames.forEach((f,i)=>{const x=tx+(i/119)*tw,y=ty+th-4-Math.max(0,Math.min(1,fn(f)))*(th-20);if(i===0)ctx.moveTo(x,y);else ctx.lineTo(x,y);});ctx.stroke();ctx.restore();};\n"
            + "    plot(f=>f.ceil>0?(f.laser/f.ceil):0,'#25D3B6',false);\n"
            + "    plot(f=>Math.min(1,Math.max(0,((f.gain||1)-1)/7)),'#38BDF8',false);\n"
            + "    plot(f=>Math.min(1,(f.apl||0)/40),'#FBBF24',true);\n"
            + "    const pi=paused?Math.max(0,Math.min(frames.length-1,scrubIdx)):(frames.length-1);\n"
            + "    const px=tx+(pi/119)*tw;ctx.strokeStyle='rgba(255,255,255,0.55)';ctx.beginPath();ctx.moveTo(px,ty);ctx.lineTo(px,ty+th);ctx.stroke();\n"
            + "  }\n"
            + "  if(recorder&&recorder.state==='recording'){ctx.fillStyle='#EF4444';ctx.beginPath();ctx.arc(W-24,22,5,0,6.28);ctx.fill();}\n"
            + "  drawEotf(t);\n"
            + "  if(!$('appView').classList.contains('hidden'))requestAnimationFrame(drawLoop);\n"
            + "}\n"
            + "const PQ_M1=2610/16384,PQ_M2=(2523/4096)*128,PQ_C1=3424/4096,PQ_C2=(2413/4096)*32,PQ_C3=(2392/4096)*32;\n"
            + "function pqNits(x){x=Math.max(0,Math.min(1,x));if(x<=0)return 0;const ep=Math.pow(x,1/PQ_M2);const num=Math.max(0,ep-PQ_C1);const den=Math.max(1e-6,PQ_C2-PQ_C3*ep);return 10000*Math.pow(num/den,1/PQ_M1);}\n"
            + "function nitsToPq(n){const l=Math.max(0,Math.min(1,n/10000));if(l<=0)return 0;const lm=Math.pow(l,PQ_M1);return Math.pow((PQ_C1+PQ_C2*lm)/(1+PQ_C3*lm),PQ_M2);}\n"
            + "function sampleLut(x,c65,low16){\n"
            + "  x=Math.max(0,Math.min(1,x));\n"
            + "  if(low16&&low16.length>=16&&x<=15/255){const p=x*255,i0=Math.min(14,Math.floor(p)),f=p-i0;return (low16[i0]+f*(low16[i0+1]-low16[i0]))/4095;}\n"
            + "  if(!c65||c65.length<65)return x;\n"
            + "  const pos=(x*255)/4;\n"
            + "  if(pos<=63){const i0=Math.min(62,Math.floor(pos)),f=pos-i0;return (c65[i0]+f*(c65[i0+1]-c65[i0]))/4095;}\n"
            + "  const f=Math.min(1,(pos-63)/0.75);return (c65[63]+f*(c65[64]-c65[63]))/4095;\n"
            + "}\n"
            + "function applyToeOnly(x,liftPct){\n"
            + "  if(!liftPct||x<=0)return Math.max(0,Math.min(1,x));\n"
            + "  const c=(liftPct/20)*0.65,toe=x*Math.exp(-Math.pow(x/0.09,1.35));\n"
            + "  return Math.max(0,Math.min(1,x+c*toe));\n"
            + "}\n"
            + "function evalCurve(x,isHdr,peakNits,optL,c65,low16,bypass){\n"
            + "  if(!isHdr){const ref=Math.pow(x,2.2);if(bypass)return{ref:ref,y:ref};const o=sampleLut(x,c65,low16);return{ref:ref,y:optL*Math.pow(o,2.2)};}\n"
            + "  const pq=pqNits(x),ref=Math.min(peakNits,pq);\n"
            + "  if(bypass)return{ref:ref,y:ref};\n"
            + "  const d=Math.pow(Math.min(1,ref/peakNits),1/2.2),o=sampleLut(d,c65,low16);\n"
            + "  return{ref:ref,y:peakNits*optL*Math.pow(o,2.2)};\n"
            + "}\n"
            + "function solveShoulderOut(d,cs,effKnee){\n"
            + "  const u=cs*d;\n"
            + "  if(cs<=1.0005||u<=effKnee)return Math.max(0,Math.min(1,u));\n"
            + "  const spanIn=cs-effKnee,spanOut=1.0-effKnee;\n"
            + "  const tt=Math.max(0,Math.min(1,(u-effKnee)/spanIn));\n"
            + "  const m=spanIn/spanOut;\n"
            + "  return effKnee+spanOut*((m*tt)/(1+(m-1)*tt));\n"
            + "}\n"
            + "function evalPreviewCurve(x,isHdr,peakNits,optL,cs,effKnee,isDynGamma,toeVal){\n"
            + "  const gDyn=isDynGamma?Math.max(1.45,Math.min(2.2,2.2-Math.log(Math.max(1,Math.pow(cs,2.2)))/Math.log(1/0.18))):2.2;\n"
            + "  const evalPanel=d=>{const dp=applyToeOnly(d,toeVal);if(isDynGamma)return Math.pow(dp,gDyn/2.2);return solveShoulderOut(dp,cs,effKnee);};\n"
            + "  if(!isHdr){const ref=Math.pow(x,2.2),o=evalPanel(x);return{ref:ref,y:optL*Math.pow(o,2.2)};}\n"
            + "  const pq=pqNits(x),ref=Math.min(peakNits,pq),d=Math.pow(Math.min(1,ref/peakNits),1/2.2);\n"
            + "  const o=evalPanel(d);return{ref:ref,y:peakNits*optL*Math.pow(o,2.2)};\n"
            + "}\n"
            + "function drawEotf(t){\n"
            + "  const pane=$('profilePane');if(pane&&pane.classList.contains('hidden'))return;\n"
            + "  const cv=$('eotfCanvas');if(!cv)return;\n"
            + "  const ctx=cv.getContext('2d'),W=cv.width,H=cv.height;\n"
            + "  ctx.fillStyle='#05080D';ctx.fillRect(0,0,W,H);\n"
            + "  const s=(cfgState&&cfgState.settings)?cfgState.settings:{};\n"
            + "  const live=!!(t&&t.running),isHdr=live?!!t.hdr:(editProf==='hdr');\n"
            + "  const effMode=isHdr?'eotf':eotfMode;\n"
            + "  const bypass=!!(t&&t.bypass),blank=!!(t&&t.blanked);\n"
            + "  const peakNits=Math.max(50,(live?t.peakNits:s.measuredPeakNits)||170);\n"
            + "  const curSdrMode=live?(t.sdrLutMode||0):(s.sdrLutMode||0);\n"
            + "  const isDynGamma=!isHdr&&curSdrMode===1;\n"
            + "  const optL=live?(blank?0:(bypass?1:(t.optRatio||1))):1;\n"
            + "  const kMode=Number(s[pKey('KneeMode')]||(live?(t.kneeMode||0):0));\n"
            + "  const kVal=kneeDragging?Number($('kneeSlider').value):(kMode===1?Number(s[pKey('ManualKneeInputPct')]||50):Number(s[pKey('HighlightKneePct')]||75));\n"
            + "  const csLive=live?Math.max(1.0,t.codeScale||1.0):1.0;\n"
            + "  let effKnee=0.75,kneeX=1.0,manualClamped=false;\n"
            + "  if(kMode===1){\n"
            + "    const xIn=Math.max(0.25,Math.min(0.85,kVal/100));\n"
            + "    const dIn=isHdr?Math.pow(Math.min(1,pqNits(xIn)/peakNits),1/2.2):xIn;\n"
            + "    const rawK=csLive*dIn;\n"
            + "    effKnee=Math.max(0.20,Math.min(0.92,rawK));\n"
            + "    manualClamped=(csLive>1.005&&rawK>0.92);\n"
            + "    const dEff=Math.min(1.0,effKnee/csLive);\n"
            + "    kneeX=(csLive>1.005)?(isHdr?nitsToPq(peakNits*Math.pow(dEff,2.2)):dEff):xIn;\n"
            + "  }else{\n"
            + "    effKnee=Math.max(0.50,Math.min(0.92,kVal/100));\n"
            + "    const dEff=Math.min(1.0,effKnee/csLive);\n"
            + "    kneeX=isHdr?nitsToPq(peakNits*Math.pow(dEff,2.2)):dEff;\n"
            + "  }\n"
            + "  const ki=$('lblKneeInfo');\n"
            + "  if(ki){\n"
            + "    if(kMode===1){\n"
            + "      ki.textContent=(csLive>1.02)?(manualClamped?('Manual target '+kVal+'% clamped to '+Math.round(kneeX*100)+'% input (prevents highlight clipping)'):('Manual roll-off starts right at '+Math.round(kneeX*100)+'% input'))\n"
            + "        :('Manual target '+kVal+'% input (engages as laser dims)');\n"
            + "    }else{\n"
            + "      ki.textContent=(csLive>1.02)?('Adaptive headroom '+kVal+'% — live roll-off @ '+Math.round(kneeX*100)+'% input')\n"
            + "        :('Adaptive headroom '+kVal+'% — auto-scales as laser dims');\n"
            + "    }\n"
            + "  }\n"
            + "  const toeVal=live?(lowEndDragging?Number($('lowEndSlider').value):(t.lowEndLift||0)):Number($('lowEndSlider').value||0);\n"
            + "  const px=42,py=38,pw=W-56,ph=H-72;\n"
            + "  ctx.strokeStyle='#172030';ctx.lineWidth=1;\n"
            + "  const xMax=(effMode==='toe')?0.20:((effMode==='gamma')?0.95:1.0);\n"
            + "  const xMin=(effMode==='gamma')?0.02:0.0;\n"
            + "  const yLogMin=Math.log10(0.005),yLogMax=Math.log10((effMode==='toe'&&isHdr)?25:peakNits);\n"
            + "  const normY=v=>{\n"
            + "    if(effMode==='gamma'){\n"
            + "      if(!isHdr)return Math.max(0,Math.min(1,(v-1.4)/1.6));\n"
            + "      return Math.max(0,Math.min(1,(v-25)/175));\n"
            + "    }\n"
            + "    if(isHdr)return Math.max(0,Math.min(1,(Math.log10(Math.max(0.005,v))-yLogMin)/(yLogMax-yLogMin)));\n"
            + "    if(effMode==='toe')return Math.max(0,Math.min(1,(Math.pow(Math.max(0,v),1/2.2))/0.25));\n"
            + "    return Math.max(0,Math.min(1,v));\n"
            + "  };\n"
            + "  const yLabels=(effMode==='gamma')?(isHdr?[25,75,100,150,200]:[1.4,1.8,2.2,2.6,3.0])\n"
            + "    :(isHdr?((effMode==='toe')?[0.01,0.1,1,10]:[0.01,0.1,1,10,100,peakNits]):((effMode==='toe')?[0,5,10,15,20,25]:[0,25,50,75,100]));\n"
            + "  ctx.font='10px monospace';\n"
            + "  yLabels.forEach(lbl=>{\n"
            + "    const vNorm=(effMode==='gamma'||isHdr)?normY(lbl):(lbl/((effMode==='toe')?25:100));\n"
            + "    const gy=py+ph-vNorm*ph;\n"
            + "    ctx.strokeStyle='#172030';ctx.beginPath();ctx.moveTo(px,gy);ctx.lineTo(px+pw,gy);ctx.stroke();\n"
            + "    ctx.fillStyle='#64748B';ctx.fillText(isHdr&&effMode!=='gamma'?(lbl>=1?(Math.round(lbl)+'n'):(lbl+'n')):(effMode==='gamma'?(isHdr?(lbl+'%'):lbl.toFixed(1)):(lbl+'%')),4,gy+3);\n"
            + "  });\n"
            + "  const xTicks=(effMode==='toe')?[0,0.05,0.10,0.15,0.20]:[0.10,0.25,0.50,0.75,0.95];\n"
            + "  xTicks.forEach(xv=>{\n"
            + "    const gx=px+((xv-xMin)/(xMax-xMin))*pw;\n"
            + "    ctx.strokeStyle='#172030';ctx.beginPath();ctx.moveTo(gx,py);ctx.lineTo(gx,py+ph);ctx.stroke();\n"
            + "    ctx.fillStyle='#64748B';ctx.fillText(Math.round(xv*100)+'%',Math.min(px+pw-24,gx-8),py+ph+12);\n"
            + "  });\n"
            + "  const showKneeMark=effMode!=='toe'&&!isDynGamma&&!bypass&&!blank&&((live&&t.lutComp&&t.gain>1.02)||(kMode===1));\n"
            + "  if(showKneeMark&&kneeX>=xMin&&kneeX<=xMax){\n"
            + "    const kx=px+((kneeX-xMin)/(xMax-xMin))*pw;\n"
            + "    const kActive=(live&&t.lutComp&&t.gain>1.02);\n"
            + "    ctx.save();ctx.setLineDash([3,3]);ctx.strokeStyle=kActive?'rgba(251,191,36,0.75)':'rgba(251,191,36,0.35)';ctx.beginPath();ctx.moveTo(kx,py);ctx.lineTo(kx,py+ph);ctx.stroke();ctx.restore();\n"
            + "    ctx.fillStyle='#FBBF24';ctx.fillText('KNEE '+Math.round(kneeX*100)+'%',Math.min(px+pw-60,kx+3),py+11);\n"
            + "  }\n"
            + "  const N=96,refArr=[],baseArr=[],liveArr=[];\n"
            + "  const usePreview=(!live||lowEndDragging||kneeDragging);\n"
            + "  for(let i=0;i<=N;i++){\n"
            + "    const x=xMin+(i/N)*(xMax-xMin);\n"
            + "    let rb,bl,lv;\n"
            + "    if(!live){\n"
            + "      const xp=applyToeOnly(x,toeVal);\n"
            + "      if(!isHdr){const r=Math.pow(x,2.2),y=Math.pow(xp,2.2);rb=r;bl=r;lv=y;}\n"
            + "      else{const pq=Math.min(peakNits,pqNits(x)),d=Math.pow(pq/peakNits,1/2.2),dp=applyToeOnly(d,toeVal);rb=pq;bl=pq;lv=peakNits*Math.pow(dp,2.2);}\n"
            + "    }else{\n"
            + "      const b=evalCurve(x,isHdr,peakNits,optL,t.baseCurve,t.baseLow16,bypass);\n"
            + "      const l=usePreview?evalPreviewCurve(x,isHdr,peakNits,optL,csLive,effKnee,isDynGamma,toeVal)\n"
            + "        :evalCurve(x,isHdr,peakNits,optL,t.lutCurve,t.lutLow16,bypass);\n"
            + "      rb=b.ref;bl=b.y;lv=l.y;\n"
            + "    }\n"
            + "    const mapM=(v,rf)=>{\n"
            + "      if(effMode==='gamma'){\n"
            + "        if(!isHdr)return (x>0.005&&v>1e-7)?(Math.log(v)/Math.log(x)):2.2;\n"
            + "        return (rf>0.002)?(100*v/rf):100;\n"
            + "      }\n"
            + "      return v;\n"
            + "    };\n"
            + "    refArr.push(normY(mapM(rb,rb)));baseArr.push(normY(mapM(bl,rb)));liveArr.push(normY(mapM(lv,rb)));\n"
            + "  }\n"
            + "  if(toeVal!==0&&!bypass&&!blank){\n"
            + "    ctx.fillStyle=toeVal>0?'rgba(251,191,36,0.22)':'rgba(96,165,250,0.24)';\n"
            + "    ctx.beginPath();\n"
            + "    for(let i=0;i<=N;i++){const gx=px+(i/N)*pw,gy=py+ph-liveArr[i]*ph;if(i===0)ctx.moveTo(gx,gy);else ctx.lineTo(gx,gy);}\n"
            + "    for(let i=N;i>=0;i--){const gx=px+(i/N)*pw,gy=py+ph-baseArr[i]*ph;ctx.lineTo(gx,gy);}\n"
            + "    ctx.closePath();ctx.fill();\n"
            + "  }\n"
            + "  const strokeArr=(arr,col,lw,dash)=>{ctx.save();if(dash)ctx.setLineDash(dash);ctx.strokeStyle=col;ctx.lineWidth=lw;ctx.beginPath();\n"
            + "    arr.forEach((v,i)=>{const gx=px+(i/N)*pw,gy=py+ph-v*ph;if(i===0)ctx.moveTo(gx,gy);else ctx.lineTo(gx,gy);});ctx.stroke();ctx.restore();};\n"
            + "  strokeArr(refArr,'rgba(148,163,184,0.5)',1.3,[4,4]);\n"
            + "  strokeArr(baseArr,'#A78BFA',1.6,[3,3]);\n"
            + "  strokeArr(liveArr,'#25D3B6',2.2,null);\n"
            + "  ctx.fillStyle='rgba(10,15,24,0.88)';ctx.fillRect(px,6,pw,26);\n"
            + "  ctx.font='bold 11px monospace';ctx.fillStyle=isHdr?'#FBBF24':'#38BDF8';\n"
            + "  const gainStr=live?((t.gain||1).toFixed(2)+'x'):'1.00x';\n"
            + "  const sdrLbl=(curSdrMode===1)?'SDR DYN-GAMMA':'SDR GAMMA 2.2';\n"
            + "  ctx.fillText((isHdr?('HDR10 PQ '+peakNits+'n'):sdrLbl)+'  L='+optL.toFixed(2)+'  LUT='+gainStr+'  TOE='+fmtSigned(toeVal)+(live?(bypass?' [BYPASS]':(blank?' [BLANK]':'')):' [PREVIEW]'),px+8,23);\n"
            + "  const ptY=x=>{if(!live){const r=evalCurve(x,isHdr,peakNits,1,null,null,true).ref;if(!isHdr)return Math.pow(applyToeOnly(x,toeVal),2.2);const d=applyToeOnly(Math.pow(r/peakNits,1/2.2),toeVal);return peakNits*Math.pow(d,2.2);}\n"
            + "    return (usePreview?evalCurve(applyToeOnly(x,toeVal),isHdr,peakNits,optL,t.baseCurve,t.baseLow16,bypass):evalCurve(x,isHdr,peakNits,optL,t.lutCurve,t.lutLow16,bypass)).y;};\n"
            + "  const e5=ptY(0.05),e10=ptY(0.10),e50=ptY(0.50);\n"
            + "  ctx.font='10px monospace';ctx.fillStyle='#94A3B8';\n"
            + "  const statStr=isHdr?('@10%='+e10.toFixed(2)+'n  @50%='+Math.round(e50)+'n')\n"
            + "    :('Eff g: @5%='+(e5>1e-6?(Math.log(e5)/Math.log(0.05)).toFixed(2):'--')+' @10%='+(e10>1e-6?(Math.log(e10)/Math.log(0.10)).toFixed(2):'--')+' @50%='+(e50>1e-6?(Math.log(e50)/Math.log(0.50)).toFixed(2):'--'));\n"
            + "  ctx.fillText('Gray=Ref  Violet=DynBase(0)  Teal=Live   |   '+statStr,px,H-6);\n"
            + "}\n"
            + "async function pollTel(){\n"
            + "  if(!paused){try{const t=await req('/api/telemetry');pushFrame(t);$('appMsg').textContent='';}catch(e){if(e.message!=='Unauthorized')$('appMsg').textContent=e.message;}}\n"
            + "  if(!$('appView').classList.contains('hidden'))telTimer=setTimeout(pollTel,125);\n"
            + "}\n"
            + "async function pollCfg(){\n"
            + "  try{const d=await req('/api/status');renderCfg(d);}catch(e){}\n"
            + "  if(!$('appView').classList.contains('hidden'))cfgTimer=setTimeout(pollCfg,1500);\n"
            + "}\n"
            + "async function patch(obj){\n"
            + "  try{const d=await req('/api/config',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(obj)});renderCfg(d);$('appMsg').textContent='';}\n"
            + "  catch(e){$('appMsg').textContent=e.message;}\n"
            + "}\n"
            + "function nudgeProf(suf,d,lo,hi){if(!cfgState)return;const k=pKey(suf);const v=Math.max(lo,Math.min(hi,(cfgState.settings[k]||0)+d));const o={};o[k]=v;patch(o);}\n"
            + "function toggleProfLut(){if(!cfgState)return;const k=pKey('LutCompensationEnabled');const o={};o[k]=!cfgState.settings[k];patch(o);}\n"
            + "function setLowEnd(v){$('lowEndSlider').value=v;$('lblLowEnd').textContent=fmtSigned(v);const o={};o[pKey('LowEndLutLiftPct')]=v;patch(o);}\n"
            + "function kneePatchKey(){const m=(cfgState&&cfgState.settings)?Number(cfgState.settings[pKey('KneeMode')]||0):0;return pKey(m===1?'ManualKneeInputPct':'HighlightKneePct');}\n"
            + "function resetKnee(){const m=(cfgState&&cfgState.settings)?Number(cfgState.settings[pKey('KneeMode')]||0):0;const v=m===1?50:75;$('kneeSlider').value=v;$('lblKnee').textContent=v+'%';const o={};o[kneePatchKey()]=v;patch(o);}\n"
            + "function resetRgbTrim(){patch({lowLaserRedTrimPct:0,lowLaserGreenTrimPct:0,lowLaserBlueTrimPct:0});}\n"
            + "$('lowEndSlider').oninput=()=>{\n"
            + "  lowEndDragging=true;\n"
            + "  const v=Number($('lowEndSlider').value);\n"
            + "  $('lblLowEnd').textContent=fmtSigned(v);\n"
            + "  clearTimeout(lowEndTimer);lowEndTimer=setTimeout(()=>{const o={};o[pKey('LowEndLutLiftPct')]=v;patch(o);},80);\n"
            + "};\n"
            + "$('lowEndSlider').onchange=()=>{lowEndDragging=false;clearTimeout(lowEndTimer);const o={};o[pKey('LowEndLutLiftPct')]=Number($('lowEndSlider').value);patch(o);};\n"
            + "$('kneeSlider').oninput=()=>{\n"
            + "  kneeDragging=true;\n"
            + "  const v=Number($('kneeSlider').value);\n"
            + "  $('lblKnee').textContent=v+'%';\n"
            + "  clearTimeout(kneeTimer);kneeTimer=setTimeout(()=>{const o={};o[kneePatchKey()]=v;patch(o);},80);\n"
            + "};\n"
            + "$('kneeSlider').onchange=()=>{kneeDragging=false;clearTimeout(kneeTimer);const o={};o[kneePatchKey()]=Number($('kneeSlider').value);patch(o);};\n"
            + "[['sldR','lblR','lowLaserRedTrimPct'],['sldG','lblG','lowLaserGreenTrimPct'],['sldB','lblB','lowLaserBlueTrimPct']].forEach(([sid,lid,key])=>{\n"
            + "  $(sid).oninput=()=>$(lid).textContent=fmtSigned($(sid).value)+'%';\n"
            + "  $(sid).onchange=()=>{const o={};o[key]=Number($(sid).value);patch(o);};\n"
            + "});\n"
            + "$('btnPause').onclick=()=>{paused=!paused;$('btnPause').textContent=paused?'Resume Live':'Pause';$('btnPause').className=paused?'warn':'';if(paused){scrubIdx=frames.length-1;$('scrubInfo').textContent='PAUSED ('+(scrubIdx+1)+'/'+frames.length+')';}else{$('scrubInfo').textContent='LIVE';}};\n"
            + "$('scrub').oninput=()=>{paused=true;$('btnPause').textContent='Resume Live';$('btnPause').className='warn';scrubIdx=Number($('scrub').value);$('scrubInfo').textContent='FRAME '+(scrubIdx+1)+'/'+frames.length;};\n"
            + "$('btnRec').onclick=()=>{\n"
            + "  if(recorder&&recorder.state==='recording'){recorder.stop();$('btnRec').textContent='Record WebM';$('btnRec').className='';return;}\n"
            + "  if(!window.MediaRecorder||!$('histCanvas').captureStream){$('appMsg').textContent='WebM MediaRecorder unavailable on this browser.';return;}\n"
            + "  recChunks=[];const st=$('histCanvas').captureStream(15);recorder=new MediaRecorder(st,{mimeType:'video/webm'});\n"
            + "  recorder.ondataavailable=e=>{if(e.data&&e.data.size>0)recChunks.push(e.data);};\n"
            + "  recorder.onstop=()=>{const a=document.createElement('a');a.href=URL.createObjectURL(new Blob(recChunks,{type:'video/webm'}));a.download='xgimi-titan-noir-histogram.webm';a.click();};\n"
            + "  recorder.start(250);$('btnRec').textContent='Stop Rec';$('btnRec').className='danger';\n"
            + "};\n"
            + "$('btnLogin').onclick=async()=>{\n"
            + "  $('loginMsg').textContent='';\n"
            + "  try{await req('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin:$('pinInput').value.trim()})});$('pinInput').value='';showAuth(true);}\n"
            + "  catch(e){$('loginMsg').textContent=e.message;}\n"
            + "};\n"
            + "$('pinInput').addEventListener('keydown',e=>{if(e.key==='Enter')$('btnLogin').click();});\n"
            + "$('btnLogout').onclick=async()=>{await fetch('/api/logout',{method:'POST',credentials:'same-origin'});showAuth(false);};\n"
            + "['btnMaster','btnBypass','btnHud','btnBlockDble','btnScatterGuard','btnFftb'].forEach(id=>{\n"
            + "  $(id).onclick=()=>{if(!cfgState)return;const k=$(id).getAttribute('data-k');const o={};o[k]=(k==='bypass')?!cfgState.bypass:!cfgState.settings[k];patch(o);};\n"
            + "});\n"
            + "document.querySelectorAll('button[data-pset]').forEach(b=>{\n"
            + "  b.onclick=()=>{const k=pKey(b.getAttribute('data-pset')),v=Number(b.getAttribute('data-val'));const o={};o[k]=v;patch(o);};\n"
            + "});\n"
            + "document.querySelectorAll('button[data-set]').forEach(b=>{\n"
            + "  b.onclick=()=>{const k=b.getAttribute('data-set'),v=Number(b.getAttribute('data-val'));const o={};o[k]=v;patch(o);};\n"
            + "});\n"
            + "req('/api/auth').then(d=>showAuth(!!d.authenticated)).catch(()=>showAuth(false));\n"
            + "</script>\n"
            + "</body>\n"
            + "</html>\n";
}
