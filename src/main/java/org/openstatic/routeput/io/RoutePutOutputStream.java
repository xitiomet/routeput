package org.openstatic.routeput.io;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import org.openstatic.routeput.RoutePutChannel;
import org.openstatic.routeput.RoutePutMessage;
import org.openstatic.routeput.RoutePutSession;
import org.openstatic.routeput.RoutePutServer;

public class RoutePutOutputStream extends OutputStream implements Runnable
{
    private ByteArrayOutputStream baos;
    private Thread autoFlush;
    private boolean closed;
    private RoutePutChannel channel;
    private RoutePutSession session;
    private String targetId;
    private String sourceId;
    private int pipeNumber;

    public RoutePutOutputStream(RoutePutChannel channel)
    {
        this(channel, 0);
    }

    // pipe numbers allow you to have multiple logical streams over the same channel
    public RoutePutOutputStream(RoutePutChannel channel, int pipeNumber)
    {
        this(null, channel, pipeNumber);
    }

    // Sends each frame through session (e.g. a RoutePutClient) instead of routing it through the local channel.
    // A client needs this for frames without a target: the local channel only routes those to its own members,
    // and never back up the client's link to the server.
    public RoutePutOutputStream(RoutePutSession session, RoutePutChannel channel, int pipeNumber)
    {
        this.session = session;
        this.pipeNumber = pipeNumber;
        this.baos = new ByteArrayOutputStream();
        this.channel = channel;
        this.closed = false;
        this.targetId = null;
        this.sourceId = RoutePutChannel.getMasterConnectionId();
        this.autoFlush = new Thread(this);
        this.autoFlush.setDaemon(true);
        this.autoFlush.start();
    }

    // set the pipe number
    public void setPipeNumber(int pipeNumber)
    {
        this.pipeNumber = pipeNumber;
    }

    public int getPipeNumber()
    {
        return this.pipeNumber;
    }
    
    public void setTargetId(String connectionId)
    {
        this.targetId = connectionId;
    }

    public void setSourceId(String connectionId)
    {
        this.sourceId = connectionId;
    }

    @Override
    public synchronized void write(int b) throws IOException
    {
        if (this.closed)
            throw new IOException("Stream is closed");
        this.baos.write(b);
        if (this.baos.size() >= 256)
        {
            this.flush();
        }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException
    {
        if (this.closed)
            throw new IOException("Stream is closed");
        this.baos.write(b, off, len);
        if (this.baos.size() >= 256)
        {
            this.flush();
        }
    }
    
    @Override
    public void flush()
    {
        synchronized(this)
        {
            if (this.closed || this.baos.size() == 0)
                return;
            RoutePutMessage msg = new RoutePutMessage();
            msg.setType(RoutePutMessage.TYPE_BINARY_STREAM);
            msg.setChannel(this.channel);
            if (this.targetId != null)
            {
                msg.setTargetId(this.targetId);
            }
            if (this.sourceId != null)
            {
                msg.setSourceId(this.sourceId);
            }
            msg.setMetaField("log",false);
            msg.setMetaField("pipeNumber", this.pipeNumber);
            msg.put("data", java.util.Base64.getEncoder().encodeToString(this.baos.toByteArray()));
            this.baos.reset();
            if (this.session != null)
                this.session.send(msg);
            else
                this.channel.onMessage(null, msg);
        }
    }

    @Override
    public void run()
    {
        try
        {
            synchronized(this)
            {
                while (!this.closed)
                {
                    this.wait(1500);
                    if (!this.closed)
                        this.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            RoutePutServer.logError("Binary stream auto-flush failed", e);
        }
    }

    @Override
    public synchronized void close() throws IOException
    {
        if (this.closed)
            return;
        try
        {
            this.flush();
        } finally {
            this.closed = true;
            this.notifyAll();
        }
        super.close();
    }
}