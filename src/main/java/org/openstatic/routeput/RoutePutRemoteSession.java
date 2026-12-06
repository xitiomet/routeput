package org.openstatic.routeput;

import java.util.Vector;
import java.util.stream.Collectors;
import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import org.openstatic.routeput.util.JSONTools;

/*
    This class is meant to represent a remote session in the RoutePut system, 
    typically corresponding to a client connected through an upstream server.
    Or a client connected to a remote server.
*/

public class RoutePutRemoteSession implements RoutePutSession
{
    private static ConcurrentHashMap<String, RoutePutRemoteSession> sessions;
    private static Thread deadSessionSweeper;

    private PropertyChangeSupport propertyChangeSupport;
    private String connectionId;
    private Vector<RoutePutMessageListener> listeners;
    private RoutePutSession parent;
    private String remoteIP;
    private RoutePutChannel defaultChannel;
    // Swapped wholesale on ConnectionStatus; read it once into a local before locking on it.
    private volatile JSONObject properties;
    private long rxPackets;
    private long txPackets;
    private long lastReceived;

    public static synchronized void init()
    {
        if (RoutePutRemoteSession.sessions == null)
        {
            RoutePutRemoteSession.sessions = new ConcurrentHashMap<String, RoutePutRemoteSession>();
        }
        // Only run the sweeper while the process is meant to keep running; otherwise
        // client-library callers (keep_running=false) would respawn a thread that
        // exits immediately on every routed message.
        if (RoutePutMain.keep_running)
        {
            if (RoutePutRemoteSession.deadSessionSweeper == null || !RoutePutRemoteSession.deadSessionSweeper.isAlive())
            {
                spawnDeadSessionSweeper();
            }
        }
    }

    private static void spawnDeadSessionSweeper()
    {
        RoutePutRemoteSession.deadSessionSweeper = new Thread() {
            public void run() 
            {
                RoutePutMain.log("info", "Dead remote session sweeper started.");
                while (RoutePutMain.keep_running && this == RoutePutRemoteSession.deadSessionSweeper) 
                {
                    try 
                    {
                        Thread.sleep(60000); // Sweep every 60 seconds
                        RoutePutServer server = RoutePutServer.instance;
                        RoutePutRemoteSession.sessions.forEach((connectionId, session) -> {
                            if (server != null && session.hasParent(server.apiServlet))
                            {
                                long idleDestruct = session.getProperties().optLong("_idleDestruct", 900000l);
                                if (session.getIdle() > idleDestruct && idleDestruct > 0) 
                                {
                                    RoutePutChannel.removeFromAllChannels(session);
                                    RoutePutRemoteSession.sessions.remove(connectionId);
                                    RoutePutMain.log("info", "Removed idle remote session: " + connectionId);
                                }
                            }
                        });
                        // A client has no RoutePutServer.everySecond loop, so resync our own
                        // children to each peer from here; the server drives the same sweep there.
                        if (server == null)
                        {
                            RoutePutChannel.syncAllChannelMembers();
                        }
                        //RoutePutMain.log("info", "Swept for dead remote sessions.");
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                RoutePutMain.log("info", "Dead remote session sweeper stopped.");
            }
        };
        RoutePutRemoteSession.deadSessionSweeper.setDaemon(true);
        RoutePutRemoteSession.deadSessionSweeper.start();
    }

    public static Collection<RoutePutRemoteSession> getAllRemoteSessions()
    {
        init();
        return RoutePutRemoteSession.sessions.values();
    }

    public static boolean isInitialized() 
    {
        return RoutePutRemoteSession.sessions != null;
    }

    public static synchronized RoutePutRemoteSession handleRoutedMessage(RoutePutSession parent, RoutePutMessage jo)
    {
        init();
        String sourceId = jo.getSourceId();
        if (jo.isType(RoutePutMessage.TYPE_CONNECTION_STATUS)) 
        {
            boolean c = jo.getRoutePutMeta().optBoolean("connected", false);
            if (c) {
                // If this is a message notifying us that a downstream client connected
                // lets find that connection or create it and pass the message off.
                RoutePutRemoteSession remoteSession = null;
                if (RoutePutRemoteSession.sessions.containsKey(sourceId)) {
                    remoteSession = RoutePutRemoteSession.sessions.get(sourceId);
                    // The session may now be reachable through a different link; keep the
                    // parent current so a later drop of that link cleans this session up.
                    remoteSession.reparent(parent);
                } else {
                    final RoutePutRemoteSession finalRemoteSession = new RoutePutRemoteSession(parent, sourceId);
                    remoteSession = finalRemoteSession;
                    RoutePutRemoteSession.sessions.put(sourceId, remoteSession);
                }
                remoteSession.handleMessage(jo);
                return remoteSession;
            } else {
                // Seems like this is a disconnect message, lets just remove the connection
                // and pass that status along.
                if (RoutePutRemoteSession.sessions.containsKey(sourceId)) {
                    RoutePutRemoteSession remoteSession = RoutePutRemoteSession.sessions.get(sourceId);
                    remoteSession.handleMessage(jo);
                    return remoteSession;
                    // If this is the last channel lets get rid of this connection entirely
                }
            }
        } else {
            // looks like this is a normal message for a stored remote connection
            RoutePutRemoteSession remoteSession = null;
            if (RoutePutRemoteSession.sessions.containsKey(sourceId)) 
            {
                remoteSession = RoutePutRemoteSession.sessions.get(sourceId);
                remoteSession.handleMessage(jo);
                return remoteSession;
            }
        }
        return null;
    }

    public RoutePutRemoteSession(RoutePutSession parent, String connectionId)
    {
        this.propertyChangeSupport = new PropertyChangeSupport(this);
        this.parent = parent;
        this.rxPackets = 0;
        this.txPackets = 0;
        this.connectionId = connectionId;
        this.listeners = new Vector<RoutePutMessageListener>();
        this.defaultChannel = parent.getDefaultChannel();
        this.properties = new JSONObject();
        this.lastReceived = System.currentTimeMillis();
    }

    protected void touch()
    {
        this.lastReceived = System.currentTimeMillis();
    }

    // Point this session at the link it is currently reachable through so parent-drop cleanup finds it.
    protected void reparent(RoutePutSession newParent)
    {
        if (newParent != null && this.parent != newParent)
        {
            this.parent = newParent;
        }
    }

    private void handleMessage(RoutePutMessage m) 
    {
        if (this.connectionId.equals(m.getSourceId()))
        {
            this.rxPackets++;
            this.touch();
            RoutePutChannel msgChannel = m.getRoutePutChannel();
            if (m.isType(RoutePutMessage.TYPE_CONNECTION_STATUS)) 
            {
                boolean connected = m.getRoutePutMeta().optBoolean("connected", false);
                if (m.hasMetaField("properties"))
                {
                    JSONObject adopted = m.getRoutePutMeta().optJSONObject("properties");
                    if (adopted != null)
                        this.properties = adopted;
                }
                this.remoteIP = m.getRoutePutMeta().optString("remoteIP", "?.?.?.?");
                if (this.defaultChannel == null) 
                {
                    this.defaultChannel = msgChannel;
                }
                if (connected) {
                    msgChannel.addMember(this);
                } else {
                    msgChannel.removeMember(this);
                }
            } else if (m.isType(RoutePutMessage.TYPE_PROPERTY_CHANGE)) {
                RoutePutServer.logWarning("PROPERTY_CHANGE message hit remote session " + this.connectionId);
            } else {
                msgChannel.onMessage(this, m);
                for (RoutePutMessageListener r : new java.util.ArrayList<RoutePutMessageListener>(RoutePutRemoteSession.this.listeners)) {
                    try {
                        r.onMessage(this, m);
                    } catch (Exception e) {
                        RoutePutServer.logListenerFailure(r, e);
                    }
                }
            }
        } else {
            RoutePutServer
                    .logWarning("PACKET LOST (RoutePutRemoteSession asked to handle stray packet): " + m.toString());
        }
    }

    @Override
    public void firePropertyChange(String key, Object oldValue, Object newValue)
    {
        JSONObject props = this.properties;
        synchronized (props)
        {
            props.put(key, newValue);
        }
        this.propertyChangeSupport.firePropertyChange(key, oldValue, newValue);
    }

    @Override
    public boolean isConnected() 
    {
        return this.parent.isConnected() && (RoutePutChannel.channelsWithMember(this).size() > 0);
    }

    public void addMessageListener(RoutePutMessageListener r) 
    {
        if (!this.listeners.contains(r)) 
        {
            this.listeners.add(r);
        }
    }

    public void removeMessageListener(RoutePutMessageListener r) 
    {
        if (this.listeners.contains(r))
        {
            this.listeners.remove(r);
        }
    }

    public RoutePutSession getParent() 
    {
        return this.parent;
    }

    public boolean hasParent(RoutePutSession session) 
    {
        return this.parent == session;
    }

    public static Collection<RoutePutRemoteSession> children(RoutePutSession parent) 
    {
        init();
        return RoutePutRemoteSession.sessions.values().stream().filter((c) -> (c.hasParent(parent)))
                .collect(Collectors.toList());
    }

    // Move every child of oldParent onto newParent after a same-id reconnect takes over the link.
    public static void reparentChildren(RoutePutSession oldParent, RoutePutSession newParent)
    {
        if (RoutePutRemoteSession.sessions == null || oldParent == null || newParent == null || oldParent == newParent)
            return;
        RoutePutRemoteSession.sessions.values().stream()
            .filter((c) -> c.hasParent(oldParent))
            .forEach((c) -> c.reparent(newParent));
    }

    // Reconcile the children reachable through `link` against the roster its peer advertised
    // (a TYPE_MEMBER_SYNC, or the handshake channelMembers). A peer only resyncs its own
    // children, so we act only when the sender (srcId) reaches us through `link` rather than
    // being one of our own children echoed back, and only after confirming every listed member
    // we already hold is parented to that same link. Prunes any remote session on `link` in
    // `channel` the roster no longer lists; never touches members reached another way or self.
    public static void reconcileChildren(RoutePutSession link, String srcId, RoutePutChannel channel, JSONArray roster)
    {
        if (RoutePutRemoteSession.sessions == null || link == null || srcId == null || channel == null)
            return;
        // The sender must be the parent on this link, not one of our own children echoed back.
        if (isChild(link, srcId))
            return;
        java.util.HashSet<String> childIds = new java.util.HashSet<String>();
        if (roster != null)
        {
            for (int i = 0; i < roster.length(); i++)
            {
                String mid = roster.optString(i, null);
                if (mid != null) childIds.add(mid);
            }
        }
        childIds.add(link.getConnectionId());
        // Every claimed child we already hold must be reachable through this same link,
        // otherwise the roster does not describe this sender's children; make no change.
        for (String id : childIds)
        {
            RoutePutRemoteSession known = RoutePutRemoteSession.sessions.get(id);
            if (known != null && !known.hasParent(link))
                return;
        }
        for (RoutePutSession m : new java.util.ArrayList<RoutePutSession>(channel.getMembers()))
        {
            if (m instanceof RoutePutRemoteSession && ((RoutePutRemoteSession) m).hasParent(link)
                && !childIds.contains(m.getConnectionId()))
            {
                channel.removeMember(m);
                if (RoutePutChannel.channelsWithMember(m).size() == 0)
                {
                    RoutePutRemoteSession.sessions.remove(m.getConnectionId());
                }
            }
        }
    }

    public static boolean isChild(RoutePutSession parent, String childConnectionId)
    {
        if (RoutePutRemoteSession.sessions != null && parent != null && childConnectionId != null)
        {
            if (RoutePutRemoteSession.sessions.containsKey(childConnectionId)) 
            {
                return RoutePutRemoteSession.sessions.get(childConnectionId).hasParent(parent);
            } else {
                return false;
            }
        } else {
            return false;
        }
    }

    public static RoutePutRemoteSession findRemoteSession(String childConnectionId)
    {
        return RoutePutRemoteSession.sessions.get(childConnectionId);
    }

    public static RoutePutRemoteSession findRemoteSessionFor(RoutePutSession parent, String connectionId)
    {
        RoutePutRemoteSession candidate = RoutePutRemoteSession.sessions.get(connectionId);
        if (candidate != null && candidate.hasParent(parent))
        {
            return candidate;
        }
        return null;
    }

    public Collection<RoutePutMessageListener> getMessageListeners()
    {
        return this.listeners;
    }

    public boolean hasMessageListener(RoutePutMessageListener r)
    {
        return this.listeners.contains(r);
    }

    public void send(RoutePutMessage jo)
    {
        RoutePutMessage msg = jo.forTarget(this);
        msg.setChannelIfNull(this.getDefaultChannel());
        this.getParent().send(jo);
        this.txPackets++;
    }

    public String getRemoteIP()
    {
        return this.remoteIP;
    }

    public String getConnectionId()
    {
        return this.connectionId;
    }

    @Override
    public RoutePutChannel getDefaultChannel()
    {
        return this.defaultChannel;
    }

    public long getIdle() {
        return System.currentTimeMillis() - this.lastReceived;
    }

    @Override
    public JSONObject toJSONObject()
    {
        JSONObject jo = new JSONObject();
        jo.put("connectionId", this.connectionId);
        if (this.defaultChannel != null)
        {
            jo.put("defaultChannel", this.defaultChannel.getName());
        }
        List<String> channels = RoutePutChannel.channelsWithMember(this).stream().map((c) -> {
            return c.getName();
        }).collect(Collectors.toList());
        jo.put("channels", new JSONArray(channels));
        // jo.put("upgradeHeaders", this.upgradeHeaders);
        jo.put("properties", JSONTools.snapshot(this.properties));
        jo.put("idle", getIdle());
        if (this.rxPackets > 0) {
            jo.put("rx", this.rxPackets);
        }
        if (this.txPackets > 0) {
            jo.put("tx", this.txPackets);
        }
        return jo;
    }

    @Override
    public boolean isRootConnection()
    {
        return false;
    }

    @Override
    public boolean containsConnectionId(String connectionId)
    {
        return this.connectionId.equals(connectionId);
    }

    @Override
    public JSONObject getProperties()
    {
        JSONObject props = this.properties;
        // Read these first: the properties lock must stay a leaf (nothing else acquired while held).
        boolean parentConnected = this.parent.isConnected();
        String parentConnectionId = this.parent.getConnectionId();
        int listenerCount = this.listeners.size();
        synchronized (props)
        {
            if (this.remoteIP != null)
                props.put("_remoteIP", this.remoteIP);
            props.put("_parentConnected", parentConnected);
            props.put("_parentConnectionId", parentConnectionId);
            props.put("_class", "RoutePutRemoteSession");
            props.put("_listeners", listenerCount);
        }
        return props;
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
}