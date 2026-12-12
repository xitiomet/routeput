package org.openstatic.routeput.io;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import org.openstatic.routeput.RoutePutChannel;
import org.openstatic.routeput.RoutePutMessage;
import org.openstatic.routeput.RoutePutSession;

public class RoutePutOutputStream extends OutputStream implements Runnable
{
    private ByteArrayOutputStream baos;
    private Thread autoFlush;
    private boolean closed;
    private RoutePutChannel channel;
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
        this.pipeNumber = pipeNumber;
        this.baos = new ByteArrayOutputStream();
        this.channel = channel;
        this.closed = false;
        this.targetId = null;
        this.sourceId = RoutePutChannel.getMasterConnectionId();
        this.autoFlush = new Thread(this);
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
    public void write(int b) throws IOException
    {
        synchronized(this)
        {
            this.baos.write(b);
        }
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
            this.channel.onMessage(null, msg);
        }
    }

    @Override
    public void run()
    {
        while(!this.closed)
        {
            try
            {
                while (this.baos.size() == 0 && !this.closed)
                {
                    Thread.sleep(1500);
                }
                if (this.baos.size() > 0)
                {
                    this.flush();
                }
            } catch (Exception e) {

            }
        }
    }

    @Override
    public void close() throws IOException
    {
        super.close();
        this.closed = true;
    }
}