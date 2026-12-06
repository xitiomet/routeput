package org.openstatic.routeput;

import org.json.*;
import org.openstatic.routeput.util.JSONTools;
import org.eclipse.jetty.websocket.common.WebSocketSession;

import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.Vector;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.UpgradeRequest;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketClose;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketConnect;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketMessage;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketError;

import org.eclipse.jetty.websocket.api.annotations.WebSocket;

@WebSocket
public class RoutePutServerWebsocket implements RoutePutSession
{
    private PropertyChangeSupport propertyChangeSupport = new PropertyChangeSupport(this);
    private WebSocketSession websocketSession;
    protected String connectionId;
    protected RoutePutChannel defaultChannel;
    private Vector<RoutePutMessageListener> listeners = new Vector<RoutePutMessageListener>();
    private String path;
    private String remoteIP;
    private JSONObject httpHeaders = new JSONObject();
    private JSONObject properties = new JSONObject();
    private JSONObject cookies = new JSONObject();
    private boolean collector = false;
    private boolean connected;
    private boolean handshakeComplete = false;
    private long pingTime;
    private long lastPingTx;
    private long lastPongRx;
    // Guards read-modify-write of pingTime so concurrent pong/ping-timer updates keep old/new paired.
    private final Object pingLock = new Object();
    private long rxPackets;
    private long txPackets;
    private RoutePutMessage lastRxPacket;
    private RoutePutMessage lastTxPacket;
    // Serializes all outbound writes so async frames never overlap on the RemoteEndpoint.
    private static final RoutePutMessage WRITE_POISON = new RoutePutMessage();
    private final BlockingQueue<RoutePutMessage> writeQueue = new LinkedBlockingQueue<RoutePutMessage>();
    private Thread writeWorker;

    private void handleMessage(RoutePutMessage jo)
    {
            RoutePutChannel channel = jo.getRoutePutChannel();
            
            channel.onMessage(this, jo);
            for (RoutePutMessageListener r : new java.util.ArrayList<RoutePutMessageListener>(this.listeners)) {
                try {
                    r.onMessage(this, jo);
                } catch (Exception e) {
                    RoutePutServer.logListenerFailure(r, e);
                }
            }
            if (jo.optMetaField("echo", false) && this.websocketSession != null) {
                jo.removeMetaField("echo");
                send(jo);
            }
    }

    public void handleRequest(RoutePutMessage jo)
    {
        String routeputCommand = jo.getRequest();
        JSONObject rpm = jo.getRoutePutMeta();
        if (routeputCommand.equals("subscribe")) {
            RoutePutChannel chan = RoutePutChannel.getChannel(rpm.optString("channel", null));
            String suppliedPw = rpm.optString("password", null);
            chan.claimPassword(suppliedPw);
            if (chan.hasPassword() && !chan.checkPassword(suppliedPw))
            {
                RoutePutMessage errorMsg = new RoutePutMessage();
                errorMsg.setType(RoutePutMessage.TYPE_LOG_ERROR);
                errorMsg.setRef(jo);
                errorMsg.setMetaField("authRequired", true);
                errorMsg.setMetaField("channel", chan.getName());
                errorMsg.put("text", "Channel \"" + chan.getName() + "\" requires a password");
                this.send(errorMsg);
                return;
            }
            this.addChannel(chan.getName());
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("subscribe", jo);
            resp.setChannel(chan);
            resp.setMetaField("channelProperties", chan.getPropertiesSnapshot());
            resp.setMetaField("channelBlobs", chan.getBlobs());
            this.send(resp);
        } else if (routeputCommand.equals("unsubscribe")) {
            this.removeChannel(rpm.optString("channel", null));
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("unsubscribe", jo);
            this.send(resp);
        } else if (routeputCommand.equals("becomeCollector")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("becomeCollector", jo);
            resp.setMetaField("collector", this.becomeCollector());
            this.send(resp);
        } else if (routeputCommand.equals("dropCollector")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("dropCollector", jo);
            resp.setMetaField("collector", this.dropCollector());
            this.send(resp);
        } else if (routeputCommand.equals("setChannelProperty")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("setChannelProperty", jo);
            String key = rpm.optString("key", null);
            Object value = rpm.opt("value");
            if (key != null) {
                this.defaultChannel.setProperty(key, value);
                resp.setMetaField("key", key);
                resp.setMetaField("value", value);
            } else {
                resp.setMetaField("error", "key cannot be null");
            }
            this.send(resp);
        } else if (routeputCommand.equals("getChannelProperty")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("getChannelProperty", jo);
            String key = rpm.optString("key", null);
            if (key != null) {
                resp.setMetaField("key", key);
                resp.setMetaField("value", this.defaultChannel.optProperty(key));
            } else {
                resp.setMetaField("error", "key cannot be null");
            }
            this.send(resp);
        } else if (routeputCommand.equals("getSessionProperties")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("getProperties", jo);
            resp.setMetaField("properties", JSONTools.snapshot(this.properties));
            this.send(resp);
        } else if (routeputCommand.equals("getChannelProperties")) {
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("getChannelProperties", jo);
            resp.setMetaField("properties", this.defaultChannel.getPropertiesSnapshot());
            this.send(resp);
        } else if (routeputCommand.equals("members")) {
            RoutePutChannel channel = jo.getRoutePutChannel();
            if (channel.hasMember(this)) {
                RoutePutMessage resp = new RoutePutMessage();
                resp.setResponse("members", jo);
                resp.setMetaField("members", channel.membersAsJSONArray());
                this.send(resp);
            }
        } else if (routeputCommand.equals("upstream")) {
            RoutePutChannel channel = jo.getRoutePutChannel();
            if (channel.hasMember(this)) {
                String uri = jo.optString("uri", null);
                if (uri != null) {
                    RoutePutSession upstreamSession = RoutePutChannel.connectUpstream(channel, uri);
                    if (upstreamSession != null) {
                        RoutePutMessage resp = new RoutePutMessage();
                        resp.setResponse("upstream", jo);
                        resp.setMetaField("upstream", upstreamSession.toJSONObject());
                        this.send(resp);
                    }
                }
            }
        } else if (routeputCommand.equals("blob")) {
            if (rpm.has("i") && rpm.has("of") && rpm.has("data") && rpm.has("name")) {
                BLOBManager.handleBlobData(this, jo);
            } else if (rpm.has("name")) {
                BLOBManager.fetchBlob(this, jo);
            }
        } else if (routeputCommand.equals("blobCheck")) {
            BLOBManager.handleBlobCheckRequest(this, jo);
        } else if (routeputCommand.equals("blobInfo")) {
            String name = rpm.optString("name", "");
            RoutePutMessage resp = new RoutePutMessage();
            resp.setResponse("blobInfo", jo);
            resp.setMetaField("name", name);
            resp.setChannel(jo.getRoutePutChannel());
            BLOBFile blobFile = BLOBManager.resolveBlob(jo.getRoutePutChannel(), name);
            if (blobFile != null)
            {
                resp.mergeRouteputMeta(blobFile.toJSONObject());
            } else {
                resp.setMetaField("exists", false);
            }
            this.send(resp);
        } else {
            RoutePutMessage errorMsg = new RoutePutMessage();
            errorMsg.setChannel(jo.getChannel());
            errorMsg.setType(RoutePutMessage.TYPE_LOG_ERROR);
            errorMsg.setRef(jo);
            errorMsg.put("text", "Uknown request type \"" + routeputCommand + "\"");
            this.send(errorMsg);
        }
    }

    private boolean becomeCollector()
    {
        if (!this.defaultChannel.hasCollector() && this.handshakeComplete) {
            this.defaultChannel.setCollector(this);
            this.collector = true;
        }
        return this.collector;
    }

    private boolean dropCollector()
    {
        this.collector = false;
        if (this.defaultChannel.getCollector() == this) {
            this.defaultChannel.setCollector(null);
        }
        return this.collector;
    }

    @OnWebSocketMessage
    public void onText(Session session, String message) throws IOException
    {
        if (message.startsWith("{") && message.endsWith("}"))
        {
            try {
                RoutePutMessage jo = new RoutePutMessage(message);
                if (jo.optMetaField("squeak", false)) {
                    System.err.println("SQUEAK! " + jo.toString());
                }
                this.rxPackets++;
                this.lastRxPacket = jo;
                if (jo.isType(RoutePutMessage.TYPE_PROPERTY_CHANGE))
                {
                    RoutePutPropertyChangeMessage rppcm = new RoutePutPropertyChangeMessage(jo);
                    rppcm.processUpdates(this);
                } else if (this.handshakeComplete && !jo.isType(RoutePutMessage.TYPE_CONNECTION_ID)) {
                    // this message has no sourceID, must be from the client directly connected
                    jo.setSourceIdIfNull(this.connectionId);
                    String sourceId = jo.getSourceId();
                    
                    if (this.connectionId.equals(sourceId)) {
                        // this message is definitely from the directly connected client
                        // Lets update any session properties this packet may change ASAP
                        if (jo.hasMetaField("setSessionProperty")) {
                            RoutePutPropertyChangeMessage rppcm = new RoutePutPropertyChangeMessage();
                            rppcm.setSource(this);
                            JSONObject storeRequest = jo.getRoutePutMeta().optJSONObject("setSessionProperty");
                            for (String k : storeRequest.keySet()) {
                                String v = storeRequest.getString(k);
                                Object oldValue = this.properties.opt(k);
                                Object newValue = jo.getPathValue(v);
                                rppcm.addUpdate(this, k, oldValue, newValue);
                            }
                            rppcm.processUpdates(this);
                            jo.removeMetaField("setSessionProperty");
                        }

                        if (jo.isType(RoutePutMessage.TYPE_REQUEST)) {
                            handleRequest(jo);
                        } else if (jo.isType(RoutePutMessage.TYPE_RESPONSE)) {
                            if ("blobCheck".equals(jo.getResponse())) {
                                BLOBManager.handleBlobCheckResponse(this, jo);
                            }
                        } else if (jo.isType(RoutePutMessage.TYPE_PING)) {
                            RoutePutMessage resp = new RoutePutMessage();
                            resp.setType("pong");
                            resp.setRef(jo);
                            resp.setMetaField("pingTimestamp", jo.getRoutePutMeta().optLong("timestamp", 0));
                            resp.setMetaField("pongTimestamp", System.currentTimeMillis());
                            this.send(resp);
                        } else if (jo.isType(RoutePutMessage.TYPE_PONG)) {
                            long cts = System.currentTimeMillis();
                            this.lastPongRx = cts;
                            JSONObject meta = jo.getRoutePutMeta();
                            if (meta.has("pingTimestamp")) {
                                synchronized (this.pingLock) {
                                    long oldPing = this.pingTime;
                                    this.pingTime = (cts - meta.optLong("pingTimestamp", 0l));
                                    // _ping jitters every cycle; only announce a change big enough to matter so
                                    // we don't flood the channel. The stored value stays current either way.
                                    long delta = Math.abs(this.pingTime - oldPing);
                                    boolean worthAnnouncing = this.pingTime != -1 && (oldPing <= 0 || delta >= 10 || (delta * 4) >= oldPing);
                                    if (worthAnnouncing) {
                                        RoutePutPropertyChangeMessage rppcm = new RoutePutPropertyChangeMessage();
                                        rppcm.addUpdate(this, "_ping", oldPing, this.pingTime).processUpdates(this);
                                    } else if (this.pingTime != -1) {
                                        synchronized (this.properties) {
                                            this.properties.put("_ping", this.pingTime);
                                        }
                                    }
                                }
                            }
                        } else if (jo.isType(RoutePutMessage.TYPE_BLOB)) {
                            // Blob chunks are absorbed by BLOBManager (below) which relays
                            // channel-scoped chunks to other members in flight.
                        } else if (jo.isType(RoutePutMessage.TYPE_MEMBER_SYNC)) {
                            // The directly-connected client resyncs the children it owns; prune
                            // the remote sessions it reaches through this link that its roster no
                            // longer lists (srcId == this.connectionId is enforced above).
                            RoutePutRemoteSession.reconcileChildren(this, jo.getSourceId(), jo.getRoutePutChannel(), jo.getRoutePutMeta().optJSONArray("channelMembers"));
                        } else if (jo.hasChannel()) {
                            this.handleMessage(jo);
                        } else {
                            RoutePutServer.logWarning("Lost Message " + jo.toString());
                        }
                    } else if (sourceId != null) {
                        // this message probably belongs to a subconnection
                        RoutePutRemoteSession.handleRoutedMessage(this, jo);
                    }
                    // All Blob type messages should get handled even if they lack routing info
                    if (jo.isType(RoutePutMessage.TYPE_BLOB)) {
                        BLOBManager.handleBlobData(this, jo);
                    }
                } else if (jo.isType(RoutePutMessage.TYPE_CONNECTION_ID)) {
                    JSONObject rpm = jo.getRoutePutMeta();
                    String suppliedId = rpm.optString("connectionId", null);
                    if (suppliedId != null && !suppliedId.isEmpty() && !suppliedId.equals(this.connectionId))
                    {
                        // Client is claiming a specific id (resuming a dropped session, or an
                        // embedded device that always reuses the same id). Drop the temporary
                        // server-assigned registration so finishHandshake re-registers under the
                        // claimed id and its collision path can take over a stale session with it.
                        if (this.handshakeComplete)
                        {
                            // Leave channels first so the orphan sweeper never sees us in a channel but not in sessions.
                            RoutePutChannel.removeFromAllChannels(this);
                            RoutePutServer.instance.sessions.remove(this.connectionId, this);
                            this.handshakeComplete = false;
                        }
                        this.connectionId = suppliedId;
                    }
                    this.defaultChannel = RoutePutChannel.getChannel(rpm.optString("channel", "*"));
                    String suppliedPw = rpm.optString("password", null);
                    this.defaultChannel.claimPassword(suppliedPw);
                    if (this.defaultChannel.hasPassword()
                        && !this.defaultChannel.checkPassword(suppliedPw))
                    {
                        RoutePutMessage errorMsg = new RoutePutMessage();
                        errorMsg.setType(RoutePutMessage.TYPE_LOG_ERROR);
                        errorMsg.setRef(jo);
                        errorMsg.setMetaField("authRequired", true);
                        errorMsg.setMetaField("channel", this.defaultChannel.getName());
                        errorMsg.put("text", "Channel \"" + this.defaultChannel.getName() + "\" requires a password");
                        this.send(errorMsg);
                        return;
                    }
                    if (rpm.has("properties")) {
                        this.mergeProperties(rpm.optJSONObject("properties"));
                    }
                    this.collector = rpm.optBoolean("collector", false);
                    this.finishHandshake();
                }
            } catch (Exception e) {
                RoutePutServer.logError(this.connectionId + " - " + message, e);
            }
        } else {
            RoutePutServer.logWarning("(" + this.connectionId + ") Unknown Incoming Data:" + message);
        }
    }

    private void processHeaders(Map<String, List<String>> headersMap)
    {
        for (Iterator<String> headerNames = headersMap.keySet().iterator(); headerNames.hasNext();) 
        {
            String headerName = headerNames.next();
            List<String> values = headersMap.get(headerName);
            if (values.size() == 1) {
                String value = values.get(0);
                this.httpHeaders.put(headerName, value);
                if ("X-Real-IP".equals(headerName)) {
                    this.remoteIP = value;
                }
                if ("Cookie".equals(headerName)) {
                    Pattern cookiePattern = Pattern.compile("([^=]+)=([^\\;]*);?\\s?");
                    Matcher matcher = cookiePattern.matcher(value);
                    while (matcher.find()) {
                        /*
                         * int groupCount = matcher.groupCount(); System.out.println("matched: " +
                         * matcher.group(0)); for (int groupIndex = 0; groupIndex <= groupCount;
                         * ++groupIndex) { System.out.println("group[" + groupIndex + "]=" +
                         * matcher.group(groupIndex)); }
                         */
                        String cookieKey = matcher.group(1);
                        String cookieValue = matcher.group(2);
                        this.cookies.put(cookieKey, cookieValue);
                    }
                }
            } else {
                this.httpHeaders.put(headerName, new JSONArray(values));
            }
        }
    }

    public void mergeProperties(JSONObject props)
    {
        if (props != null)
        {
            for(String key : props.keySet())
            {
                Object oldValue;
                synchronized (this.properties)
                {
                    oldValue = this.properties.opt(key);
                }
                // firePropertyChange stores the value under the lock, then notifies outside it.
                this.firePropertyChange(key, oldValue, props.opt(key));
            }
        }
    }

    private void processParameters(Map<String, List<String>> parameterMap)
    {
        for (Iterator<String> parameterNames = parameterMap.keySet().iterator(); parameterNames.hasNext();) {
            String parameterName = parameterNames.next();
            List<String> values = parameterMap.get(parameterName);
            if (values.size() == 1) {
                String value = values.get(0);
                this.properties.put(parameterName, value);
            }
        }
    }

    @OnWebSocketConnect
    public void onConnect(Session session) throws IOException
    {
        this.rxPackets = 0;
        this.txPackets = 0;
        this.pingTime = -1;
        this.lastPingTx = 0;
        this.lastPongRx = System.currentTimeMillis();
        this.handshakeComplete = false;
        this.connected = true;
        this.collector = false;
        UpgradeRequest upgradeRequest = session.getUpgradeRequest();
        this.path = upgradeRequest.getRequestURI().getPath();
        this.remoteIP = session.getRemoteAddress().getAddress().getHostAddress();
        this.processHeaders(upgradeRequest.getHeaders());
        this.processParameters(upgradeRequest.getParameterMap());
        StringTokenizer st = new StringTokenizer(this.path, "/");
        while (st.hasMoreTokens())
        {
            String token = st.nextToken();
            if (token.equals("channel") && st.hasMoreTokens()) {
                this.defaultChannel = RoutePutChannel.getChannel(st.nextToken());
            }
            if (token.equals("id") && st.hasMoreTokens()) {
                this.connectionId = st.nextToken();
            }
            if (token.equals("collector")) {
                this.collector = true;
            }
        }
        // System.out.println("path: " + this.path);
        if (session instanceof WebSocketSession) {
            this.websocketSession = (WebSocketSession) session;
            this.startWriteWorker();
            // System.out.println(this.websocketSession.getRemoteAddress().getHostString() +
            // " connected!");
            // Assign an id and register now so a client that never sends a connectionId
            // message (e.g. wscat) still works. A later connectionId message can re-key to a
            // client-chosen id. Password channels defer so the password is checked first.
            if (this.defaultChannel != null && !this.defaultChannel.hasPassword()) {
                finishHandshake();
            }
        }
    }

    public String getRemoteIP()
    {
        return this.remoteIP;
    }

    private void finishHandshake()
    {
        if (!this.handshakeComplete)
        {
            if (this.connectionId == null)
            {
                this.connectionId = RoutePutServer.generateBigAlphaKey(10);
            }
            if (!RoutePutServer.instance.sessions.containsKey(this.connectionId))
            {
                RoutePutServer.instance.sessions.put(this.connectionId, this);
                RoutePutServer.logIt("New connection to " + this.defaultChannel + " from " + this.remoteIP + " as " + this.connectionId);
            } else {
                RoutePutSession oldRoutePutSession = RoutePutServer.instance.sessions.replace(this.connectionId, this);
                RoutePutServer.logIt("Replacing connection to " + this.defaultChannel + " from " + oldRoutePutSession.getRemoteIP() + " with " +  this.remoteIP + " as " + this.connectionId);
                RoutePutChannel.channelsWithMember(oldRoutePutSession).forEach((c) -> {
                    c.replaceMember(this.connectionId, oldRoutePutSession, this);
                });
                // Remote sessions were relayed through the old link; move them onto this one
                // so a later drop here still cleans them up and notifies the channel.
                if (RoutePutRemoteSession.isInitialized())
                {
                    RoutePutRemoteSession.reparentChildren(oldRoutePutSession, this);
                }
            }
            

            RoutePutMessage jo2 = new RoutePutMessage();
            jo2.setType(RoutePutMessage.TYPE_CONNECTION_ID);
            jo2.setMetaField("connectionId", this.connectionId);
            jo2.setChannel(this.defaultChannel);
            jo2.setMetaField("properties", JSONTools.snapshot(this.properties));
            // Must not throw: that would leave this session registered but never joined to its channel.
            JSONObject channelProperties = this.defaultChannel.getPropertiesSnapshot();
            int channelPropertiesSize = channelProperties.toString().length();
            boolean propertiesOversized = channelPropertiesSize > 512;
            if (!propertiesOversized)
                jo2.setMetaField("channelProperties", channelProperties);
            else
                jo2.setMetaField("channelProperties", new JSONObject());
            jo2.setMetaField("remoteIP", this.remoteIP);
            jo2.setMetaField("serverHostname", RoutePutChannel.getHostname());
            // Authoritative member roster so the client can prune sessions whose leave it missed.
            jo2.setMetaField("channelMembers", this.defaultChannel.memberConnectionIdsAsJSONArray());
            this.send(jo2);

            if (propertiesOversized)
            {
                RoutePutPropertyChangeMessage.buildSmallUpdatesFor(this.defaultChannel).forEach((rppcm) -> {
                    this.send(rppcm);
                });
            }

            this.defaultChannel.addMember(this);
            this.handshakeComplete = true;
            if (this.collector && !this.defaultChannel.hasCollector()) {
                this.defaultChannel.setCollector(this);
            }
        }
    }

    private void cleanUp()
    {
        RoutePutChannel.removeFromAllChannels(this);
        // Fail any blob fetch/send waiting on this connection so callers don't hang.
        BLOBManager.failPendingTransfersForSession(this, new java.io.IOException("connection closed"));
        // Only drop the sessions entry if it still points at us: a reconnect with the
        // same connectionId may have already replaced us, and blindly removing by key
        // would orphan the live replacement session in every channel it joined.
        RoutePutServer.instance.sessions.remove(this.connectionId, this);
        // A ping/pong-timeout drop can leave the socket half-open and still delivering
        // frames; clearing this stops those from being routed as a live member (sending
        // doesn't require membership) so a dropped client can't broadcast while off-roster.
        // A later connectionId message on the same socket re-runs the handshake.
        this.handshakeComplete = false;
        this.stopWriteWorker();
    }

    // Close the socket (not just drop routing state) so the client sees it and reconnects.
    public void disconnect()
    {
        if (this.websocketSession != null)
        {
            this.websocketSession.close();
        }
        this.connected = false;
        this.cleanUp();
    }

    @OnWebSocketClose
    public void onClose(Session session, int status, String reason)
    {
        this.connected = false;
        this.cleanUp();
    }

    @OnWebSocketError
    public void onError(Session session, Throwable throwable)
    {
        this.connected = false;
        this.cleanUp();
    }

    public WebSocketSession getWebsocketSession()
    {
        return this.websocketSession;
    }

    @Override
    public void send(RoutePutMessage jo)
    {
        if (this.websocketSession != null && jo != null)
        {
            jo.setSourceIdIfNull(RoutePutChannel.getMasterConnectionId());
            this.writeQueue.offer(jo);
        }
    }

    private void startWriteWorker()
    {
        if (this.writeWorker == null)
        {
            this.writeWorker = new Thread(this::writeLoop, "routeput-writer-" + this.connectionId);
            this.writeWorker.setDaemon(true);
            this.writeWorker.start();
        }
    }

    private void stopWriteWorker()
    {
        this.writeQueue.offer(WRITE_POISON);
        Thread w = this.writeWorker;
        this.writeWorker = null;
        if (w != null) {
            w.interrupt();
        }
    }

    private void writeLoop()
    {
        while (true)
        {
            RoutePutMessage jo;
            try {
                jo = this.writeQueue.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                break;
            }
            if (jo == WRITE_POISON) {
                break;
            }
            if (jo != null && this.websocketSession != null)
            {
                try
                {
                    // Block until this frame is flushed so the next write can't interleave.
                    this.websocketSession.getRemote().sendStringByFuture(jo.toString()).get();
                    this.txPackets++;
                    this.lastTxPacket = jo;
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {  }
            }
        }
    }

    @Override
    public RoutePutChannel getDefaultChannel()
    {
        return this.defaultChannel;
    }

    public void addChannel(String channelName)
    {
        if (channelName != null) {
            RoutePutChannel channel = RoutePutChannel.getChannel(channelName);
            if (!channel.hasMember(this))
                channel.addMember(this);
        }
    }

    public void removeChannel(String channelName)
    {
        if (channelName != null)
        {
            RoutePutChannel channel = RoutePutChannel.getChannel(channelName);
            if (channel.hasMember(this))
                channel.removeMember(this);
        }
    }

    @Override
    public String getConnectionId()
    {
        return this.connectionId;
    }

    @Override
    public JSONObject toJSONObject()
    {
        JSONObject jo = new JSONObject();
        jo.put("connectionId", this.connectionId);
        jo.put("defaultChannel", this.defaultChannel.getName());
        jo.put("socketPath", this.path);
        List<String> channels = RoutePutChannel.channelsWithMember(this).stream().map((c) -> {
            return c.getName();
        }).collect(Collectors.toList());
        jo.put("channels", new JSONArray(channels));
        
        if (this.rxPackets > 0) {
            jo.put("rx", this.rxPackets);
        }
        if (this.txPackets > 0) {
            jo.put("tx", this.txPackets);
        }
        if (RoutePutServer.instance.routeputDebug.optBooleanProperty("showLastTxRx", false)) {
            jo.put("lastTx", this.lastTxPacket);
            jo.put("lastRx", this.lastRxPacket);
        }
        jo.put("properties", JSONTools.snapshot(this.properties));
        jo.put("cookies", this.cookies);
        return jo;
    }

    public void ping() 
    {
        long ts = System.currentTimeMillis();
        if (this.lastPingTx > 0)
        {
            // Log the ping if needed
            long delay = (this.lastPingTx - this.lastPongRx);
            if (RoutePutServer.instance.settings.optBoolean("logPings", false))
            {
                RoutePutServer.logIt("PING (" + this.connectionId + ") lastPingTx=" + String.valueOf(this.lastPingTx) + " lastPongRx=" + String.valueOf(this.lastPongRx) + " delay=" + String.valueOf(delay) + "ms");
            }
            long ppDelay = RoutePutServer.instance.settings.optLong("pingPongSecs", 20l) * 1000l;
            // A stall delay is not a real round-trip; only the pong handler publishes _ping.
            // We still use delay below purely to decide whether to drop a dead connection.
            // If this is the second unresponded ping, lets kill the conneciton
            if (delay > (ppDelay * 2))
            {
                RoutePutServer.logWarning("(" + this.connectionId + ") Dropping connection due to ping/pong timeout " + delay + "ms");
                this.disconnect();
                return;
            }
        }
        this.lastPingTx = ts;
        RoutePutMessage pingMessage = new RoutePutMessage();
        pingMessage.setType("ping");
        pingMessage.setSourceId(RoutePutChannel.getMasterConnectionId());
        pingMessage.setTargetId(this.connectionId);
        //pingMessage.setChannel(this.getDefaultChannel());
        pingMessage.setMetaField("timestamp", ts);
        this.send(pingMessage);
    }

    @Override
    public boolean isRootConnection() 
    {
        return true;
    }

    @Override
    public boolean containsConnectionId(String connectionId)
    {        
        // Check if the connectionId is a child of this session or of this session
        return RoutePutRemoteSession.isChild(this, connectionId) || this.connectionId.equals(connectionId);
    }

    @Override
    public boolean isConnected()
    {
        return this.connected;
    }

    @Override
    public JSONObject getProperties()
    {
        // Read these first: the properties lock must stay a leaf (nothing else acquired while held).
        int listenerCount = this.listeners.size();
        boolean connected = this.isConnected();
        synchronized (this.properties)
        {
            this.properties.put("_remoteIP", this.remoteIP);
            this.properties.put("_class", "RoutePutServerWebsocket");
            this.properties.put("_listeners", listenerCount);
            this.properties.put("_connected", connected);
        }
        return this.properties;
    }

    public void addMessageListener(RoutePutMessageListener r)
    {
        if (!this.listeners.contains(r)) {
            this.listeners.add(r);
        }
    }

    public void removeMessageListener(RoutePutMessageListener r)
    {
        if (this.listeners.contains(r)) {
            this.listeners.remove(r);
        }
    }

    @Override
    public void addPropertyChangeListener(PropertyChangeListener listener)
    {
        this.propertyChangeSupport.addPropertyChangeListener(listener);
    }

    @Override
    public void removePropertyChangeListener(PropertyChangeListener listener)
    {
        this.propertyChangeSupport.removePropertyChangeListener(listener);
    }

    @Override
    public void firePropertyChange(String key, Object oldValue, Object newValue)
    {
        synchronized (this.properties)
        {
            this.properties.put(key, newValue);
        }
        this.propertyChangeSupport.firePropertyChange(key, oldValue, newValue);
    }
}