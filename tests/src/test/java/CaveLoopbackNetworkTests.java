import arc.net.Server;
import mindustry.net.ArcNetProvider;
import mindustry.net.Packets.StreamBegin;
import mindustry.gen.SendChatMessageCallPacket;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.*;
import java.nio.channels.DatagramChannel;
import java.nio.channels.ServerSocketChannel;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A transport prerequisite only: this does not start a cave world, authenticate
 * players, route packets, or enable cave gameplay in multiplayer.
 */
class CaveLoopbackNetworkTests{
    @BeforeAll static void init(){ ApplicationTests.launchApplication(); }

    private static Object field(Object target, String name) throws Exception{
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test void packetDirectionFollowsEndpointEvenWhenParentIsServer(){
        var client = new ArcNetProvider.PacketSerializer(false);
        var server = new ArcNetProvider.PacketSerializer(true);
        var source = new StreamBegin();
        source.id = 42; source.total = 100; source.type = 2;
        ByteBuffer wire = ByteBuffer.allocate(1024);
        server.write(wire, source);
        wire.flip();
        Object packet = client.read(wire.duplicate());
        assertTrue(packet instanceof StreamBegin);
        var received = (StreamBegin)packet;
        assertEquals(source.id, received.id);
        assertEquals(source.total, received.total);
        assertThrows(RuntimeException.class, () -> server.read(wire.duplicate()),
            "Server endpoint must reject client-only packets");
    }

    @Test void relayKeepsGeneratedPacketBytesWithoutDecodingInTheWrongWorld(){
        var sender = new ArcNetProvider.PacketSerializer(false);
        var relayInbound = new ArcNetProvider.PacketSerializer(true, true);
        var destination = new ArcNetProvider.PacketSerializer(true);
        var message = new SendChatMessageCallPacket();
        message.message = "A generated call should remain intact ".repeat(20);
        ByteBuffer original = ByteBuffer.allocate(4096);
        sender.write(original, message);
        original.flip();
        Object retained = relayInbound.read(original.duplicate());
        assertTrue(retained instanceof ArcNetProvider.PacketSerializer.WirePacket);
        assertEquals(original.remaining(), ((ArcNetProvider.PacketSerializer.WirePacket)retained).size());
        ByteBuffer forwarded = ByteBuffer.allocate(4096);
        sender.write(forwarded, retained);
        forwarded.flip();
        assertEquals(original, forwarded, "Compressed packet must remain byte-for-byte unchanged");
        Object result = destination.read(forwarded);
        assertTrue(result instanceof SendChatMessageCallPacket);
        var received = (SendChatMessageCallPacket)result;
        received.handled();
        assertEquals(message.message, received.message);
        var decoded = (SendChatMessageCallPacket)destination.decode((ArcNetProvider.PacketSerializer.WirePacket)retained);
        decoded.handled();
        assertEquals(message.message, decoded.message, "Unrouted frames decode in the owning server world");
        assertThrows(RuntimeException.class, () -> destination.write(ByteBuffer.allocate(4096), retained),
            "Client-to-server call cannot be sent toward a client");

        ByteBuffer truncated = ByteBuffer.wrap(new byte[]{original.get(0), 0, 10, 0, 1});
        assertThrows(RuntimeException.class, () -> relayInbound.read(truncated));
        ByteBuffer badCompression = ByteBuffer.wrap(new byte[]{original.get(0), 0, 1, 2, 0});
        assertThrows(RuntimeException.class, () -> relayInbound.read(badCompression));
    }

    @Test void isolatedProviderBindsBothProtocolsToLoopbackWithoutLanDiscovery() throws Exception{
        var provider = new ArcNetProvider(true);
        var server = (Server)field(provider, "server");
        // Port zero would give TCP and UDP different ports, so the isolated
        // provider requires an explicit shared port instead.
        assertThrows(java.io.IOException.class, () -> provider.hostServer(0));
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int port;
        try(var tcp = new ServerSocket(0, 1, loopback)){
            port = tcp.getLocalPort();
            // Reserve both protocols while selecting an otherwise unused port.
            try(var udp = new DatagramSocket(new InetSocketAddress(loopback, port))){
                assertEquals(port, udp.getLocalPort());
            }
        }
        try{
            provider.hostServer(port);
            var tcpChannel = (ServerSocketChannel)field(server, "serverChannel");
            var udpChannel = (DatagramChannel)field(field(server, "udp"), "datagramChannel");
            var tcpAddress = (InetSocketAddress)tcpChannel.getLocalAddress();
            var udpAddress = (InetSocketAddress)udpChannel.getLocalAddress();
            assertEquals(loopback, tcpAddress.getAddress());
            assertEquals(loopback, udpAddress.getAddress());
            assertEquals(port, tcpAddress.getPort());
            assertEquals(port, udpAddress.getPort());
            Field multicast = Server.class.getDeclaredField("multicastGroup");
            multicast.setAccessible(true);
            assertNull(multicast.get(server), "Private listeners must not advertise over LAN multicast");
            try(Socket socket = new Socket()){
                socket.connect(tcpAddress, 2000);
                assertTrue(socket.isConnected());
            }
        }finally{
            Thread thread = (Thread)field(provider, "serverThread");
            // Arc Server.run resets its shutdown flag at entry. A stop issued
            // before that entry can be lost, so retry until the thread exits.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do{
                server.stop();
                if(thread != null) thread.join(100);
            }while(thread != null && thread.isAlive() && System.nanoTime() < deadline);
            if(thread != null) assertFalse(thread.isAlive(), "Network thread must stop");
        }
    }

    @Test void normalProviderStillConfiguresMulticast() throws Exception{
        var provider = new ArcNetProvider();
        var server = (Server)field(provider, "server");
        try{
            Field multicast = Server.class.getDeclaredField("multicastGroup");
            multicast.setAccessible(true);
            assertNotNull(multicast.get(server), "Normal server discovery must remain unchanged");
        }finally{
            server.stop();
        }
    }
}
