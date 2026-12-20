package org.openstatic.routeput;

import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Iterator;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.json.JSONArray;
import org.json.JSONObject;
import org.openstatic.routeput.util.JSONTools;
import org.openstatic.routeput.client.RoutePutClient;

public class RoutePutChannel implements RoutePutMessageListener
{
    // Channel/member/listener collections are touched from Jetty, tracker and client threads.
    private static ConcurrentHashMap<String, RoutePutChannel> channels;
    private static Set<RoutePutClient> upstreams = ConcurrentHashMap.newKeySet();

    private static Thread channelTracker = null;
    private static File channelRoot;
    private static LocalDate lastLogCleanupDate;
    // Channel folders untouched this long are destroyed during cleanup. 0 disables.
    private static long channelStorageTimeoutMillis = 30L * 24L * 60L * 60L * 1000L;
    private static String hostname;
    private static String masterConnectionId;

    private PropertyChangeSupport propertyChangeSupport;
    private String name;
    private volatile ChannelLog logWriter;
    // Shared across Jetty, tracker and client threads: write only inside synchronized (properties),
    // and iterate/serialize/persist only via getPropertiesSnapshot().
    private final JSONObject properties;
    private volatile boolean unsavedProperties;
    protected ConcurrentHashMap<String, RoutePutSession> members;
    private long lastAccess;
    private long lastCalcBlobSize;
    private long lastCalcBlobSizeAt;
    private RoutePutSession collector;
    private int messagesTx;
    private int messagesRx;
    private int pingAvg;
    private CopyOnWriteArrayList<RoutePutChannelListener> listeners;
    private CopyOnWriteArrayList<RoutePutMessageListener> messageListeners;
    // Password required to subscribe to this channel. Null/empty = open channel.
    // Stored outside `properties` so it is never broadcast to clients.
    private String channelPassword;
    // True until this channel has been persisted or joined; used to decide whether
    // an incoming password can claim ownership of a fresh channel.
    private boolean newChannel;

    private int msgTxPerSecond;
    private int msgRxPerSecond;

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


    // Get the connection id for this particular environment which might be a server
    // or an implementation of a client connecting to the server.
    public static String getMasterConnectionId()
    {
        RoutePutChannel.initTracker();
        return RoutePutChannel.masterConnectionId;
    }

    public static void setMasterConnectionId(String connectionId)
    {
        RoutePutChannel.initTracker();
        RoutePutChannel.masterConnectionId = connectionId;
    }

    public static RoutePutClient connectUpstream(RoutePutChannel channel, String uri)
    {
        RoutePutChannel.initTracker();
        final RoutePutClient client = new RoutePutClient(channel, uri);
        client.setProperty("upstream", uri);
        client.connect();
        RoutePutChannel.upstreams.add(client);
        return client;
    }

    public static RoutePutClient getUpstream(RoutePutChannel channel)
    {
        return RoutePutChannel.upstreams.stream().filter(c -> c.getDefaultChannel().equals(channel)).findFirst().orElse(null);
    }

    /* Nobody should ever create a RoutePutChannel! it should always be pulled by static method getChannel() */
    private RoutePutChannel(String name)
    {
        this.propertyChangeSupport = new PropertyChangeSupport(this);
        this.msgTxPerSecond = 0;
        this.msgRxPerSecond = 0;
        this.messagesTx = 0;
        this.lastCalcBlobSize = 0;
        this.lastCalcBlobSizeAt = 0;
        this.messagesRx = 0;
        this.pingAvg = 0;
        this.name = name;
        this.lastAccess = System.currentTimeMillis();
        this.members = new ConcurrentHashMap<String, RoutePutSession>();
        this.listeners = new CopyOnWriteArrayList<RoutePutChannelListener>();
        this.messageListeners = new CopyOnWriteArrayList<RoutePutMessageListener>();
        this.collector = null;
        this.unsavedProperties = false;
        this.newChannel = true;
        JSONObject loadedProperties = null;
        File propertiesFile = this.getPropertiesFile();
        if (propertiesFile != null)
        {
            if (propertiesFile.exists())
            {
                loadedProperties = RoutePutServer.loadJSONObject(propertiesFile);
                this.newChannel = false;
            }
        }
        this.properties = (loadedProperties != null) ? loadedProperties : new JSONObject();
        File securePropertiesFile = this.getSecurePropertiesFile();
        if (securePropertiesFile != null && securePropertiesFile.exists())
        {
            JSONObject secure = RoutePutServer.loadJSONObject(securePropertiesFile);
            String pw = secure.optString("channelPassword", null);
            if (pw != null && !pw.isEmpty()) this.channelPassword = pw;
            this.newChannel = false;
        }
        if (this.properties.optBoolean("log", true))
        {
            try
            {
                File channelFolder = this.getChannelFolder();
                if (channelFolder != null)
                {
                    this.logWriter = new ChannelLog(channelFolder);
                }
            } catch (IOException e) {
                System.err.println("Channel log open failed on \"" + this.getName() + "\": " + e);
            }
        }
    }

    /**
     * Provides access to a specific BLOB file within the channel's storage.
     * If the blob doesn't exist locally, it probes other members of the channel and requests it
     * from them if necessary. The first to respond with a copy completes the future.
     *
     * @param name The name of the BLOB file to retrieve.
     * @return A CompletableFuture that will be completed with the BLOBFile once it is available.
     */
    public CompletableFuture<BLOBFile> getBLOB(String name)
    {
        CompletableFuture<BLOBFile> result = new CompletableFuture<BLOBFile>();
        File blobFolder = getBlobFolder();
        if (blobFolder != null)
        {
            BLOBFile bf = new BLOBFile(blobFolder, this.name, name);
            if (bf.exists())
            {
                long blobManagerTimeoutMillis = BLOBManager.getBlobStorageTimeoutMillis();
                // If the BLOB is nearing expiration (less than half of the blobManagerTimeoutMillis left), update its last modified time to extend its validity.
                if (bf.timeTillExpiration() < (blobManagerTimeoutMillis / 2))
                {
                    bf.touch();
                }
                result.complete(bf);
                return result;
            }
        }
        // Not stored locally: ask the other channel members one at a time and complete
        // with the first copy delivered. Sequential on purpose — concurrent fetches of the
        // same name would share and clobber BLOBManager's reassembly buffer.
        ArrayList<RoutePutSession> candidates = new ArrayList<RoutePutSession>();
        for (RoutePutSession member : new ArrayList<RoutePutSession>(this.getMembers()))
        {
            if (member == null || !member.isConnected() || !member.isRootConnection())
                continue;
            candidates.add(member);
        }
        requestBlobFromMember(name, candidates, 0, result);
        return result;
    }

    // Non-blocking walk of the candidate members: request from one, and on failure or a
    // "don't have it" reply fall through to the next, completing `result` with the first
    // copy that lands or null once the list is exhausted.
    private void requestBlobFromMember(final String name, final ArrayList<RoutePutSession> candidates, final int index, final CompletableFuture<BLOBFile> result)
    {
        if (index >= candidates.size())
        {
            result.complete(null);
            return;
        }
        RoutePutSession member = candidates.get(index);
        BLOBManager.requestBlob(member, this, name).whenComplete((got, err) -> {
            if (err == null && got != null && got.exists())
                result.complete(got);
            else
                requestBlobFromMember(name, candidates, index + 1, result);
        });
    }

    /* Disable auto-disposing of channel */
    public void setPermanent(boolean v)
    {
        synchronized (this.properties)
        {
            this.properties.put("permanent", true);
        }
        saveChannelProperties();
    }

    /* will this channel be automatically deleted when idle */
    public boolean isPermanent()
    {
        return this.optBooleanProperty("permanent", false);
    }

    private void saveChannelProperties()
    {
        this.unsavedProperties = true;
    }

    // Clear the flag before snapshotting so a change racing the write is picked up next tick;
    // re-arm it if the write fails so we retry instead of silently losing the change.
    private void persistProperties()
    {
        File propertiesFile = this.getPropertiesFile();
        this.unsavedProperties = false;
        if (propertiesFile != null && !RoutePutServer.saveJSONObject(propertiesFile, this.getPropertiesSnapshot()))
        {
            this.unsavedProperties = true;
        }
    }

    // Keep cached but recalc every 60s
    public long totalBlobStorageUseBytes()
    {
        if (this.lastCalcBlobSizeAt > 0 && (System.currentTimeMillis() - this.lastCalcBlobSizeAt) < 60000)
            return this.lastCalcBlobSize;
        long total = 0;
        File blobFolder = getBlobFolder();
        if (blobFolder != null && blobFolder.exists())
        {
            File[] files = blobFolder.listFiles();
            if (files != null)
            {
                for (File f : files)
                {
                    total += f.length();
                }
            }
        }
        this.lastCalcBlobSize = total;
        this.lastCalcBlobSizeAt = System.currentTimeMillis();
        return total;
    }

    public JSONArray getBlobs()
    {
        JSONArray ja = new JSONArray();
        File blobFolder = getBlobFolder();
        if (blobFolder != null)
        {
            ja = new JSONArray();

            String[] names = blobFolder.list();
            for (int i = 0; i < names.length; i++)
            {
                BLOBFile file = new BLOBFile(blobFolder, this.name, names[i]);
                ja.put(file.toJSONObject());
            }
        }
        return ja;
    }

    /* Returns a java.io.File object representing the channel's blob storage folder */
    public File getBlobFolder()
    {
        File blobRoot = BLOBManager.getBlobRoot();
        if (blobRoot != null)
        {
            File blobFolder = new File(blobRoot, this.name);
            if (!blobFolder.exists())
            {
                blobFolder.mkdir();
            }
            return blobFolder;
        }
        return null;
    }

    /* Returns a java.io.File object representing the channel's property storage file */
    private File getPropertiesFile()
    {
        File channelFolder = this.getChannelFolder();
        if (channelFolder != null)
        {
            File channelPropertiesFile = new File(channelFolder, "properties.json");
            return channelPropertiesFile;
        } else {
            return null;
        }
    }

    /* Returns a java.io.File object representing the channel's secure (never-broadcast) storage file */
    private File getSecurePropertiesFile()
    {
        File channelFolder = this.getChannelFolder();
        if (channelFolder != null)
        {
            return new File(channelFolder, "secureProperties.json");
        } else {
            return null;
        }
    }

    /* Returns a java.io.File object representing the channel's data storage folder */
    private File getChannelFolder()
    {
        if (RoutePutChannel.channelRoot != null)
        {
            if (!RoutePutChannel.channelRoot.exists())
            {
                RoutePutChannel.channelRoot.mkdir();
            }
            File channelFolder = new File(RoutePutChannel.channelRoot, this.name);
            if (!channelFolder.exists())
            {
                channelFolder.mkdir();
            }
            return channelFolder;
        } else {
            return null;
        }
    }

    public static void setChannelStorageTimeout(long seconds)
    {
        RoutePutChannel.channelStorageTimeoutMillis = seconds * 1000L;
    }

    public static void setChannelRoot(File channelRoot)
    {
        RoutePutChannel.channelRoot = channelRoot;
        RoutePutChannel.lastLogCleanupDate = null;
        RoutePutChannel.cleanLogs();
    }

    private static synchronized void cleanLogs()
    {
        Clock clock = Clock.systemDefaultZone();
        LocalDate today = LocalDate.now(clock);
        if (RoutePutChannel.channelRoot != null && !today.equals(RoutePutChannel.lastLogCleanupDate))
        {
            // Never destroy a folder for a channel currently live in memory; its log
            // writer is open and its state is authoritative over what's on disk.
            Set<String> protectedChannels = RoutePutChannel.channels == null
                ? new HashSet<String>()
                : new HashSet<String>(RoutePutChannel.channels.keySet());
            try
            {
                ChannelLog.cleanRoot(RoutePutChannel.channelRoot, clock, RoutePutChannel.channelStorageTimeoutMillis, protectedChannels);
                RoutePutChannel.lastLogCleanupDate = today;
            } catch (IOException e) {
                System.err.println("Channel log cleanup failed: " + e);
            }
        }
    }

    /* Start the channel tracker's internal thread if it hasn't been started already */
    public static Thread initTracker()
    {
        if (RoutePutChannel.masterConnectionId == null)
        {
            RoutePutChannel.masterConnectionId = RoutePutChannel.generateBigAlphaKey(10);
        }
        if (RoutePutChannel.hostname == null)
        {
            try 
            {
                InetAddress ip;
                ip = InetAddress.getLocalHost();
                RoutePutChannel.hostname = ip.getHostName();
            } catch (Exception e) {}
        }

        if (RoutePutChannel.upstreams == null)
        {
            RoutePutChannel.upstreams = ConcurrentHashMap.newKeySet();
            Runtime.getRuntime().addShutdownHook(new Thread() 
            { 
                public void run() 
                { 
                    RoutePutChannel.upstreams.forEach((rpc) -> {
                        rpc.setAutoReconnect(false);
                        rpc.close();
                    });
                } 
            });
        }

        if (RoutePutChannel.channelTracker == null)
        {
            RoutePutChannel.channels = new ConcurrentHashMap<String, RoutePutChannel>();
            RoutePutChannel.channelTracker = new Thread(() -> {
                while(RoutePutChannel.channelTracker != null)
                {
                    try
                    {
                        Thread.sleep(1000);
                        RoutePutChannel.everySecond();
                    } catch (Exception e) {}
                }
            });
            RoutePutChannel.channelTracker.setDaemon(true);
            RoutePutChannel.channelTracker.start();
            Runtime.getRuntime().addShutdownHook(new Thread() 
            { 
                public void run() 
                {
                    // sleep all channels
                    RoutePutChannel.channels.values().forEach((c) -> {
                        c.hibernate();
                    });
                    // Destroy the tracker on shutdown
                    RoutePutChannel.channelTracker = null;
                } 
            });
        }
        return RoutePutChannel.channelTracker;
    }

    private static void everySecond() throws Exception
    {
        RoutePutChannel.cleanLogs();
        // Go through each channel and update its stats for the debug stream
        RoutePutChannel.channels.values().forEach((c) ->
        {
            c.msgTxPerSecond = c.messagesTx;
            c.messagesTx = 0;
            c.msgRxPerSecond = c.messagesRx;
            c.messagesRx = 0;
            Iterator<RoutePutSession> si = c.members.values().iterator();
            float pingTotal = 0;
            float pingCount = 0;
            while (si.hasNext())
            {
                RoutePutSession member = si.next();
                JSONObject props = member.getProperties();
                synchronized (props)
                {
                    if (props.has("_ping"))
                    {
                        pingTotal += props.optInt("_ping");
                        pingCount++;
                    }
                }
            }
            c.pingAvg = (int) (pingTotal / pingCount);
            ChannelLog logWriter = c.logWriter;
            try
            {
                if (logWriter != null)
                {
                    logWriter.flush();
                }
            } catch (IOException e) {
                System.err.println("Channel log flush failed on \"" + c.getName() + "\": " + e);
            }
        });
        // Look for idle channels and put them to sleep
        long idleTimeout = 600l * 1000l;
        ArrayList<RoutePutChannel> sleeping = new ArrayList<RoutePutChannel>();
        // Evict under the class monitor so getChannel() can't hand out a channel mid-eviction;
        // hibernate outside it since it logs (and may route) while holding no channel lock.
        synchronized (RoutePutChannel.class)
        {
            RoutePutChannel.channels.values().removeIf((c) -> {
                boolean removeIt = (c.getIdle() > idleTimeout) && c.memberCount() == 0 && !c.isPermanent();
                if (removeIt)
                {
                    sleeping.add(c);
                }
                return removeIt;
            });
        }
        sleeping.forEach((c) -> c.hibernate());
        // Make sure the channels properties are backed up to cold storage
        RoutePutChannel.channels.values().stream().filter(c -> c.unsavedProperties).forEach((c) -> {
            try
            {
                c.persistProperties();
            } catch (Exception e) {
                RoutePutServer.logError(e);
            }
        });
        // Deal with weird connection drops!
        if (RoutePutServer.instance != null)
        {
            RoutePutChannel.channels.values().forEach((channel) -> {
                // Snapshot first: removeFromAllChannels mutates this channel's member map.
                java.util.ArrayList<RoutePutSession> memberSnapshot = new java.util.ArrayList<RoutePutSession>(channel.members.values());
                memberSnapshot.forEach((member) -> {
                    if (member instanceof RoutePutServerWebsocket)
                    {
                        if (RoutePutServer.instance.sessions.get(member.getConnectionId()) != member)
                        {
                            RoutePutServer.logWarning("Found a RoutePutServerWebsocket (" + member.getConnectionId() + ") in channel " + channel.getName() + " without belonging to RouteputServer, closing it so the client reconnects.");
                            // Only leaving channels would strand a still-open socket: clients have no
                            // ping watchdog and only reconnect when the socket actually closes.
                            ((RoutePutServerWebsocket) member).disconnect();
                        }
                    } else if (member instanceof RoutePutRemoteSession) {
                        // A remote session whose relay link is gone would otherwise linger here
                        // until the idle sweeper, so members never learn it disconnected.
                        if (!((RoutePutRemoteSession) member).getParent().isConnected())
                        {
                            RoutePutServer.logWarning("Found a RoutePutRemoteSession in channel " + channel.getName() + " whose parent link is disconnected; removing.");
                            removeFromAllChannels(member);
                        }
                    }
                });
            });
        }
    }

    /* Get the hostname of the routeput server, hostname is stored statically with RouteputChannel since it is the minimum
       requirement for a routeput implementation */
    public static String getHostname()
    {
        return RoutePutChannel.hostname;
    }

    /* Set the hostname of the routeput server, hostname is stored statically with RouteputChannel since it is the minimum
       requirement for a routeput implementation */
    public static void setHostname(String hostname)
    {
        RoutePutChannel.hostname = hostname;
    }

    /* How many messages left this channel per second */
    public int getMessagesTxPerSecond()
    {
        return this.msgTxPerSecond;
    }

    /* How many messages entered this channel per second */
    public int getMessagesRxPerSecond()
    {
        return this.msgRxPerSecond;
    }

    /* returns the channels name */
    public String getName()
    {
        return this.name;
    }

    private void bumpTx()
    {
        this.messagesTx++;
        this.touch();
    }
    
    private void bumpRx()
    {
        this.messagesRx++;
        this.touch();
    }

    // like unix touch command bumps the modified timestamp of a channel
    public void touch()
    {
        this.lastAccess = System.currentTimeMillis();
    }

    // does this channel have a member?
    public boolean hasMember(RoutePutSession session)
    {
        return session != null && this.members.containsValue(session);
    }

    protected synchronized void replaceMember(String connectionId, RoutePutSession oldSession, RoutePutSession newSession)
    {
        this.members.replace(connectionId, oldSession, newSession);
    }

    // does this channel have a member matching sessionId?
    public boolean hasMember(String sessionId)
    {
        return sessionId != null && this.members.containsKey(sessionId);
    }

    /* should always be called when a member joins, even if a remote member joins  */
    public synchronized void addMember(RoutePutSession session)
    {
        String connectionId = session.getConnectionId();
        if (connectionId != null && !this.members.containsKey(connectionId))
        {
            this.newChannel = false;
            this.members.put(connectionId, session);
            RoutePutMessage jo = new RoutePutMessage();
            jo.setSourceId(connectionId);
            jo.setChannel(this);
            jo.setType(RoutePutMessage.TYPE_CONNECTION_STATUS);
            jo.setMetaField("connected", true);
            jo.setMetaField("remoteIP", session.getRemoteIP());
            // Embed a copy: writer threads serialize this later while the live object keeps changing.
            jo.setMetaField("properties", session.getPropertiesSnapshot());
            this.broadcast(jo);
            if (session.isRootConnection())
                this.transmitMembers(session);
            listeners.forEach((l) -> {
                try
                {
                    l.onJoin(this, session);
                } catch (Exception e) {
                    RoutePutServer.logListenerFailure(l, e);
                }
            });
            this.touch();
        }
    }

    /* should always be called when a member leaves, even if a remote member leaves  */
    public synchronized void removeMember(RoutePutSession session)
    {
        if (this.members.containsValue(session))
        {
            String connectionId = session.getConnectionId();
            this.members.remove(session.getConnectionId());
            RoutePutMessage jo = new RoutePutMessage();
            jo.setSourceId(connectionId);
            jo.setChannel(this);
            jo.setType(RoutePutMessage.TYPE_CONNECTION_STATUS);
            jo.setMetaField("connected", false);
            jo.setMetaField("remoteIP", session.getRemoteIP());
            jo.setMetaField("properties", session.getPropertiesSnapshot());
            this.broadcast(jo);
            listeners.forEach((l) -> {
                try
                {
                    l.onLeave(this, session);
                } catch (Exception e) {
                    RoutePutServer.logListenerFailure(l, e);
                }
            });
            this.touch();
        }
        if (session == this.collector)
            this.collector = null;
    }

    public void addChannelListener(RoutePutChannelListener rpcl)
    {
        this.listeners.addIfAbsent(rpcl);
    }
    
    public void removeChannelListener(RoutePutChannelListener rpcl)
    {
        this.listeners.remove(rpcl);
    }

    public void addMessageListener(RoutePutMessageListener rpml)
    {
        this.messageListeners.addIfAbsent(rpml);
    }
    
    public void removeMessageListener(RoutePutMessageListener rpml)
    {
        this.messageListeners.remove(rpml);
    }

    public void setCollector(RoutePutSession collector)
    {
        this.collector = collector;
    }

    public RoutePutSession getCollector()
    {
        return this.collector;
    }

    public boolean hasCollector()
    {
        return this.collector != null;
    }

    public int memberCount()
    {
        return this.members.size();
    }

    public RoutePutSession findMemberById(String id)
    {
        return (id == null) ? null : this.members.get(id);
    }

    /* Transmit a connection status message to the session provided for every member of the channel */
    public void transmitMembers(RoutePutSession session)
    {
        this.members.values().forEach((m) -> {
            if (m != session)
            {
                RoutePutMessage jo = new RoutePutMessage();
                jo.setSourceId(m.getConnectionId());
                jo.setChannel(this);
                jo.setType(RoutePutMessage.TYPE_CONNECTION_STATUS);
                jo.setMetaField("connected", true);
                jo.setMetaField("remoteIP", m.getRemoteIP());
                jo.setMetaField("properties", m.getPropertiesSnapshot());
                session.send(jo);
            }
        });
    }

    @Override
    public void onMessage(RoutePutSession session, RoutePutMessage j)
    {
        RoutePutChannel mChan = j.getRoutePutChannel();
        if (this.equals(mChan))
        {
            if (j.canBeLogged() && !RoutePutMessage.TYPE_PULSE.equals(j.getType()))
            {
                ChannelLog logWriter = this.logWriter;
                try
                {
                    if (logWriter != null && this.optBooleanProperty("log", true))
                    {
                        logWriter.write(j.copyWithTimestampAdded().toString());
                    }
                } catch (Exception e) {
                    // Never route back through RoutePutServer.logError from here: this handler
                    // is itself the log sink and would recurse until StackOverflowError.
                    System.err.println("Channel log write failed on \"" + this.getName() + "\": " + e);
                    try
                    {
                        if (logWriter != null) logWriter.close();
                    } catch (IOException closeError) {
                        System.err.println("Channel log close failed on \"" + this.getName() + "\": " + closeError);
                    }
                    this.logWriter = null;
                }
            }
            bumpRx();
            j.appendHop(RoutePutChannel.getMasterConnectionId());
            JSONObject messageMeta = j.getRoutePutMeta();
            Iterator<String> messageMetaKeys = messageMeta.keys();
            while (messageMetaKeys.hasNext())
            {
                String messageMetaKey = messageMetaKeys.next();
                if (messageMetaKey.endsWith("_rssi"))
                {
                    int rssi = messageMeta.optInt(messageMetaKey,-120);
                    //this.setProperty(messageMetaKey, rssi);
                    if (session !=null)
                    {
                        JSONObject sessionProps = session.getProperties();
                        if (sessionProps != null)
                        {
                            synchronized (sessionProps)
                            {
                                sessionProps.put(messageMetaKey, rssi);
                            }
                        }
                    }
                }
            }

            // Trap setChannelProperty directives in the meta field and convert them into seperate messages
            if (j.hasMetaField("setChannelProperty"))
            {
                JSONObject storeRequest = j.getRoutePutMeta().optJSONObject("setChannelProperty");
                RoutePutPropertyChangeMessage rppcm = new RoutePutPropertyChangeMessage();
                rppcm.setSource(session);
                for(String k : storeRequest.keySet())
                {
                    if (!"".equals(k))
                    {
                        Object v = storeRequest.opt(k);
                        Object oldValue = this.optProperty(k);
                        Object newValue = v;
                        if (v instanceof String)
                            newValue = j.getPathValue((String) v);
                        else if (v instanceof JSONObject && oldValue instanceof JSONObject)
                            oldValue = JSONTools.filterJSONObjects((JSONObject) oldValue, (JSONObject) v);
                        rppcm.addUpdate(this, k, oldValue, newValue);
                    }
                }
                j.removeMetaField("setChannelProperty");
                rppcm.processUpdates(session);
            }

            if (j.hasMetaField("setSessionProperty"))
            {
                JSONObject storeRequest = j.getRoutePutMeta().optJSONObject("setSessionProperty");
                RoutePutPropertyChangeMessage rppcm = new RoutePutPropertyChangeMessage();
                rppcm.setSource(session);
                for(String k : storeRequest.keySet())
                {
                    if (!"".equals(k))
                    {
                        Object v = storeRequest.opt(k);
                        Object oldValue = session.getProperties().opt(k);
                        Object newValue = v;
                        if (v instanceof String)
                            newValue = j.getPathValue((String) v);
                        else if (v instanceof JSONObject && oldValue instanceof JSONObject)
                            oldValue = JSONTools.filterJSONObjects((JSONObject) oldValue, (JSONObject) v);
                        rppcm.addUpdate(session, k, oldValue, newValue);
                    }
                }
                j.removeMetaField("setSessionProperty");
                rppcm.processUpdates(session);
            }

            if (j.isType(RoutePutMessage.TYPE_CONNECTION_STATUS))
            {
                if (session != null)
                {
                    // We were given information about the session lets handle accordingly
                    boolean c = j.getRoutePutMeta().optBoolean("connected", false);
                    if (c)
                    {
                        String suppliedPw = j.getRoutePutMeta().optString("password", null);
                        this.claimPassword(suppliedPw);
                        if (this.hasPassword() && !this.checkPassword(suppliedPw))
                        {
                            RoutePutMessage errorMsg = new RoutePutMessage();
                            errorMsg.setType(RoutePutMessage.TYPE_LOG_ERROR);
                            errorMsg.setRef(j);
                            errorMsg.setMetaField("authRequired", true);
                            errorMsg.setMetaField("channel", this.getName());
                            errorMsg.put("text", "Channel \"" + this.getName() + "\" requires a password");
                            session.send(errorMsg);
                            return;
                        }
                        this.addMember(session);
                    } else {
                        this.removeMember(session);
                    }
                } else {
                    // We dont know what session this belongs to, so just broadcast it
                    this.broadcast(j);
                }
            } else if (j.isType(RoutePutMessage.TYPE_PROPERTY_CHANGE)) {
                RoutePutServer.logWarning("PROPERTY_CHANGE message hit channel " + this.name);
            } else if (this.hasCollector() && !j.isType(RoutePutMessage.TYPE_PROPERTY_CHANGE)) {
                // This Channel has a connected collector
                RoutePutSession collector = this.getCollector();
                if (session == collector && session != null)
                {
                    //this connection is that collector!
                    if (j.hasTargetId())
                    {
                        RoutePutSession target = this.findMemberById(j.getTargetId());
                        if (target != null && !j.containsHop(target.getConnectionId()))
                        {
                            j.setMetaField("collectorTargeted", true);
                            bumpTx();
                            target.send(j);
                        }
                    } else {
                        j.setMetaField("collectorBroadcast", true);
                        this.broadcast(j);
                    }
                } else {
                    // absorb all packets into collector
                    j.setMetaField("collectorAbsorbed", true);
                    bumpTx();
                    collector.send(j);
                }
            } else {
                // This Channel is a complete free for all!
                if (j.hasTargetId())
                {
                    // Ok this packet has a target in the channel
                    RoutePutSession target = this.findMemberById(j.getTargetId());
                    if (target != null)
                    {
                        // Skip a member that has already seen this packet (e.g. the local
                        // client whose connectionId is the master hop) so targeted messages
                        // are not bounced back upstream and looped.
                        if (!j.containsHop(target.getConnectionId()))
                        {
                            bumpTx();
                            target.send(j);
                        }
                    } else {
                        RoutePutServer.logWarning("PACKET LOST (Target wasn't found): " + j.toString());
                    }
                } else {
                    // Everybody but the sender should get this packet
                    this.broadcast(j);
                }
            }
            if (!"routeputDebug".equals(mChan.getName()))
            {
                if (j.isType(RoutePutMessage.TYPE_LOG_ERROR) || j.isType(RoutePutMessage.TYPE_LOG_INFO) || j.isType(RoutePutMessage.TYPE_LOG_WARNING))
                {
                    RoutePutMessage l = new RoutePutMessage();
                    //l.setSourceId("debug-" + RoutePutChannel.getHostname());
                    l.setType(j.getType());
                    l.setChannel("routeputDebug");
                    l.put("text",  j.getChannel() + "(" + j.getSourceId() + ") " + j.getType().toUpperCase() + " - " + j.optString("text", "No details provided"));
                    RoutePutChannel.getChannel("routeputDebug").broadcast(l);
                }
            }
            messageListeners.forEach((l) -> {
                try
                {
                    l.onMessage(session, j);
                } catch (Exception e) {
                    RoutePutServer.logListenerFailure(l, e);
                }
            });
        } else {
            RoutePutServer.logWarning(this.getName() + " was asked to handle a packet that didnt belong to it! Intended for " + mChan.getName());
        }
    }

    // special for broadcasting a message while also bumping the receive counter for this channel
    // used by property change messages to ensure the receive counter is incremented before broadcasting
    protected void broadcastWithRxBump(RoutePutMessage jo)
    {
        bumpRx();
        this.broadcast(jo);
    }

    /* transmit a message to all members of this channel, should be used internally only */
    protected void broadcast(RoutePutMessage jo)
    {
        if (jo.hasMetaField("where"))
        {
            JSONObject where = jo.getRoutePutMeta().optJSONObject("where");
            boolean isBlob = jo.isType(RoutePutMessage.TYPE_BLOB);
            Collection<RoutePutSession> matches = this.members.values().stream()
                        .filter((s) -> JSONTools.matchesFilter(s.getProperties(), where))
                        .filter((s) -> !isBlob || !s.getProperties().optBoolean("_noBlobs", false)) // honor a member opting out of blobs
                        .filter((s) -> !jo.isFrom(s.getConnectionId()) && !s.containsConnectionId(jo.getSourceId()))
                        .filter((s) -> !jo.containsHop(s.getConnectionId())) // Never send the event to a member that has already seen it
                        .collect(Collectors.toList());
            Set<RoutePutSession> relays = matches.stream()
                        .filter((s) -> s instanceof RoutePutRemoteSession)
                        .map((s) -> ((RoutePutRemoteSession) s).getParent())
                        .filter((s) -> s.isRootConnection() && !(s instanceof ApiServlet))
                        .filter((s) -> !jo.isFrom(s.getConnectionId()) && !s.containsConnectionId(jo.getSourceId()))
                        .filter((s) -> !jo.containsHop(s.getConnectionId()))
                        .collect(Collectors.toSet());
            relays.forEach((s) ->
            {
                try
                {
                    bumpTx();
                    s.send(new RoutePutMessage(jo));
                } catch (Exception e) {
                    e.printStackTrace(System.err);
                }
            });
            matches.stream()
                        .filter((s) -> !relays.contains(s))
                        // Source-link siblings still need targeted copies, not a broadcast back to their sender.
                        .filter((s) -> !(s instanceof RoutePutRemoteSession) ||
                                !relays.contains(((RoutePutRemoteSession) s).getParent()))
                        .forEach((s) ->
            {
                try
                {
                    bumpTx();
                    s.send(jo.forTarget(s));
                } catch (Exception e) {
                    e.printStackTrace(System.err);
                }
            });
        } else {
            boolean isBlob = jo.isType(RoutePutMessage.TYPE_BLOB);
            // Sequential on purpose: callers often hold a channel or registry lock, and a parallel
            // stream would wait on shared ForkJoinPool workers that may need that same lock.
            this.members.values().stream()
                        .filter((s) -> s.isRootConnection()) // Dont send to Virtual remote connections
                        .filter((s) -> !isBlob || !s.getProperties().optBoolean("_noBlobs", false)) // honor a member opting out of blobs
                        .filter((s) -> !s.containsConnectionId(jo.getSourceId())) // Never Send the event to the creator or its relay
                        .filter((s) -> !jo.containsHop(s.getConnectionId()))
                        .forEach((s) ->
            {
                try
                {                    
                    bumpTx();
                    if (s != null)
                        s.send(jo);
                } catch (Exception e) {
                    e.printStackTrace(System.err);
                }
            });
        }
    }

    /* Returns a collection of the channels members */
    public Collection<RoutePutSession> getMembers()
    {
        return this.members.values();
    }

    public JSONObject membersAsJSONObject()
    {
        JSONObject jo = new JSONObject();
        for(RoutePutSession s: this.getMembers())
        {
            jo.put(s.getConnectionId(), s.toJSONObject());
        }
        return jo;
    }

    public JSONArray membersAsJSONArray()
    {
        JSONArray ja = new JSONArray();
        for(RoutePutSession s: this.getMembers())
        {
            ja.put(s.toJSONObject());
        }
        return ja;
    }

    // Just the member connectionIds; used as an authoritative roster in the handshake.
    public JSONArray memberConnectionIdsAsJSONArray()
    {
        JSONArray ja = new JSONArray();
        for(RoutePutSession s: this.getMembers())
        {
            ja.put(s.getConnectionId());
        }
        return ja;
    }

    // Resync each directly-connected member's own children so an observer can prune a member
    // whose leave it missed (e.g. a peer that reconnected under a new id while the observer
    // stayed connected). Each recipient m is told only the members reachable through us and
    // not through m itself - i.e. exactly the children m holds on this link - so it prunes any
    // of those the roster no longer lists. Sent as an unsolicited TYPE_MEMBER_SYNC; peers
    // predating it ignore an unknown type. Scoping to m's own children keeps chained/star
    // servers from ever dropping members they still reach another way.
    public void syncMembers()
    {
        if (this.members.isEmpty())
            return;
        ArrayList<RoutePutSession> snapshot = new ArrayList<RoutePutSession>(this.getMembers());
        for(RoutePutSession m : snapshot)
        {
            if (m.isRootConnection() && m.isConnected())
            {
                JSONArray roster = new JSONArray();
                for (RoutePutSession s : snapshot)
                {
                    if (!m.containsConnectionId(s.getConnectionId()))
                        roster.put(s.getConnectionId());
                }
                RoutePutMessage jo = new RoutePutMessage();
                jo.setType(RoutePutMessage.TYPE_MEMBER_SYNC);
                jo.setChannel(this);
                jo.setMetaField("channelMembers", roster);
                m.send(jo);
            }
        }
    }

    // Periodically re-advertise every channel's roster so stale members self-heal without
    // waiting for the observing client to reconnect.
    public static void syncAllChannelMembers()
    {
        initTracker();
        ArrayList<RoutePutChannel> snapshot;
        synchronized (RoutePutChannel.class)
        {
            snapshot = new ArrayList<RoutePutChannel>(RoutePutChannel.channels.values());
        }
        for (RoutePutChannel c : snapshot)
        {
            c.syncMembers();
        }
    }

    public void mergeProperties(JSONObject props)
    {
        if (props != null)
        {
            RoutePutPropertyChangeMessage setChannelPropertyMessage = new RoutePutPropertyChangeMessage();
            setChannelPropertyMessage.setChannel(this);
            for(String key : props.keySet())
            {
                Object oldValue = this.optProperty(key);
                Object newValue = props.opt(key);
                setChannelPropertyMessage.addUpdate(this, key, oldValue, newValue);
                this.firePropertyChange(key, oldValue, newValue);
            }
            setChannelPropertyMessage.processUpdates(null);
        }
    }

    public void setProperty(String key, Object value)
    {
        Object oldValue = this.optProperty(key);
        RoutePutPropertyChangeMessage setChannelPropertyMessage = new RoutePutPropertyChangeMessage();
        setChannelPropertyMessage.addUpdate(this, key, oldValue, value);
        setChannelPropertyMessage.processUpdates(null);
    }

    protected void firePropertyChange(String key, Object oldValue, Object newValue)
    {
        synchronized (this.properties)
        {
            if (newValue == null)
            {
                this.properties.remove(key);
            } else {
                Object oldValueHeld = this.properties.opt(key);
                if (oldValueHeld instanceof JSONObject && newValue instanceof JSONObject)
                {
                    // Lets merge with the old json if that's what they sent!
                    JSONObject existingJSON = (JSONObject) oldValueHeld;
                    JSONObject newJSON = (JSONObject) newValue;
                    this.properties.put(key, JSONTools.mergeJSONObjects(existingJSON, newJSON));
                } else {
                    // Not JSON just overwrite the property
                    this.properties.put(key, newValue);
                }
            }
        }
        // Listeners run outside the lock so they can't deadlock against another channel or session.
        this.propertyChangeSupport.firePropertyChange(key, oldValue, newValue);
        this.saveChannelProperties();
    }

    public void removeProperty(RoutePutSession session, String key)
    {
        Object oldValue = this.optProperty(key);
        RoutePutPropertyChangeMessage setChannelPropertyMessage = new RoutePutPropertyChangeMessage();
        setChannelPropertyMessage.addUpdate(this, key, oldValue, null);
        setChannelPropertyMessage.processUpdates(session);
    }

    /* The live properties object. Other threads mutate it, so hold synchronized (properties)
       for any access, or use optProperty()/getPropertiesSnapshot() instead */
    public JSONObject getProperties()
    {
        return this.properties;
    }

    /* Deep copy taken under the lock, safe to iterate, embed in a message or write to disk */
    public JSONObject getPropertiesSnapshot()
    {
        return JSONTools.snapshot(this.properties);
    }

    public Object optProperty(String key)
    {
        synchronized (this.properties)
        {
            return this.properties.opt(key);
        }
    }

    public boolean optBooleanProperty(String key, boolean defaultValue)
    {
        synchronized (this.properties)
        {
            return this.properties.optBoolean(key, defaultValue);
        }
    }

    public void setChannelPassword(String password)
    {
        if (password == null || password.isEmpty())
        {
            this.channelPassword = null;
        } else {
            this.channelPassword = password;
        }
        this.newChannel = false;
        this.saveSecureProperties();
    }

    /* Adopt a password only if this channel is brand-new and currently has none.
       Used to let a subscribing client create a password-protected channel on the fly. */
    public boolean claimPassword(String password)
    {
        if (password == null || password.isEmpty()) return false;
        if (!this.newChannel) return false;
        if (this.hasPassword()) return false;
        this.setChannelPassword(password);
        return true;
    }

    private void saveSecureProperties()
    {
        File secureFile = this.getSecurePropertiesFile();
        if (secureFile == null) return;
        if (this.hasPassword())
        {
            JSONObject secure = new JSONObject();
            secure.put("channelPassword", this.channelPassword);
            RoutePutServer.saveJSONObject(secureFile, secure);
        } else if (secureFile.exists()) {
            secureFile.delete();
        }
    }

    public boolean hasPassword()
    {
        return this.channelPassword != null && !this.channelPassword.isEmpty();
    }

    public boolean checkPassword(String password)
    {
        if (!this.hasPassword()) return true;
        return this.channelPassword.equals(password);
    }

    public static Collection<RoutePutChannel> getChannels()
    {
        return RoutePutChannel.channels.values();
    }

    /* static method for getting a channel object by its name, this should be the only way to retrieve a channel */
    public static RoutePutChannel getChannel(String name)
    {
        RoutePutChannel chan;
        boolean created = false;
        synchronized (RoutePutChannel.class)
        {
            initTracker();
            if (name == null)
                return null;
            chan = RoutePutChannel.channels.get(name);
            if (chan == null)
            {
                chan = new RoutePutChannel(name);
                RoutePutChannel.channels.put(name, chan);
                created = true;
            } else {
                chan.touch();
            }
        }
        // Log only after releasing the registry lock: logging broadcasts to routeputDebug, and a
        // member's send() that needs getChannel() would otherwise wait on this thread forever.
        if (created)
            RoutePutServer.logIt("Channel created " + name);
        return chan;
    }

    public static synchronized boolean channelExists(String channelName)
    {
        initTracker();
        return channelName != null && RoutePutChannel.channels.containsKey(channelName);
    }

    /* Remove a session from all channels that exist in memory */
    public static void removeFromAllChannels(RoutePutSession session)
    {
        // Snapshot under the class monitor, then remove outside it. removeMember can
        // reach RoutePutRemoteSession.maybeDestroy which locks RoutePutRemoteSession.class;
        // holding Channel.class across that call causes an AB-BA deadlock with any thread
        // already inside RoutePutRemoteSession.handleRoutedMessage that then calls getChannel().
        java.util.ArrayList<RoutePutChannel> snapshot;
        synchronized (RoutePutChannel.class)
        {
            snapshot = new java.util.ArrayList<RoutePutChannel>(RoutePutChannel.channels.values());
        }
        for (RoutePutChannel c : snapshot)
        {
            c.removeMember(session);
        }
        if (session.isRootConnection() && RoutePutRemoteSession.isInitialized())
        {
            for(RoutePutRemoteSession rSession : RoutePutRemoteSession.children(session))
            {
                RoutePutChannel.removeFromAllChannels(rSession);
            }
        }
    }

    // Give a collection of all channels containing a session
    public static synchronized Collection<RoutePutChannel> channelsWithMember(RoutePutSession session)
    {
        return RoutePutChannel.channels.values()
                .stream().filter((c) -> c.hasMember(session))
                .collect(Collectors.toList());
    }

    public static JSONObject channelBreakdown()
    {
        JSONObject jo = new JSONObject();
        for(RoutePutChannel c : channels.values())
        {
            String dChan = c.getName();
            jo.put(dChan, c.toJSONObject());
        }
        return jo;
    }

    public boolean equals(RoutePutChannel chan)
    {
        return this.name.equals(chan.getName());
    }

    public boolean equals(String chan)
    {
        return this.name.equals(chan);
    }

    public String toString()
    {
        return this.name;
    }

    public long getIdle()
    {
        return System.currentTimeMillis() - this.lastAccess;
    }

    public void addPropertyChangeListener(PropertyChangeListener listener) 
    {
        this.propertyChangeSupport.addPropertyChangeListener(listener);
    }

    public void removePropertyChangeListener(PropertyChangeListener listener)
    {
        this.propertyChangeSupport.removePropertyChangeListener(listener);
    }

    private void hibernate()
    {
        RoutePutServer.saveJSONObject(this.getPropertiesFile(), this.getPropertiesSnapshot());
        RoutePutServer.logIt("Channel \"" + this.getName() + "\" moved to cold storage, because of idle");
        ChannelLog logWriter = this.logWriter;
        if (logWriter != null)
        {
            try
            {
                logWriter.close();
            } catch (IOException e) {
                System.err.println("Channel log close failed on \"" + this.getName() + "\": " + e);
            }
            this.logWriter = null;
        }
    }

    public int getPingAverage()
    {
        return this.pingAvg;
    }

    public JSONObject toJSONObject()
    {
        JSONObject jo = new JSONObject();
        jo.put("name", this.name);
        jo.put("lastAccess", this.lastAccess);
        jo.put("idle", this.getIdle());
        jo.put("members", this.membersAsJSONObject());
        //jo.put("blobs", this.getBlobs());
        jo.put("totalBlobBytes", this.totalBlobStorageUseBytes());
        jo.put("memberCount", this.memberCount());
        jo.put("properties", this.getPropertiesSnapshot());
        jo.put("msgTxPerSecond", this.msgTxPerSecond);
        jo.put("msgRxPerSecond", this.msgRxPerSecond);
        jo.put("pingAvg", this.pingAvg);
        if (this.collector != null)
        {
            jo.put("collector", this.collector.getConnectionId());
        }
        return jo;
    }
}