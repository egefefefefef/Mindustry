import arc.net.Connection;
import arc.net.NetListener;
import arc.net.Server;
import arc.struct.Seq;
import mindustry.core.Version;
import mindustry.game.caves.CaveRelayLink;
import mindustry.net.ArcNetProvider;
import mindustry.net.Net;
import mindustry.net.Packets.ConnectPacket;
import mindustry.net.Packets.StreamBegin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.*;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/** Fault-injection tests of the isolated relay leg, not gameplay. */
class CaveRelayLinkTests{
    @BeforeAll static void init(){ ApplicationTests.launchApplication(); }

    @Test void stalledReceiverCannotCreateAnUnboundedQueue() throws Exception{
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int port;
        try(var tcp = new ServerSocket(0, 1, loopback)){
            port = tcp.getLocalPort();
            try(var udp = new DatagramSocket(new InetSocketAddress(loopback, port))){ assertEquals(port, udp.getLocalPort()); }
        }
        var server = new Server(1_000_000, 25000, new ArcNetProvider.PacketSerializer(true));
        var connected = new CountDownLatch(1);
        var connection = new AtomicReference<Connection>();
        server.addListener(new NetListener(){
            @Override public void connected(Connection con){ connection.set(con); connected.countDown(); }
        });
        var endpoint = new InetSocketAddress(loopback, port);
        server.bind(endpoint, endpoint);
        Thread serverThread = new Thread(server::run, "Fault injection server");
        serverThread.setDaemon(true);
        serverThread.start();
        var transportsSeen = new CountDownLatch(2);
        var tcpSeen = new AtomicBoolean();
        var udpSeen = new AtomicBoolean();
        var receiverEntered = new CountDownLatch(1);
        var releaseReceiver = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var closeCount = new AtomicInteger();
        CaveRelayLink relay = null;
        try{
            var source = new ConnectPacket();
            source.uuid = Base64.getEncoder().encodeToString(new byte[8]);
            source.usid = "source-session";
            source.name = "Player";
            source.locale = "en";
            source.versionType = Version.type;
            source.mods = new Seq<>();
            relay = CaveRelayLink.open(port, 10000, "A".repeat(43), source, frame -> {
                if(transportsSeen.getCount() > 0){
                    if(frame.reliable()) tcpSeen.set(true); else udpSeen.set(true);
                    transportsSeen.countDown();
                    return;
                }
                receiverEntered.countDown();
                try{ releaseReceiver.await(); }catch(InterruptedException interrupted){ Thread.currentThread().interrupt(); }
            }, () -> { closeCount.incrementAndGet(); closed.countDown(); });
            assertTrue(connected.await(10, TimeUnit.SECONDS));
            var first = new StreamBegin(); first.type = (byte)Net.packetIdWorldStream; first.total = 0;
            assertTrue(connection.get().sendTCP(first) > 0);
            assertTrue(connection.get().sendUDP(first) > 0);
            assertTrue(transportsSeen.await(10, TimeUnit.SECONDS));
            assertTrue(tcpSeen.get(), "TCP must remain reliable");
            assertTrue(udpSeen.get(), "UDP must remain unreliable");
            assertTrue(connection.get().sendTCP(first) > 0);
            assertTrue(receiverEntered.await(10, TimeUnit.SECONDS));
            for(int i = 0; i < 400; i++){
                var frame = new StreamBegin(); frame.type = (byte)Net.packetIdWorldStream; frame.total = 0;
                if(connection.get().sendTCP(frame) <= 0) break;
            }
            assertTrue(closed.await(15, TimeUnit.SECONDS), "Overflow must fail closed");
            assertTrue(relay.isClosed());
            relay.close();
            assertEquals(1, closeCount.get(), "Close notification is exactly once");
        }finally{
            releaseReceiver.countDown();
            if(relay != null) relay.close();
            server.stop();
            serverThread.join(5000);
            server.dispose();
        }
    }
}
