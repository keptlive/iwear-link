package com.iwearlink.watch;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Privacy-first local Wi-Fi HTTP/1.1 exporter portal for iPhone Safari.
 *
 * Runs strictly on-demand when the user activates "Export to iPhone (Wi-Fi QR)", generates a fresh
 * 6-hex-character session token per start, requires {@code ?t=<token>} on every request (403
 * otherwise), and automatically shuts down after 10 minutes of inactivity.
 *
 * Zero cloud servers, zero external dependencies — serves Apple-Health-ready GPX 1.1 & CSV
 * workouts from {@link FitnessTrackerEngine} plus Voice Memos ({@code *.m4a}) & Checklists from
 * {@code getFilesDir()/memos/} with full HTTP 206 byte-range streaming for iOS Safari audio.
 */
public final class LocalWifiPortalServer {

    public static final int DEFAULT_PORT = 8787;
    public static final long AUTO_STOP_IDLE_MS = 10L * 60L * 1000L; // 10 minutes
    private static final int ACCEPT_POLL_MS = 15_000;
    private static final int CLIENT_TIMEOUT_MS = 5_000;
    private static final int MAX_HEADER_BYTES = 16_384;
    private static final int MAX_WORKERS = 6;
    private static final long WORKER_KEEP_ALIVE_SEC = 30L;
    private static final String MEMOS_INDEX_FILENAME = "memos_index.json";
    private static final String CHECKLISTS_JSON_FILENAME = "checklists.json";

    public interface Listener {
        void onPortalStateChanged();
    }

    // ------------------------------------------------------------------ Pure-Java Security Helpers

    /**
     * Validates that {@code pathAndQuery} contains a single {@code t} query parameter matching
     * {@code expectedToken} using constant-time comparison.
     */
    public static boolean isValidTokenRequest(String pathAndQuery, String expectedToken) {
        if (pathAndQuery == null || expectedToken == null || expectedToken.isEmpty()) {
            return false;
        }
        String clean = pathAndQuery;
        int hash = clean.indexOf('#');
        if (hash >= 0) clean = clean.substring(0, hash);

        int q = clean.indexOf('?');
        if (q < 0 || q + 1 >= clean.length()) return false;

        String query = clean.substring(q + 1);
        String[] pairs = query.split("&");
        int tokenCount = 0;
        boolean matched = false;
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String key = pair.substring(0, eq);
            if ("t".equals(key)) {
                tokenCount++;
                String val = pair.substring(eq + 1);
                matched = constantTimeEquals(val, expectedToken);
            }
        }
        return tokenCount == 1 && matched;
    }

    /**
     * Validates and returns a safe single-segment basename, rejecting path traversal ({@code ..},
     * {@code /}, {@code \}), percent-encoded traversal, hidden dotfiles, NUL bytes, and unsafe
     * characters. Returns {@code null} if the name is unsafe or empty.
     */
    public static String sanitizeFilename(String name) {
        if (name == null || name.isEmpty()) return null;
        String decoded = percentDecodeStrict(name);
        if (decoded == null || decoded.isEmpty() || decoded.length() > 128) return null;
        if (decoded.charAt(0) == '.' || decoded.charAt(0) == ' '
                || decoded.charAt(decoded.length() - 1) == ' ') {
            return null;
        }
        if (decoded.contains("..") || decoded.indexOf('/') >= 0 || decoded.indexOf('\\') >= 0) {
            return null;
        }
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-' || c == ' ';
            if (!ok) return null;
        }
        return decoded;
    }

    private static String percentDecodeStrict(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) return null;
                int hi = hexVal(s.charAt(i + 1));
                int lo = hexVal(s.charAt(i + 2));
                if (hi < 0 || lo < 0) return null;
                int b = (hi << 4) | lo;
                if (b == 0) return null; // Reject NUL byte
                out.write(b);
                i += 2;
            } else {
                if (c == 0) return null;
                byte[] utf = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf, 0, utf.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ba = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        int diff = ba.length ^ bb.length;
        int len = Math.min(ba.length, bb.length);
        for (int i = 0; i < len; i++) {
            diff |= (ba[i] ^ bb[i]);
        }
        return diff == 0;
    }

    /**
     * Scores a network interface for local Wi-Fi / LAN transfer suitability.
     *
     * Strictly returns a negative score ({@code < 0}) for cellular, VPN, Bluetooth PAN, Wi-Fi
     * Direct (p2p), dummy, and loopback interfaces so non-LAN addresses are never advertised to
     * iPhone Safari. Returns {@code > 0} for valid LAN interfaces, preferring {@code wlan*}/
     * {@code eth*} with site-local RFC1918 IPv4 addresses.
     */
    public static int scoreInterfaceForLan(String ifName, boolean isSiteLocal) {
        if (ifName == null) return -100;
        String name = ifName.trim().toLowerCase(Locale.US);
        if (name.isEmpty()) return -100;

        // Strictly reject cellular, VPN, BT-PAN, Wi-Fi Direct, dummy, and loopback interfaces
        if (name.equals("lo") || name.startsWith("lo")
                || name.startsWith("rmnet") || name.startsWith("v4-rmnet") || name.contains("rmnet")
                || name.startsWith("ccmni") || name.contains("ccmni")
                || name.startsWith("tun") || name.startsWith("tap") || name.startsWith("utun")
                || name.startsWith("wg")
                || name.startsWith("ppp")
                || name.startsWith("dummy")
                || name.startsWith("bt-pan") || name.contains("bt-pan") || name.startsWith("bnep")
                || name.startsWith("p2p")
                || name.startsWith("v4-") || name.startsWith("clat")
                || name.startsWith("wwan") || name.startsWith("seth")
                || name.startsWith("ipsec") || name.startsWith("epdg")) {
            return -100;
        }

        if (name.startsWith("wlan") || name.startsWith("wi") || name.startsWith("swlan")) {
            return isSiteLocal ? 130 : 100;
        }
        if (name.startsWith("eth") || name.startsWith("en")) {
            return isSiteLocal ? 80 : 50;
        }
        return isSiteLocal ? 10 : -10;
    }

    /**
     * Returns true if {@code safeFilename} is an internal {@code MemoStore} metadata index or
     * temporary/partial recording file that must not be listed or served over the Safari portal.
     */
    public static boolean isInternalOrTempMemoFile(String safeFilename) {
        if (safeFilename == null || safeFilename.isEmpty()) return true;
        String low = safeFilename.toLowerCase(Locale.US);
        if (MEMOS_INDEX_FILENAME.equals(low) || CHECKLISTS_JSON_FILENAME.equals(low)) {
            return true;
        }
        return low.endsWith(".part") || low.endsWith(".tmp");
    }

    // ------------------------------------------------------------------ Singleton & Lifecycle

    private static LocalWifiPortalServer instance;

    public static synchronized LocalWifiPortalServer get(Context ctx) {
        if (instance == null) {
            instance = new LocalWifiPortalServer(ctx.getApplicationContext());
        }
        return instance;
    }

    private final Context appCtx;
    private final File overrideFilesDir;
    private final boolean loopbackTestMode;
    private final SecureRandom secureRandom = new SecureRandom();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Set<Socket> activeSockets = Collections.synchronizedSet(new HashSet<>());

    private Thread acceptThread;
    private ThreadPoolExecutor workerPool;
    private WifiNetworkBridge wifiBridge;
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private int boundPort = -1;
    private String sessionToken = null;
    private volatile long lastActivityMs = 0L;
    private volatile String cachedLanIp = "127.0.0.1";

    private LocalWifiPortalServer(Context appCtx) {
        this(appCtx, null, false);
        // Warm cached LAN IP off the UI thread so first portal tap resolves quickly
        Thread warmup = new Thread(this::refreshCachedLanIp, "iWearWifiIpWarmup");
        warmup.setDaemon(true);
        warmup.start();
    }

    private LocalWifiPortalServer(Context appCtx, File overrideFilesDir, boolean loopbackTestMode) {
        this.appCtx = appCtx;
        this.overrideFilesDir = overrideFilesDir;
        this.loopbackTestMode = loopbackTestMode;
    }

    /**
     * Creates an isolated localhost-bound portal backed by {@code filesDir} for pure host-JVM
     * regression testing (does not require an Android {@link Context}).
     */
    public static LocalWifiPortalServer createForTesting(File filesDir) {
        return new LocalWifiPortalServer(null, filesDir, true);
    }

    private File getFilesDir() {
        if (overrideFilesDir != null) return overrideFilesDir;
        return appCtx != null ? appCtx.getFilesDir() : new File(".");
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try {
                l.onPortalStateChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    private synchronized ThreadPoolExecutor ensureWorkerPool() {
        if (workerPool == null || workerPool.isShutdown()) {
            workerPool = new ThreadPoolExecutor(
                    0,
                    MAX_WORKERS,
                    WORKER_KEEP_ALIVE_SEC,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "iWearWifiWorker");
                        t.setDaemon(true);
                        return t;
                    });
        }
        return workerPool;
    }

    /**
     * Starts the local Wi-Fi portal with a fresh 6-hex-char session token and returns the full
     * share URL (e.g. {@code http://192.168.1.42:8787/?t=a1b2c3}).
     */
    public synchronized String startPortal() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            lastActivityMs = System.currentTimeMillis();
            return getShareUrl();
        }

        ServerSocket sock = bindServerSocket();
        if (sock == null) {
            return null;
        }

        try {
            sock.setSoTimeout(ACCEPT_POLL_MS);
        } catch (IOException ignored) {
        }

        serverSocket = sock;
        boundPort = sock.getLocalPort();
        sessionToken = String.format(Locale.US, "%06x", secureRandom.nextInt(0x1000000));
        lastActivityMs = System.currentTimeMillis();
        running = true;

        if (!loopbackTestMode) {
            // Refresh LAN IP off the calling (UI) thread, briefly waiting so initial URL is populated
            final AtomicBoolean startReturned = new AtomicBoolean(false);
            Thread ipScan = new Thread(() -> {
                boolean changed = refreshCachedLanIp();
                if (changed && startReturned.get() && running) {
                    notifyListeners();
                }
            }, "iWearWifiIpScan");
            ipScan.setDaemon(true);
            ipScan.start();
            try {
                ipScan.join(120L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            startReturned.set(true);

            // Request Wear OS TRANSPORT_WIFI so the watch brings up & holds Wi-Fi during transfer
            if (appCtx != null) {
                if (wifiBridge == null) {
                    wifiBridge = new WifiNetworkBridge();
                }
                wifiBridge.requestWifi(appCtx);
            }
        } else {
            cachedLanIp = "127.0.0.1";
        }

        final ServerSocket loopSock = sock;
        final String activeToken = sessionToken;
        final ThreadPoolExecutor pool = ensureWorkerPool();
        acceptThread = new Thread(() -> runAcceptLoop(loopSock, activeToken, pool), "iWearWifiAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        notifyListeners();
        return getShareUrl();
    }

    /** Stops the portal only if {@code expected} is still the active server socket. */
    private synchronized void stopPortalIfCurrent(ServerSocket expected) {
        if (expected != null && serverSocket == expected) {
            stopPortal();
        }
    }

    public synchronized void stopPortal() {
        boolean wasRunning = running;
        running = false;
        sessionToken = null;
        boundPort = -1;

        if (wifiBridge != null) {
            wifiBridge.release();
        }

        ServerSocket sock = serverSocket;
        serverSocket = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }

        // Close all active client sockets cleanly so stalled connections cannot linger
        List<Socket> toClose;
        synchronized (activeSockets) {
            toClose = new ArrayList<>(activeSockets);
            activeSockets.clear();
        }
        for (Socket s : toClose) {
            closeQuietly(s);
        }

        if (wasRunning) {
            notifyListeners();
        }
    }

    public synchronized boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    public synchronized int getPort() {
        return boundPort;
    }

    public synchronized String getToken() {
        return sessionToken;
    }

    public synchronized long getRemainingIdleSeconds() {
        if (!isRunning()) return 0L;
        long elapsed = Math.max(0L, System.currentTimeMillis() - lastActivityMs);
        return Math.max(0L, (AUTO_STOP_IDLE_MS - elapsed) / 1000L);
    }

    public synchronized String getShareUrl() {
        if (!isRunning() || sessionToken == null || boundPort <= 0) return null;
        return "http://" + getLocalIpAddress() + ":" + boundPort + "/?t=" + sessionToken;
    }

    public boolean hasWifiLanIp() {
        String ip = getLocalIpAddress();
        return ip != null && !"127.0.0.1".equals(ip);
    }

    /** Returns the off-UI-thread cached LAN IPv4 address (never enumerates NetworkInterfaces on UI). */
    public String getLocalIpAddress() {
        String ip = cachedLanIp;
        return (ip != null && !ip.isEmpty()) ? ip : "127.0.0.1";
    }

    private boolean refreshCachedLanIp() {
        String resolved = resolveLocalIpAddress();
        String prev = cachedLanIp;
        cachedLanIp = resolved;
        return !resolved.equals(prev);
    }

    /** Discovers the active IPv4 WLAN/LAN address off the UI thread, rejecting cellular/VPN/BT/p2p. */
    private static String resolveLocalIpAddress() {
        String bestIp = null;
        int bestScore = 0; // Require strictly positive score (> 0)
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return "127.0.0.1";
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                String ifName = nif.getName();

                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
                        continue;
                    }

                    int score = scoreInterfaceForLan(ifName, addr.isSiteLocalAddress());
                    if (score > bestScore) {
                        bestScore = score;
                        bestIp = addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return bestIp != null ? bestIp : "127.0.0.1";
    }

    private ServerSocket bindServerSocket() {
        if (loopbackTestMode) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress("127.0.0.1", 0));
                return s;
            } catch (IOException ignored) {
                return null;
            }
        }
        try {
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(DEFAULT_PORT));
            return s;
        } catch (IOException busy) {
            try {
                ServerSocket fallback = new ServerSocket();
                fallback.setReuseAddress(true);
                fallback.bind(new InetSocketAddress(0));
                return fallback;
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    // ------------------------------------------------------------------ Wear OS Wi-Fi Keep-Awake

    /** Inner bridge keeps Android ConnectivityManager callback types off LocalWifiPortalServer's header. */
    private final class WifiNetworkBridge {
        private ConnectivityManager cm;
        private ConnectivityManager.NetworkCallback callback;

        synchronized void requestWifi(Context ctx) {
            release();
            if (ctx == null) return;
            try {
                cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return;
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build();
                final ConnectivityManager mgr = cm;
                callback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        LinkProperties lp = null;
                        try {
                            lp = mgr.getLinkProperties(network);
                        } catch (SecurityException ignored) {
                        } catch (RuntimeException ignored) {
                        }
                        updateIpFromLinkProperties(lp);
                        notifyListeners();
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                        boolean changed = updateIpFromLinkProperties(linkProperties);
                        if (changed) {
                            notifyListeners();
                        }
                    }

                    @Override
                    public void onLost(Network network) {
                        refreshCachedLanIp();
                        notifyListeners();
                    }
                };
                cm.requestNetwork(req, callback);
            } catch (SecurityException ignored) {
                callback = null;
            } catch (RuntimeException ignored) {
                callback = null;
            }
        }

        synchronized void release() {
            if (cm != null && callback != null) {
                try {
                    cm.unregisterNetworkCallback(callback);
                } catch (SecurityException ignored) {
                } catch (RuntimeException ignored) {
                }
            }
            callback = null;
            cm = null;
        }

        private boolean updateIpFromLinkProperties(LinkProperties lp) {
            String ip = extractIpv4FromLinkProperties(lp);
            if (ip == null) {
                ip = resolveLocalIpAddress();
            }
            String prev = cachedLanIp;
            cachedLanIp = ip;
            return !ip.equals(prev);
        }

        private String extractIpv4FromLinkProperties(LinkProperties lp) {
            if (lp == null) return null;
            String ifName = lp.getInterfaceName();
            String bestIp = null;
            int bestScore = 0;
            try {
                List<LinkAddress> addrs = lp.getLinkAddresses();
                if (addrs == null) return null;
                for (LinkAddress la : addrs) {
                    if (la == null) continue;
                    InetAddress addr = la.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    int score = (ifName != null && !ifName.isEmpty())
                            ? scoreInterfaceForLan(ifName, addr.isSiteLocalAddress())
                            : (addr.isSiteLocalAddress() ? 130 : 100);
                    if (score > bestScore) {
                        bestScore = score;
                        bestIp = addr.getHostAddress();
                    }
                }
            } catch (RuntimeException ignored) {
            }
            return bestIp;
        }
    }

    // ------------------------------------------------------------------ HTTP/1.1 Server Loop

    private void runAcceptLoop(ServerSocket sock, String activeToken, ThreadPoolExecutor pool) {
        while (running && !sock.isClosed() && serverSocket == sock) {
            if (System.currentTimeMillis() - lastActivityMs >= AUTO_STOP_IDLE_MS) {
                stopPortalIfCurrent(sock);
                return;
            }
            try {
                Socket client = sock.accept();
                if (!running || serverSocket != sock) {
                    closeQuietly(client);
                    return;
                }
                activeSockets.add(client);
                try {
                    pool.execute(() -> handleClient(client, activeToken));
                } catch (RejectedExecutionException overflow) {
                    activeSockets.remove(client);
                    rejectBusyClient(client);
                }
            } catch (SocketTimeoutException timeout) {
                // Loop back to check inactivity auto-stop threshold
            } catch (IOException closedOrErr) {
                if (!running || sock.isClosed() || serverSocket != sock) break;
            }
        }
    }

    private static void rejectBusyClient(Socket client) {
        try (Socket s = client) {
            s.setSoTimeout(500);
            OutputStream out = s.getOutputStream();
            String resp = "HTTP/1.1 503 Service Unavailable\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: 23\r\n"
                    + "Connection: close\r\n\r\n"
                    + "503 Service Unavailable";
            out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleClient(Socket client, String activeToken) {
        try (Socket s = client) {
            s.setSoTimeout(CLIENT_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());

            String requestLine = readHttpLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "400 Bad Request", false);
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];
            boolean isHead = "HEAD".equals(method);

            Map<String, String> headers = new HashMap<>();
            int headerBytes = requestLine.length();
            while (headerBytes < MAX_HEADER_BYTES) {
                String line = readHttpLine(in);
                if (line == null || line.isEmpty()) break;
                headerBytes += line.length();
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            if (!"GET".equals(method) && !isHead) {
                sendText(out, 405, "Method Not Allowed", "text/plain; charset=utf-8",
                        "405 Method Not Allowed", isHead);
                return;
            }

            if (!isValidTokenRequest(target, activeToken)) {
                sendText(out, 403, "Forbidden", "text/html; charset=utf-8",
                        "<!doctype html><html><body style='background:#000;color:#f2f6fa;font-family:-apple-system,sans-serif;padding:32px'>"
                                + "<h2>403 Forbidden</h2>"
                                + "<p>Missing or expired watch transfer token. Scan the QR code on your watch.</p>"
                                + "</body></html>",
                        isHead);
                return;
            }

            // Authenticated request resets the 10-minute auto-stop timer
            lastActivityMs = System.currentTimeMillis();

            String path = extractPath(target);
            boolean forceDownload = hasQueryFlag(target, "dl", "1");

            if ("/".equals(path) || "/index.html".equals(path)) {
                String html = buildSafariPortalHtml(activeToken);
                sendText(out, 200, "OK", "text/html; charset=utf-8", html, isHead);
                return;
            }

            if (path.startsWith("/workout/")) {
                handleWorkoutRoute(out, path.substring("/workout/".length()), isHead);
                return;
            }

            if (path.startsWith("/memo/")) {
                handleMemoRoute(out, path.substring("/memo/".length()), headers.get("range"),
                        forceDownload, isHead);
                return;
            }

            sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "404 Not Found", isHead);
        } catch (IOException ignored) {
        } finally {
            activeSockets.remove(client);
            closeQuietly(client);
        }
    }

    private List<FitnessTrackerEngine.WorkoutRecord> loadWorkoutsForPortal() {
        if (appCtx != null) {
            return FitnessTrackerEngine.get(appCtx).listWorkouts();
        }
        File workoutsDir = new File(getFilesDir(), "workouts");
        File[] files = workoutsDir.listFiles();
        if (files == null) return Collections.emptyList();
        List<FitnessTrackerEngine.WorkoutRecord> list = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".json")) continue;
            try {
                byte[] raw = Files.readAllBytes(f.toPath());
                FitnessTrackerEngine.WorkoutRecord rec =
                        FitnessTrackerEngine.workoutFromJson(new String(raw, StandardCharsets.UTF_8));
                if (rec != null) list.add(rec);
            } catch (IOException ignored) {
            }
        }
        list.sort(Comparator.comparingLong((FitnessTrackerEngine.WorkoutRecord w) -> w.startMs).reversed());
        return list;
    }

    private FitnessTrackerEngine.WorkoutRecord findWorkoutForPortal(String safeId) {
        if (appCtx != null) {
            return FitnessTrackerEngine.get(appCtx).findWorkoutById(safeId);
        }
        File workoutsDir = new File(getFilesDir(), "workouts");
        File jf = new File(workoutsDir, safeId + ".json");
        if (!isContainedFile(workoutsDir, jf)) return null;
        try {
            byte[] raw = Files.readAllBytes(jf.toPath());
            return FitnessTrackerEngine.workoutFromJson(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    private File getWorkoutsDirForPortal() {
        if (appCtx != null) {
            return FitnessTrackerEngine.get(appCtx).getWorkoutsDir();
        }
        return new File(getFilesDir(), "workouts");
    }

    private void handleWorkoutRoute(OutputStream out, String tail, boolean isHead) throws IOException {
        boolean isGpx = tail.endsWith(".gpx");
        boolean isCsv = tail.endsWith(".csv");
        if (!isGpx && !isCsv) {
            sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "404 Not Found", isHead);
            return;
        }
        String rawId = tail.substring(0, tail.length() - 4);
        String safeId = sanitizeFilename(rawId);
        if (safeId == null) {
            sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid workout ID", isHead);
            return;
        }

        FitnessTrackerEngine.WorkoutRecord rec = findWorkoutForPortal(safeId);
        if (rec == null) {
            // Fallback: serve persisted .gpx file directly if present
            if (isGpx) {
                File workoutsDir = getWorkoutsDirForPortal();
                File gpxFile = new File(workoutsDir, safeId + ".gpx");
                if (isContainedFile(workoutsDir, gpxFile)) {
                    byte[] raw = Files.readAllBytes(gpxFile.toPath());
                    sendBytes(out, 200, "OK", "application/gpx+xml; charset=utf-8",
                            "attachment; filename=\"" + safeId + ".gpx\"", raw, isHead);
                    return;
                }
            }
            sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "Workout not found", isHead);
            return;
        }

        if (isGpx) {
            byte[] data = FitnessTrackerEngine.toGpx(rec).getBytes(StandardCharsets.UTF_8);
            sendBytes(out, 200, "OK", "application/gpx+xml; charset=utf-8",
                    "attachment; filename=\"" + safeId + ".gpx\"", data, isHead);
        } else {
            byte[] data = FitnessTrackerEngine.toCsv(rec).getBytes(StandardCharsets.UTF_8);
            sendBytes(out, 200, "OK", "text/csv; charset=utf-8",
                    "attachment; filename=\"" + safeId + ".csv\"", data, isHead);
        }
    }

    private void handleMemoRoute(OutputStream out, String rawName, String rangeHeader,
                                 boolean forceDownload, boolean isHead) throws IOException {
        String safeName = sanitizeFilename(rawName);
        if (safeName == null || isInternalOrTempMemoFile(safeName)) {
            sendText(out, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid filename", isHead);
            return;
        }

        File memosDir = new File(getFilesDir(), "memos");
        File target = new File(memosDir, safeName);
        if (!isContainedFile(memosDir, target) || target.length() <= 0L) {
            sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "Memo not found", isHead);
            return;
        }

        String contentType = mimeTypeForFilename(safeName);
        boolean isAudio = contentType.startsWith("audio/");
        String disposition = (forceDownload || !isAudio)
                ? "attachment; filename=\"" + safeName + "\""
                : "inline; filename=\"" + safeName + "\"";

        streamFileWithRange(out, target, contentType, disposition, rangeHeader, isHead);
    }

    private static boolean isContainedFile(File dir, File file) {
        if (!dir.exists() || !file.exists() || !file.isFile()) return false;
        try {
            String dirCanon = dir.getCanonicalPath();
            String fileCanon = file.getCanonicalPath();
            return fileCanon.startsWith(dirCanon + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static String mimeTypeForFilename(String name) {
        String low = name.toLowerCase(Locale.US);
        if (low.endsWith(".m4a")) return "audio/mp4";
        if (low.endsWith(".aac")) return "audio/aac";
        if (low.endsWith(".wav")) return "audio/wav";
        if (low.endsWith(".txt") || low.endsWith(".md")) return "text/plain; charset=utf-8";
        if (low.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------ Safari HTML5 Portal

    private String buildSafariPortalHtml(String token) {
        List<FitnessTrackerEngine.WorkoutRecord> workouts = loadWorkoutsForPortal();
        File memosDir = new File(getFilesDir(), "memos");

        List<File> audioFiles = new ArrayList<>();
        List<File> docFiles = new ArrayList<>();
        if (memosDir.exists() && memosDir.isDirectory()) {
            File[] listed = memosDir.listFiles();
            if (listed != null) {
                Arrays.sort(listed, Comparator.comparingLong(File::lastModified).reversed());
                for (File f : listed) {
                    if (!f.isFile() || f.length() <= 0L) continue;
                    String safe = sanitizeFilename(f.getName());
                    if (safe == null || isInternalOrTempMemoFile(safe)) continue;
                    String low = safe.toLowerCase(Locale.US);
                    if (low.endsWith(".m4a") || low.endsWith(".aac") || low.endsWith(".wav")) {
                        audioFiles.add(f);
                    } else if (low.endsWith(".txt") || low.endsWith(".md") || low.endsWith(".json")) {
                        docFiles.add(f);
                    }
                }
            }
        }

        SimpleDateFormat humanDate = new SimpleDateFormat("MMM d, HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!doctype html>\n<html lang=\"en\">\n<head>\n");
        sb.append("<meta charset=\"utf-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">\n");
        sb.append("<meta name=\"apple-mobile-web-app-capable\" content=\"yes\">\n");
        sb.append("<title>iWear Link Pro — Watch Transfer</title>\n");
        sb.append("<style>");
        sb.append(":root{color-scheme:dark;--bg:#000;--card:#121821;--hi:#1c2736;--line:#263547;"
                + "--txt:#f2f6fa;--mut:#8ea1b5;--cyan:#38bdf8;--em:#34d399;--cor:#ef4444;--amb:#f59e0b;}"
                + "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--txt);"
                + "font-family:-apple-system,BlinkMacSystemFont,'SF Pro Display',sans-serif;"
                + "padding:20px 16px 48px;max-width:680px;margin-inline:auto;line-height:1.45;}"
                + ".hdr{display:flex;flex-direction:column;gap:6px;margin-bottom:20px;}"
                + ".title{font-size:24px;font-weight:700;letter-spacing:-0.02em;margin:0;}"
                + ".pill{display:inline-flex;align-items:center;gap:6px;font-size:12px;font-weight:600;"
                + "color:var(--em);background:#0d231d;border:1px solid #1b4b3d;border-radius:999px;"
                + "padding:4px 10px;width:fit-content;}"
                + "h2{font-size:14px;text-transform:uppercase;letter-spacing:0.06em;color:var(--mut);"
                + "margin:24px 0 10px;}"
                + ".card{background:var(--card);border:1px solid var(--line);border-radius:16px;"
                + "padding:14px 16px;margin-bottom:12px;}"
                + ".row{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap;}"
                + ".tag{font-size:12px;font-weight:700;color:#061018;background:var(--cyan);"
                + "border-radius:999px;padding:3px 10px;}"
                + ".meta{font-size:13px;color:var(--mut);margin:8px 0 12px;display:flex;gap:14px;flex-wrap:wrap;}"
                + ".meta b{color:var(--txt);font-weight:600;}"
                + ".btns{display:flex;gap:10px;flex-wrap:wrap;}"
                + ".btn{display:inline-block;text-decoration:none;font-size:14px;font-weight:600;"
                + "padding:10px 14px;border-radius:12px;background:var(--cyan);color:#061018;}"
                + ".btn.sec{background:var(--hi);color:var(--txt);border:1px solid var(--line);}"
                + ".btn.em{background:var(--em);color:#061018;}"
                + "audio{width:100%;margin:10px 0;border-radius:10px;}"
                + "pre{background:#090d12;border:1px solid var(--line);border-radius:10px;padding:10px;"
                + "overflow-x:auto;font-size:12px;color:#d6e2ee;max-height:220px;white-space:pre-wrap;}"
                + ".empty{color:var(--mut);font-size:14px;padding:18px;text-align:center;"
                + "background:var(--card);border:1px dashed var(--line);border-radius:16px;}"
                + ".foot{margin-top:28px;font-size:12px;color:var(--mut);text-align:center;}");
        sb.append("</style>\n</head>\n<body>\n");

        sb.append("<div class=\"hdr\">");
        sb.append("<span class=\"pill\">● 100% Local Wi-Fi · Zero Cloud</span>");
        sb.append("<h1 class=\"title\">iWear Link Pro — Watch Transfer</h1>");
        sb.append("<div style=\"font-size:13px;color:var(--mut)\">Direct watch-to-iPhone Safari download · Auto-closes after 10 min idle</div>");
        sb.append("</div>\n");

        // Section 1: Workouts
        sb.append("<h2>Workouts (").append(workouts.size()).append(")</h2>\n");
        if (workouts.isEmpty()) {
            sb.append("<div class=\"empty\">No saved workouts on watch yet. Start a workout or tap Add Demo on your watch.</div>\n");
        } else {
            for (FitnessTrackerEngine.WorkoutRecord w : workouts) {
                String encId = percentEncodePathSegment(w.id);
                String km = String.format(Locale.US, "%.2f km", w.distanceM / 1000.0);
                String dur = FitnessTrackerEngine.formatDuration(w.durationMs());
                String pace = FitnessTrackerEngine.formatPacePerKm(w.distanceM, w.durationMs());
                String when = humanDate.format(new Date(w.startMs));

                sb.append("<div class=\"card\">");
                sb.append("<div class=\"row\"><span class=\"tag\">").append(escapeHtml(w.type))
                        .append("</span><span style=\"font-size:13px;color:var(--mut)\">")
                        .append(escapeHtml(when)).append("</span></div>");
                sb.append("<div class=\"meta\">");
                sb.append("<span>Duration <b>").append(dur).append("</b></span>");
                sb.append("<span>Dist <b>").append(km).append("</b></span>");
                sb.append("<span>Pace <b>").append(escapeHtml(pace)).append("</b></span>");
                sb.append("<span>Avg HR <b>").append(w.avgHr > 0 ? w.avgHr + " bpm" : "--").append("</b></span>");
                sb.append("<span>Steps <b>").append(w.steps).append("</b></span>");
                sb.append("</div>");
                sb.append("<div class=\"btns\">");
                sb.append("<a class=\"btn\" href=\"/workout/").append(encId)
                        .append(".gpx?t=").append(token).append("\">Download GPX</a>");
                sb.append("<a class=\"btn sec\" href=\"/workout/").append(encId)
                        .append(".csv?t=").append(token).append("\">Download CSV</a>");
                sb.append("</div></div>\n");
            }
            sb.append("<div style=\"font-size:12px;color:var(--mut);margin-top:4px\">"
                    + "Tip: In iPhone Safari, tap Download GPX → Save to Files, or import into Apple Health via HealthFit / Shortcuts."
                    + "</div>\n");
        }

        // Section 2: Voice Memos & Checklists
        int memoTotal = audioFiles.size() + docFiles.size();
        sb.append("<h2>Voice Memos &amp; Checklists (").append(memoTotal).append(")</h2>\n");
        if (memoTotal == 0) {
            sb.append("<div class=\"empty\">No voice memos or checklists in watch storage yet.</div>\n");
        } else {
            for (File f : audioFiles) {
                String name = f.getName();
                String enc = percentEncodePathSegment(name);
                long kb = Math.max(1L, (f.length() + 1023L) / 1024L);
                String when = humanDate.format(new Date(f.lastModified()));
                int dotIdx = name.lastIndexOf('.');
                String ext = (dotIdx >= 0 && dotIdx + 1 < name.length())
                        ? name.substring(dotIdx + 1).toLowerCase(Locale.US)
                        : "audio";

                sb.append("<div class=\"card\">");
                sb.append("<div class=\"row\"><b>").append(escapeHtml(name))
                        .append("</b><span style=\"font-size:12px;color:var(--mut)\">")
                        .append(kb).append(" KB · ").append(escapeHtml(when)).append("</span></div>");
                sb.append("<audio controls preload=\"metadata\" src=\"/memo/").append(enc)
                        .append("?t=").append(token).append("\"></audio>");
                sb.append("<div class=\"btns\"><a class=\"btn em\" href=\"/memo/").append(enc)
                        .append("?t=").append(token).append("&amp;dl=1\">Download .")
                        .append(escapeHtml(ext)).append("</a></div>");
                sb.append("</div>\n");
            }
            for (File f : docFiles) {
                String name = f.getName();
                String enc = percentEncodePathSegment(name);
                long kb = Math.max(1L, (f.length() + 1023L) / 1024L);
                sb.append("<div class=\"card\">");
                sb.append("<div class=\"row\"><b>").append(escapeHtml(name))
                        .append("</b><span style=\"font-size:12px;color:var(--mut)\">")
                        .append(kb).append(" KB</span></div>");
                if (name.toLowerCase(Locale.US).endsWith(".txt")
                        || name.toLowerCase(Locale.US).endsWith(".md")) {
                    String preview = readSmallPreview(f, 4096);
                    if (preview != null && !preview.isEmpty()) {
                        sb.append("<pre>").append(escapeHtml(preview)).append("</pre>");
                    }
                }
                sb.append("<div class=\"btns\" style=\"margin-top:10px\"><a class=\"btn sec\" href=\"/memo/")
                        .append(enc).append("?t=").append(token).append("&amp;dl=1\">Download ")
                        .append(escapeHtml(name)).append("</a></div>");
                sb.append("</div>\n");
            }
        }

        sb.append("<div class=\"foot\">iWear Link Pro · Private On-Device Wi-Fi Bridge</div>\n");
        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    private static String readSmallPreview(File f, int maxBytes) {
        try {
            long len = Math.min(f.length(), maxBytes);
            if (len <= 0) return "";
            byte[] buf = new byte[(int) len];
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.readFully(buf);
            }
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ HTTP Wire Helpers

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') {
                buf.write(b);
                if (buf.size() > 4096) break;
            }
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void sendText(OutputStream out, int code, String reason,
                                 String contentType, String body, boolean isHead) throws IOException {
        sendBytes(out, code, reason, contentType, null, body.getBytes(StandardCharsets.UTF_8), isHead);
    }

    private static void sendBytes(OutputStream out, int code, String reason,
                                  String contentType, String contentDisposition,
                                  byte[] body, boolean isHead) throws IOException {
        StringBuilder hdr = new StringBuilder(256);
        hdr.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        if (contentDisposition != null) {
            hdr.append("Content-Disposition: ").append(contentDisposition).append("\r\n");
        }
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("X-Content-Type-Options: nosniff\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!isHead && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void streamFileWithRange(OutputStream out, File file, String contentType,
                                            String contentDisposition, String rangeHeader,
                                            boolean isHead) throws IOException {
        long fileLen = file.length();
        long start = 0L;
        long end = fileLen > 0 ? fileLen - 1L : 0L;
        boolean partial = false;

        if (fileLen > 0 && rangeHeader != null) {
            String trimmedRange = rangeHeader.trim();
            if (trimmedRange.length() >= 6
                    && trimmedRange.regionMatches(true, 0, "bytes=", 0, 6)) {
                String spec = trimmedRange.substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    try {
                        String sPart = spec.substring(0, dash).trim();
                        String ePart = spec.substring(dash + 1).trim();
                        if (!sPart.isEmpty()) {
                            start = Long.parseLong(sPart);
                            end = ePart.isEmpty() ? fileLen - 1L : Math.min(fileLen - 1L, Long.parseLong(ePart));
                            partial = true;
                        } else if (!ePart.isEmpty()) {
                            long suffix = Long.parseLong(ePart);
                            start = Math.max(0L, fileLen - suffix);
                            end = fileLen - 1L;
                            partial = true;
                        }
                    } catch (NumberFormatException ignored) {
                        partial = false;
                    }
                }
                if (partial && (start < 0 || start >= fileLen || end < start)) {
                    String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                            + "Content-Range: bytes */" + fileLen + "\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    return;
                }
            }
        }

        long contentLen = fileLen == 0 ? 0L : (end - start + 1L);
        StringBuilder hdr = new StringBuilder(320);
        if (partial) {
            hdr.append("HTTP/1.1 206 Partial Content\r\n");
            hdr.append("Content-Range: bytes ").append(start).append('-')
                    .append(end).append('/').append(fileLen).append("\r\n");
        } else {
            hdr.append("HTTP/1.1 200 OK\r\n");
        }
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(contentLen).append("\r\n");
        if (contentDisposition != null) {
            hdr.append("Content-Disposition: ").append(contentDisposition).append("\r\n");
        }
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));

        if (!isHead && contentLen > 0) {
            byte[] buf = new byte[16_384];
            long remaining = contentLen;
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(start);
                while (remaining > 0) {
                    int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            }
        }
        out.flush();
    }

    private static String extractPath(String target) {
        int q = target.indexOf('?');
        String p = q >= 0 ? target.substring(0, q) : target;
        int h = p.indexOf('#');
        return h >= 0 ? p.substring(0, h) : p;
    }

    private static boolean hasQueryFlag(String target, String key, String value) {
        String clean = target;
        int hash = clean.indexOf('#');
        if (hash >= 0) clean = clean.substring(0, hash);
        int q = clean.indexOf('?');
        if (q < 0) return false;
        String query = clean.substring(q + 1);
        for (String pair : query.split("&")) {
            if ((key + "=" + value).equals(pair)) return true;
        }
        return false;
    }

    private static String percentEncodePathSegment(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 8);
        for (byte b : bytes) {
            int c = b & 0xFF;
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (safe) {
                sb.append((char) c);
            } else {
                sb.append(String.format(Locale.US, "%%%02X", c));
            }
        }
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':  sb.append("&amp;"); break;
                case '<':  sb.append("&lt;"); break;
                case '>':  sb.append("&gt;"); break;
                case '"':  sb.append("&quot;"); break;
                case '\'': sb.append("&#39;"); break;
                default:   sb.append(c); break;
            }
        }
        return sb.toString();
    }
}
