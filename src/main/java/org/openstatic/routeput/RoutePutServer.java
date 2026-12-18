package org.openstatic.routeput;

import org.json.*;
import org.openstatic.routeput.client.RoutePutClient;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

import java.util.ArrayList;
import java.util.Date;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.EnumSet;
import java.util.Iterator;
import java.text.SimpleDateFormat;

import javax.servlet.DispatcherType;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.AbstractConnector;
import org.eclipse.jetty.io.ConnectionStatistics;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.servlet.ServletContextHandler;

public class RoutePutServer implements Runnable
{
    private Server httpServer;
    // Mutated from Jetty, ping-sweep and channel-tracker threads; must stay concurrent.
    protected ConcurrentHashMap<String, RoutePutServerWebsocket> sessions;
    protected JSONObject settings;
    protected static RoutePutServer instance;
    private Thread mainThread;
    private boolean keep_running;
    public RoutePutChannel routeputDebug;
    public File channelRoot;
    private SimpleDateFormat dateFormat;
    protected ApiServlet apiServlet;
    // Timestamp-based so the sync interval can exceed the 60s tick cycle.
    private long lastMemberSyncAt;
    // Raw byte counters across every Jetty connector (HTTP + websocket).
    private ConnectionStatistics connectionStats;
    private long lastRxBytes;
    private long lastTxBytes;
    private long totalRxBytes;
    private long totalTxBytes;
    private long rxBytesPerSecond;
    private long txBytesPerSecond;
    // Disk use of blob/ and channel/, refreshed off-thread every DISK_SCAN_INTERVAL_MS.
    private static final long DISK_SCAN_INTERVAL_MS = 60000L;
    private final AtomicBoolean diskScanRunning = new AtomicBoolean(false);
    private volatile long lastDiskScanAt;
    private volatile long diskScannedAt;
    private volatile long blobDiskBytes;
    private volatile long channelDiskBytes;
    private volatile long diskFreeBytes = -1;

    public static class HeaderAddingFilter implements Filter
    {
        public HeaderAddingFilter() {}
        
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
                if (response instanceof HttpServletResponse)
                {
                    HttpServletResponse httpResponse = (HttpServletResponse) response;
                    httpResponse.addHeader("Server", "Routeput " + BuildInfo.VERSION);
                }
                chain.doFilter(request, response);
        }

        @Override
        public void init(FilterConfig arg0) throws ServletException {

        }

        @Override
        public void destroy() {}
    }

    
    public static synchronized String generateBigAlphaKey(int key_length)
    {
        try
        {
            // make sure we never get the same millis!
            Thread.sleep(1);
        } catch (Exception e) {}
        Random n = new Random(System.currentTimeMillis());
        String alpha = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
        StringBuffer return_key = new StringBuffer();
        for (int i = 0; i < key_length; i++)
        {
            return_key.append(alpha.charAt(n.nextInt(alpha.length())));
        }
        String randKey = return_key.toString();
        //System.err.println("Generated Rule ID: " + randKey);
        return randKey;
    }
    
    public RoutePutServer(JSONObject settings)
    {
        this.dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        RoutePutServer.instance = this;
        this.settings = settings;
        this.channelRoot = new File(settings.optString("channelStorageRoot", "./channel/"));

        BLOBManager.init(this.settings);
        RoutePutChannel.setChannelStorageTimeout(this.settings.optLong("channelStorageTimeout", 30L * 24L * 60L * 60L));
        RoutePutChannel.setChannelRoot(this.channelRoot);

        if (this.settings.has("hostname"))
        {
            RoutePutChannel.setHostname(this.settings.getString("hostname"));
        }

        this.routeputDebug = RoutePutChannel.getChannel("routeputDebug");
        // Don't leak secrets into the debug channel's public properties.
        this.routeputDebug.mergeProperties(this.redactedSettings());
        this.routeputDebug.setPermanent(true);
        // adminPassword in routeput.json is authoritative for routeputDebug: setting it here
        // (even to null/empty) also clears any stale password left in secureProperties.json.
        String adminPassword = this.settings.optString("adminPassword", null);
        this.routeputDebug.setChannelPassword(adminPassword);
        this.routeputDebug.addMessageListener(new RoutePutMessageListener(){

            @Override
            public void onMessage(RoutePutSession session, RoutePutMessage message) {
                String msgType = message.getType();
                if (msgType != null)
                {
                    if (msgType.equals(RoutePutMessage.TYPE_LOG_ERROR) || msgType.equals(RoutePutMessage.TYPE_LOG_INFO) || msgType.equals(RoutePutMessage.TYPE_LOG_WARNING))
                    {
                        String text = message.optString("text","");
                        System.err.println("<" + RoutePutServer.this.dateFormat.format(new Date()) + "> " + msgType.toUpperCase() + " " + text);
                    }
                }
            }
            
        });
        this.sessions = new ConcurrentHashMap<String, RoutePutServerWebsocket>();
        httpServer = new Server(settings.optInt("port", 6144));
        // Measure total bytes in/out at the connection level so all traffic is counted.
        this.connectionStats = new ConnectionStatistics();
        for (Connector c : httpServer.getConnectors())
        {
            c.addBean(this.connectionStats);
        }
        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.addFilter(HeaderAddingFilter.class, "/*", EnumSet.of(DispatcherType.REQUEST));
        context.setContextPath("/");
        context.addServlet(ApiServlet.class, settings.optString("apiMountPath", "/api/*"));
        context.addServlet(EventsWebSocketServlet.class, settings.optString("websocketMountPath", "/channel/*"));
        context.addServlet(InterfaceServlet.class, "/*");
        httpServer.setHandler(context);
        this.mainThread = new Thread(this);
        this.mainThread.setDaemon(true);
        this.mainThread.start();
        Runtime.getRuntime().addShutdownHook(new Thread() 
        { 
            public void run() 
            { 
                RoutePutServer.instance.keep_running = false;
            } 
        });
    }
    
    // Copy of the settings safe to log or publish: drops any key that looks like a credential
    // (adminPassword today), so a secret added to routeput.json later can't leak by default.
    protected JSONObject redactedSettings()
    {
        JSONObject copy = new JSONObject(this.settings.toString());
        for (String key : new ArrayList<String>(copy.keySet()))
        {
            String lc = key.toLowerCase();
            if (lc.contains("password") || lc.contains("secret") || lc.contains("token"))
                copy.remove(key);
        }
        return copy;
    }

    public void run()
    {
        logIt("Startup complete, Configuration " + this.redactedSettings().toString());
        this.keep_running = true;
        int tick = 0;
        while(this.keep_running)
        {
            try
            {
                everySecond(tick);
                tick++;
                if (tick >= 60) tick = 0;
                Thread.sleep(1000);
            } catch (Exception e) {
                logError(e);
            }
        }
    }
    
    public void everySecond(int tick) throws Exception
    {
        this.sampleNetworkStats();
        if ((System.currentTimeMillis() - this.lastDiskScanAt) >= DISK_SCAN_INTERVAL_MS)
        {
            this.startDiskScan();
        }
        if (this.routeputDebug != null)
        {
            RoutePutMessage jo = new RoutePutMessage();
            jo.put("channelStats", this.channelStats());
            jo.put("networkStats", this.networkStats());
            JSONObject diskStats = this.diskStats();
            if (diskStats != null)
                jo.put("diskStats", diskStats);
            jo.setChannel(this.routeputDebug);
            jo.setLogged(false);
            this.routeputDebug.onMessage(null, jo);
        } else {
            System.err.println("routeputDebug is null");
        }
        if (tick % 20 == 0)
        {
            if (settings.optBoolean("logPings", false))
            {
                logIt("ping/pong sweep triggered");
            }
            // On this thread, not a parallel stream: a timed-out ping disconnects and takes channel
            // locks, which must never happen on shared pool workers that lock holders may wait on.
            RoutePutServer.this.sessions.values().forEach((s) -> {
                if (s instanceof RoutePutServerWebsocket)
                {
                    RoutePutServerWebsocket sws = (RoutePutServerWebsocket) s;
                    // One bad session must not skip pings (and timeouts) for every session after it.
                    try
                    {
                        sws.ping();
                    } catch (Exception e) {
                        logError("ping " + sws.getConnectionId(), e);
                    }
                }
            });
        }
        int memberSyncSecs = settings.optInt("memberSyncSecs", 300);
        if (memberSyncSecs > 0 && (System.currentTimeMillis() - this.lastMemberSyncAt) >= (memberSyncSecs * 1000L))
        {
            // Re-advertise channel rosters so an observer whose peer reconnected under a new
            // id (or whose leave it missed) prunes the stale member without reconnecting.
            this.lastMemberSyncAt = System.currentTimeMillis();
            RoutePutChannel.syncAllChannelMembers();
        }
        if (tick == 0)
        {
            BLOBManager.sweepStaleBlobs();
        }

        if (this.apiServlet != null)
        {
            this.apiServlet.everySecond();
        }

    }
    
    public void setState(boolean b)
    {
        if (b)
        {
            try
            {
                httpServer.start();
            } catch (Exception e) {
                e.printStackTrace(System.err);
            }
        } else {
            try
            {
                httpServer.stop();
            } catch (Exception e) {
                e.printStackTrace(System.err);
            }
        }
    }
    
    public RoutePutSession findSessionById(String id)
    {
        if (this.sessions.containsKey(id))
        {
            return this.sessions.get(id);
        }
        return null;
    }

    // Convert the running byte totals into a per-second rate once each tick.
    private void sampleNetworkStats()
    {
        long rx = 0;
        long tx = 0;
        // ConnectionStatistics only tallies a connection when it closes, so add the
        // bytes of every still-open connection (long-lived websockets) for a live total.
        if (this.connectionStats != null)
        {
            rx = this.connectionStats.getReceivedBytes();
            tx = this.connectionStats.getSentBytes();
        }
        for (Connector c : httpServer.getConnectors())
        {
            if (c instanceof AbstractConnector)
            {
                for (EndPoint ep : ((AbstractConnector) c).getConnectedEndPoints())
                {
                    Connection conn = ep.getConnection();
                    if (conn != null)
                    {
                        long bi = conn.getBytesIn();
                        long bo = conn.getBytesOut();
                        if (bi > 0) rx += bi;
                        if (bo > 0) tx += bo;
                    }
                }
            }
        }
        this.rxBytesPerSecond = Math.max(0, rx - this.lastRxBytes);
        this.txBytesPerSecond = Math.max(0, tx - this.lastTxBytes);
        this.lastRxBytes = rx;
        this.lastTxBytes = tx;
        this.totalRxBytes = rx;
        this.totalTxBytes = tx;
    }

    public JSONObject networkStats()
    {
        JSONObject jo = new JSONObject();
        jo.put("bytesIn", this.totalRxBytes);
        jo.put("bytesOut", this.totalTxBytes);
        jo.put("rxRate", this.rxBytesPerSecond);
        jo.put("txRate", this.txBytesPerSecond);
        jo.put("uptime", RoutePutMain.getUptime());
        return jo;
    }

    // Last completed disk scan, or null until the first one finishes.
    public JSONObject diskStats()
    {
        if (this.diskScannedAt == 0)
            return null;
        long blob = this.blobDiskBytes;
        long channel = this.channelDiskBytes;
        long free = this.diskFreeBytes;
        JSONObject jo = new JSONObject();
        jo.put("blobBytes", blob);
        jo.put("channelBytes", channel);
        jo.put("totalBytes", blob + channel);
        if (free >= 0)
            jo.put("freeBytes", free);
        jo.put("scannedAt", this.diskScannedAt);
        return jo;
    }

    // Walking large or network-mounted folders can be slow, so it runs on its own thread: never on
    // this tick (pings) or the common pool (channel broadcasts). A round is skipped while one is running.
    private void startDiskScan()
    {
        if (!this.diskScanRunning.compareAndSet(false, true))
            return;
        this.lastDiskScanAt = System.currentTimeMillis();
        try
        {
            Thread scanner = new Thread(() -> {
                try
                {
                    Path blob = rootPath(BLOBManager.getBlobRoot());
                    Path channel = rootPath(this.channelRoot);
                    // Each walk skips the other root if nested inside it, so nothing is counted twice.
                    long blobBytes = directorySize(blob, channel);
                    long channelBytes = (channel != null && channel.equals(blob)) ? 0 : directorySize(channel, blob);
                    this.blobDiskBytes = blobBytes;
                    this.channelDiskBytes = channelBytes;
                    this.diskFreeBytes = usableSpace(blob, channel);
                    this.diskScannedAt = System.currentTimeMillis();
                } catch (Exception e) {
                    logError("disk usage scan", e);
                } finally {
                    this.diskScanRunning.set(false);
                }
            }, "routeput-disk-scan");
            scanner.setDaemon(true);
            scanner.start();
        } catch (Throwable t) {
            // Not worth losing the server loop over; reset so the next interval retries.
            this.diskScanRunning.set(false);
            System.err.println("Disk usage scan could not start: " + t);
        }
    }

    private static Path rootPath(File root)
    {
        if (root == null || !root.isDirectory())
            return null;
        try
        {
            return root.toPath().toRealPath();
        } catch (IOException e) {
            return root.toPath().toAbsolutePath().normalize();
        }
    }

    // Space this process can still write where the roots live (honors quotas and reserved blocks).
    // Roots on different filesystems report the smaller, since whichever fills first is what breaks.
    // -1 if none could be read.
    private static long usableSpace(Path... roots)
    {
        long free = -1;
        for (Path root : roots)
        {
            if (root == null)
                continue;
            try
            {
                long usable = Files.getFileStore(root).getUsableSpace();
                free = (free < 0) ? usable : Math.min(free, usable);
            } catch (IOException | SecurityException e) {}
        }
        return free;
    }

    // Total bytes of regular files under root, skipping the exclude subtree. Symlinks are not followed.
    static long directorySize(final Path root, final Path exclude)
    {
        if (root == null || !Files.isDirectory(root))
            return 0;
        final long[] total = { 0 };
        try
        {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                {
                    if (exclude != null && !dir.equals(root) && dir.equals(exclude))
                        return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                {
                    if (attrs.isRegularFile())
                        total[0] += attrs.size();
                    return FileVisitResult.CONTINUE;
                }

                // Blob sweeps and log cleanup delete files mid-walk; skip them instead of aborting.
                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc)
                {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {}
        return total[0];
    }
    
    public JSONObject channelStats()
    {
        JSONObject jo = new JSONObject();
        for(RoutePutChannel chan : RoutePutChannel.getChannels())
        {
            String dChan = chan.getName();
            JSONObject js = new JSONObject();
            js.put("rx", chan.getMessagesRxPerSecond());
            js.put("tx", chan.getMessagesTxPerSecond());
            js.put("ping", chan.getPingAverage());
            js.put("blobBytes", chan.totalBlobStorageUseBytes());
            js.put("members", chan.memberCount());
            Iterator<RoutePutSession> members = chan.getMembers().iterator();
            while(members.hasNext())
            {
                RoutePutSession member = members.next();
                // Other threads add/remove keys on the live object, so walk a locked copy.
                JSONObject memberProps = member.getPropertiesSnapshot();
                if (memberProps == null)
                    continue;
                Iterator<String> memberPropsKeys = memberProps.keys();
                while (memberPropsKeys.hasNext())
                {
                    String memberPropKey = memberPropsKeys.next();
                    if (memberPropKey.endsWith("_rssi"))
                    {
                        int rssi = memberProps.optInt(memberPropKey,-120);
                        int signal = 0;
                        signal = 120 - Math.abs(rssi);
                        if (signal < 0) signal = 0;
                        if (signal > 100) signal = 100;
                        js.put(memberPropKey.substring(0, memberPropKey.length()-5) + "Signal", signal);
                    }
                }
            }
            if (chan.hasCollector())
                js.put("collector", chan.getCollector().getConnectionId());
            
            jo.put(dChan, js);
        }
        return jo;
    }
    

    public static void logIt(String text)
    {
        log(RoutePutMessage.TYPE_LOG_INFO, text);
    }

    public static void logWarning(String text)
    {
        log(RoutePutMessage.TYPE_LOG_WARNING, text);
    }

    // Guards against re-entrant logging (e.g. the routeputDebug channel failing
    // to write its own log message and then trying to log that failure).
    private static final ThreadLocal<Boolean> IN_LOG = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static void log(String type, String text)
    {
        if (Boolean.TRUE.equals(IN_LOG.get()))
        {
            System.err.println("[log-reentry:" + type + "] " + text);
            return;
        }
        IN_LOG.set(Boolean.TRUE);
        try
        {
            if (RoutePutServer.instance != null)
            {
                if (RoutePutServer.instance.routeputDebug != null)
                {
                    RoutePutMessage l = new RoutePutMessage();
                    l.setType(type);
                    l.setChannel("routeputDebug");
                    l.put("text",  text);
                    RoutePutServer.instance.routeputDebug.onMessage(null, l);
                }
            }
        } finally {
            IN_LOG.set(Boolean.FALSE);
        }
    }

    public static void logError(Exception e)
    {
        logError("NADA", e);
    }
    
    public static void logError(String info, Exception e)
    {
        try
        {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            PrintStream ps = new PrintStream(baos);
            e.printStackTrace(ps);
            String text = "(" +info+ ") Exception - " + e.toString() + "\n" + baos.toString();
            log(RoutePutMessage.TYPE_LOG_ERROR, text);
        } catch (Exception e2) {
            System.err.println("Logging Exception");
            e2.printStackTrace(System.err);
        }
    }

    // A listener that throws must not skip the listeners after it or abort the caller (e.g. a join).
    // Written straight to stderr (same log file): routing it through routeputDebug could re-enter the
    // very listener loop that failed, and some callers hold a channel lock.
    public static void logListenerFailure(Object listener, Exception e)
    {
        System.err.println("Listener " + listener + " threw " + e);
        e.printStackTrace(System.err);
    }
    
    public static JSONObject loadJSONObject(File file)
    {
        try
        {
            // Files are written as UTF-8; decoding byte-by-byte re-encoded non-ASCII on every reload.
            String data = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject props = new JSONObject(data);
            return props;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /* Returns false (and leaves any existing file untouched) if the object could not be written */
    public static boolean saveJSONObject(File file, JSONObject obj)
    {
        if (file == null || obj == null)
            return false;
        Path temp = null;
        try
        {
            // Serialize before touching the file so a failure can never truncate the last good copy.
            byte[] data = obj.toString(2).getBytes(StandardCharsets.UTF_8);
            Path target = file.toPath();
            // java.io's temp file honors the umask (nio's is owner-only), matching what a plain write created.
            temp = File.createTempFile(file.getName(), ".tmp", file.getAbsoluteFile().getParentFile()).toPath();
            Files.write(temp, data);
            if (Files.exists(target))
            {
                // Keep any permissions set on the existing file across the replace.
                try
                {
                    Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target));
                } catch (UnsupportedOperationException | IOException e) {}
            }
            // Swap in whole so a crash mid-write leaves either the old or the new file, never a partial one.
            try
            {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            return true;
        } catch (Exception e) {
            logError(e);
            return false;
        } finally {
            if (temp != null)
            {
                try
                {
                    Files.deleteIfExists(temp);
                } catch (IOException e) {}
            }
        }
    }
    
}
