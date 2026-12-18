package org.openstatic.routeput;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Test;
import org.openstatic.routeput.io.RoutePutOutputStream;

public class RoutePutOutputStreamTest
{
    @Test
    public void bulkWriteProducesOneFrameAndEmptyFlushProducesNone() throws Exception
    {
        RoutePutChannel channel = RoutePutChannel.getChannel("binary-test-" + UUID.randomUUID());
        List<RoutePutMessage> frames = new CopyOnWriteArrayList<>();
        channel.addMessageListener((session, message) -> frames.add(message));
        byte[] data = new byte[16384];
        new java.util.Random(12).nextBytes(data);
        try (RoutePutOutputStream output = new RoutePutOutputStream(channel, 42))
        {
            output.setSourceId("sender");
            output.setTargetId("receiver");
            output.write(data);
            output.flush();
            assertEquals(1, frames.size());
            RoutePutMessage frame = frames.get(0);
            assertArrayEquals(data, Base64.getDecoder().decode(frame.getString("data")));
            assertEquals(42, frame.optMetaField("pipeNumber", 0));
            assertEquals("sender", frame.getSourceId());
            assertEquals("receiver", frame.getTargetId());
        }
        assertEquals(1, frames.size());
    }

    @Test
    public void closeFlushesPartialFrameAndRejectsSubsequentWrites() throws Exception
    {
        RoutePutChannel channel = RoutePutChannel.getChannel("binary-test-" + UUID.randomUUID());
        List<RoutePutMessage> frames = new CopyOnWriteArrayList<>();
        channel.addMessageListener((session, message) -> frames.add(message));
        RoutePutOutputStream output = new RoutePutOutputStream(channel, 1);
        output.write(new byte[] {0, (byte) 255, 5}, 1, 2);
        output.close();
        output.close();
        assertEquals(1, frames.size());
        assertArrayEquals(new byte[] {(byte) 255, 5}, Base64.getDecoder().decode(frames.get(0).getString("data")));
        assertThrows(IOException.class, () -> output.write(1));
        assertThrows(IOException.class, () -> output.write(new byte[] {1}));
    }

    @Test(timeout = 5000)
    public void partialWritesAutoFlushWithoutClosingStream() throws Exception
    {
        RoutePutChannel channel = RoutePutChannel.getChannel("binary-test-" + UUID.randomUUID());
        java.util.concurrent.CountDownLatch flushed = new java.util.concurrent.CountDownLatch(1);
        channel.addMessageListener((session, message) -> flushed.countDown());
        try (RoutePutOutputStream output = new RoutePutOutputStream(channel, 1))
        {
            output.write(7);
            assertTrue(flushed.await(3, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    public void framesGoThroughTheGivenSessionInsteadOfTheLocalChannel() throws Exception
    {
        RoutePutChannel channel = RoutePutChannel.getChannel("binary-test-" + UUID.randomUUID());
        List<RoutePutMessage> routedLocally = new CopyOnWriteArrayList<>();
        channel.addMessageListener((session, message) -> routedLocally.add(message));
        List<RoutePutMessage> sent = new CopyOnWriteArrayList<>();
        RoutePutSession client = (RoutePutSession) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {RoutePutSession.class}, (proxy, method, args) -> {
                if ("send".equals(method.getName()))
                    sent.add((RoutePutMessage) args[0]);
                return null;
            });
        try (RoutePutOutputStream output = new RoutePutOutputStream(client, channel, 0))
        {
            output.write(new byte[] {'l', 's', '\n'});
            output.flush();
        }
        assertTrue(routedLocally.isEmpty());
        assertEquals(1, sent.size());
        RoutePutMessage frame = sent.get(0);
        assertArrayEquals(new byte[] {'l', 's', '\n'}, Base64.getDecoder().decode(frame.getString("data")));
        assertEquals(channel.getName(), frame.getChannel());
        assertEquals(0, frame.optMetaField("pipeNumber", -1));
        assertFalse(frame.hasTargetId());
    }
}
