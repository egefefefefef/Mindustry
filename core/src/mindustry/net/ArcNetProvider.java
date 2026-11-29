package mindustry.net;

import arc.*;
import arc.func.*;
import arc.math.*;
import arc.net.*;
import arc.net.FrameworkMessage.*;
import arc.net.Server.*;
import arc.net.dns.*;
import arc.struct.*;
import arc.util.*;
import arc.util.Log.*;
import arc.util.io.*;
import mindustry.*;
import mindustry.game.EventType.*;
import mindustry.net.Administration.*;
import mindustry.net.Net.*;
import mindustry.net.Packets.*;
import net.jpountz.lz4.*;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.concurrent.*;

import static mindustry.Vars.*;

public class ArcNetProvider implements NetProvider{
    public static final int clientReadBufferSize = 25_000;

    final Client client;
    final Prov<DatagramPacket> packetSupplier = () -> new DatagramPacket(new byte[512], 512);

    final Server server;
    final CopyOnWriteArrayList<ArcConnection> connections = new CopyOnWriteArrayList<>();
    Thread serverThread;

    private static final LZ4SafeDecompressor decompressor = LZ4Factory.fastestInstance().safeDecompressor();
    private static final LZ4Compressor compressor = LZ4Factory.fastestInstance().fastCompressor();
    private static final ThreadLocal<Seq<Connection>> writeConnections = Threads.local(Seq::new);

    private volatile int playerLimitCache, packetSpamLimit;
    private Ratekeeper clientUdpErrorRate = new Ratekeeper();
    private final boolean loopbackOnly;
    private final boolean caveRoutingEnabled;
    private final PacketSerializer localServerDecoder = new PacketSerializer(true);

    /** Normal player-hosted and dedicated servers retain the standard public bind. */
    public ArcNetProvider(){
        this(false);
    }

    /**
     * Restrict the server listener and discovery to the local machine. This is
     * infrastructure for an isolated second world, not authentication: other
     * local processes can still connect. Never expose this as a player-facing
     * cave server until an authenticated router and transaction protocol exist.
     */
    public ArcNetProvider(boolean loopbackOnly){
        this(loopbackOnly, false);
    }

    /**
     * Opt in before binding to retain incoming server frames for an isolated
     * world router. This is not a playable handoff and must not be enabled by
     * gameplay until ownership, world switch and recovery are coordinated.
     */
    public ArcNetProvider(boolean loopbackOnly, boolean caveRoutingEnabled){
        this.loopbackOnly = loopbackOnly;
        this.caveRoutingEnabled = caveRoutingEnabled;
        ArcNet.errorHandler = e -> {
            if(Log.level == LogLevel.debug){
                var finalCause = Strings.getFinalCause(e);

                //"connection is closed" is a pointless annoying error that should not be logged
                if(!"Connection is closed.".equals(finalCause.getMessage())){
                    Log.debug(Strings.getStackTrace(e));
                }
            }
        };

        //fetch this in the main thread to prevent threading issues
        Events.run(Trigger.update, () -> {
            playerLimitCache = netServer.admins.getPlayerLimit();
            packetSpamLimit = Config.packetSpamLimit.num();
        });

        client = new Client(16384, clientReadBufferSize, new PacketSerializer(false)){
            @Override
            public void handleNetException(ArcNetException e){
                //allow occasional UDP network errors
                if(net.client() && e.getMessage() != null && e.getMessage().contains("UDP deserialization") && clientUdpErrorRate.allow(5000, 5)){
                    Log.err("UDP network error", e);
                }else{
                    super.handleNetException(e);
                }
            }
        };
        client.setDiscoveryPacket(packetSupplier);
        client.addListener(new NetListener(){
            @Override
            public void connected(Connection connection){
                Connect c = new Connect();
                c.addressTCP = connection.getRemoteAddressTCP().getAddress().getHostAddress();
                if(connection.getRemoteAddressTCP() != null) c.addressTCP = connection.getRemoteAddressTCP().toString();

                Core.app.post(() -> net.handleClientReceived(c));
            }

            @Override
            public void disconnected(Connection connection, DcReason reason){
                if(connection.getLastProtocolError() != null){
                    netClient.setQuiet();
                }

                Disconnect c = new Disconnect();
                c.reason = reason.toString();
                Core.app.post(() -> net.handleClientReceived(c));
            }

            @Override
            public void received(Connection connection, Object object){
                if(!(object instanceof Packet p)) return;

                Core.app.post(() -> {
                    try{
                        net.handleClientReceived(p);
                    }catch(Throwable e){
                        net.handleException(e);
                    }
                });

            }
        });

        //include extra 16kb headroom for when the write buffer is full
        server = new Server(clientReadBufferSize + 16_000, 16384,
            caveRoutingEnabled ? new PacketSerializer(true, true, true) : new PacketSerializer(true));
        // A private worker must not advertise itself on the LAN.
        if(!loopbackOnly) server.setMulticast(multicastGroup, multicastPort);
        server.setDiscoveryHandler((address, handler) -> {
            ByteBuffer buffer = NetworkIO.writeServerData();
            int length = buffer.position();
            buffer.position(0);
            buffer.limit(length);
            handler.respond(buffer);
        });

        server.addListener(new NetListener(){

            @Override
            public void connected(Connection connection){
                String ip = connection.getRemoteAddressTCP().getAddress().getHostAddress();

                //kill connections above the limit to prevent spam
                if((playerLimitCache > 0 && server.getConnections().length > playerLimitCache) || netServer.admins.isDosBlacklisted(ip)){
                    Log.info("Closing connection @ - IP marked as a potential DOS attack.", ip);

                    connection.close(DcReason.closed);
                    return;
                }

                ArcConnection kn = new ArcConnection(ip, connection);

                Connect c = new Connect();
                c.addressTCP = ip;

                Log.debug("&bReceived connection: @", c.addressTCP);

                connection.setArbitraryData(kn);
                connections.add(kn);
                Core.app.post(() -> net.handleServerReceived(kn, c));
            }

            @Override
            public void disconnected(Connection connection, DcReason reason){
                if(!(connection.getArbitraryData() instanceof ArcConnection k)) return;

                Disconnect c = new Disconnect();
                c.reason = reason.toString();

                Core.app.post(() -> {
                    k.routeDisconnected();
                    net.handleServerReceived(k, c);
                    connections.remove(k);
                });
            }

            @Override
            public void received(Connection connection, Object object){
                if(!(connection.getArbitraryData() instanceof ArcConnection k)) return;

                if(packetSpamLimit > 0 && !k.packetRate.allow(3000, packetSpamLimit)){
                    Log.warn("Blacklisting IP '@' as potential DOS attack - packet spam.", k.address);
                    connection.close(DcReason.closed);
                    k.blacklist();
                    return;
                }

                if(!(object instanceof Packet) && !(object instanceof PacketSerializer.WirePacket)) return;

                Core.app.post(() -> {
                    try{
                        if(object instanceof PacketSerializer.WirePacket wire){
                            var route = k.caveRoute;
                            if(route != null){
                                route.receive(wire);
                            }else{
                                // Decode only when the frame belongs to the
                                // surface, on the owning game thread.
                                net.handleServerReceived(k, localServerDecoder.decode(wire));
                            }
                        }else{
                            net.handleServerReceived(k, (Packet)object);
                        }
                    }catch(Throwable e){
                        if(k.caveRoute != null){
                            Log.err("Closing cave-routed connection due to packet failure: " + k.address, e);
                            k.connection.close(DcReason.error);
                            return;
                        }
                        long time = Time.millis();
                        //only kick due to errors if there are two within a short span of time
                        if(Time.timeSinceMillis(k.lastErrorTime) < 2000){
                            k.connection.close(DcReason.error);
                            Log.err("Closing connection due to error: " + k.address + " / " + k.uuid, e);
                        }else{
                            k.lastErrorTime = time;
                            Log.err("Error reading packet from connection: " + k.address + " / " + k.uuid, e);
                        }
                    }
                });
            }
        });
    }

    @Override
    public void setConnectFilter(Server.ServerConnectFilter connectFilter){
        server.setConnectFilter(connectFilter);
    }

    @Override
    public @Nullable ServerConnectFilter getConnectFilter(){
        return server.getConnectFilter();
    }

    private static boolean isLocal(InetAddress addr){
        if(addr.isAnyLocalAddress() || addr.isLoopbackAddress()) return true;

        try{
            return NetworkInterface.getByInetAddress(addr) != null;
        }catch(Exception e){
            return false;
        }
    }

    @Override
    public void connectClient(String ip, int port, Runnable success){
        clientUdpErrorRate.reset();

        Threads.daemon(() -> {
            try{
                //just in case
                client.stop();

                Threads.daemon("Net Client", () -> {
                    try{
                        client.run();
                    }catch(Exception e){
                        if(!(e instanceof ClosedSelectorException)) net.handleException(e);
                    }
                });

                client.connect(5000, ip, port, port);
                success.run();
            }catch(Exception e){
                if(netClient.isConnecting()){
                    net.handleException(e);
                }
            }
        });
    }

    @Override
    public void disconnectClient(){
        clientUdpErrorRate.reset();
        client.close();
    }

    @Override
    public void sendClient(Object object, boolean reliable){
        try{
            if(reliable){
                client.sendTCP(object);
            }else{
                client.sendUDP(object);
            }
            //sending things can cause an under/overflow, catch it and disconnect instead of crashing
        }catch(BufferOverflowException | BufferUnderflowException e){
            net.showError(e);
        }
    }

    @Override
    public void pingHost(String address, int port, Cons<Host> valid, Cons<Exception> invalid){
        try{
            var host = pingHostImpl(address, port);
            Core.app.post(() -> valid.get(host));
        }catch(IOException e){
            if(port == Vars.port){
                for(var record : ArcDns.getSrvRecords("_mindustry._tcp." + address)){
                    try{
                        var host = pingHostImpl(record.target, record.port);
                        Core.app.post(() -> valid.get(host));
                        return;
                    }catch(IOException ignored){
                    }
                }
            }
            Core.app.post(() -> invalid.get(e));
        }
    }

    private Host pingHostImpl(String address, int port) throws IOException{
        try(DatagramSocket socket = new DatagramSocket()){
            long time = Time.millis();

            socket.send(new DatagramPacket(new byte[]{-2, 1}, 2, InetAddress.getByName(address), port));
            socket.setSoTimeout(2000);

            DatagramPacket packet = packetSupplier.get();
            socket.receive(packet);

            ByteBuffer buffer = ByteBuffer.wrap(packet.getData());
            Host host = NetworkIO.readServerData((int)Time.timeSinceMillis(time), packet.getAddress().getHostAddress(), buffer);
            host.port = port;
            return host;
        }
    }

    @Override
    public void discoverServers(Cons<Host> callback, Runnable done){
        Seq<InetAddress> foundAddresses = new Seq<>();
        long time = Time.millis();

        client.discoverHosts(port, multicastGroup, multicastPort, 3000, packet -> {
            synchronized(foundAddresses){
                try{
                    if(foundAddresses.contains(address -> address.equals(packet.getAddress()) || (isLocal(address) && isLocal(packet.getAddress())))){
                        return;
                    }
                    ByteBuffer buffer = ByteBuffer.wrap(packet.getData());
                    Host host = NetworkIO.readServerData((int)Time.timeSinceMillis(time), packet.getAddress().getHostAddress(), buffer);
                    Core.app.post(() -> callback.get(host));
                    foundAddresses.add(packet.getAddress());
                }catch(Exception e){
                    //don't crash when there's an error pinging a server or parsing data
                    e.printStackTrace();
                }
            }
        }, () -> Core.app.post(done));
    }

    @Override
    public void dispose(){
        disconnectClient();
        closeServer();
        try{
            client.dispose();
        }catch(IOException ignored){
        }
    }

    @Override
    public Iterable<ArcConnection> getConnections(){
        return connections;
    }

    @Override
    public void sendAllServer(Object object, Iterable<NetConnection> connections, boolean reliable){
        if(caveRoutingEnabled){
            NetProvider.super.sendAllServer(object, connections, reliable);
            return;
        }
        //build up list of underlying arcnet connections for faster bulk transfer
        var cons = writeConnections.get();
        cons.clear();
        for(var con : connections){
            if(con instanceof ArcConnection ac){
                cons.add(ac.connection);
            }
        }

        if(reliable){
            server.sendToAllTCP(object, cons);
        }else{
            server.sendToAllUDP(object, cons);
        }

        cons.clear();
    }

    @Override
    public void sendAllServer(Object object, boolean reliable){
        if(caveRoutingEnabled){
            NetProvider.super.sendAllServer(object, reliable);
            return;
        }
        if(reliable){
            server.sendToAllTCP(object);
        }else{
            server.sendToAllUDP(object);
        }
    }

    @Override
    public void sendExceptServer(NetConnection except, Object object, boolean reliable){
        if(caveRoutingEnabled){
            NetProvider.super.sendExceptServer(except, object, reliable);
            return;
        }
        if(!(except instanceof ArcConnection con)){
            NetProvider.super.sendExceptServer(except, object, reliable);
            return;
        }

        if(reliable){
            server.sendToAllExceptTCP(con.connection.getID(), object);
        }else{
            server.sendToAllExceptUDP(con.connection.getID(), object);
        }
    }

    /** Whether the server listener is restricted to IPv4 loopback and LAN discovery is disabled. */
    public boolean isLoopbackOnly(){ return loopbackOnly; }

    @Override
    public void hostServer(int port) throws IOException{
        connections.clear();
        if(loopbackOnly){
            // Using the same explicit IPv4 loopback address for TCP and UDP
            // avoids accidentally binding either channel to all interfaces.
            if(port < 1 || port > 65535) throw new IOException("Loopback server requires a nonzero port");
            var address = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
            server.bind(address, address);
        }else{
            server.bind(port, port);
        }

        serverThread = new Thread(() -> {
            try{
                server.run();
            }catch(Throwable e){
                if(!(e instanceof ClosedSelectorException)) Threads.throwAppException(e);
            }
        }, "Net Server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    @Override
    public void closeServer(){
        connections.clear();
        mainExecutor.submit(server::stop);
    }

    /**
     * An isolated-world frame sink. Installation is only one transport step:
     * a caller must quiesce and transactionally move the player first. The
     * game does not currently install one or enable multiplayer cave travel.
     */
    public interface CaveRoute{
        void receive(PacketSerializer.WirePacket frame) throws IOException;
        void disconnected();
    }

    public class ArcConnection extends NetConnection{
        public final Connection connection;
        private final Object routeLock = new Object();
        private volatile CaveRoute caveRoute;
        private int surfaceStreams;

        long lastErrorTime;

        public ArcConnection(String address, Connection connection){
            super(address);
            this.connection = connection;
        }

        /**
         * Attach on the surface game thread only, after authentication, player
         * quiescence and a complete source-world ownership transaction. Refuse
         * unfinished surface streams so their chunks cannot contaminate the new
         * world. This operation alone does not move or preserve any entity.
         * There is deliberately no detach-to-surface operation yet.
         */
        public void installCaveRoute(CaveRoute route){
            installCaveRoute(route, () -> {});
        }

        /** Run the client world reset after validation but before routing, under the same send boundary. */
        public void installCaveRoute(CaveRoute route, Runnable beforeAttach){
            synchronized(routeLock){
                if(!caveRoutingEnabled || route == null || beforeAttach == null || caveRoute != null || !hasConnected || hasDisconnected || kicked ||
                    player == null || player.isAdded() || !connection.isConnected() || surfaceStreams != 0){
                    throw new IllegalStateException("Connection is not ready for an isolated-world route");
                }
                beforeAttach.run();
                if(!connection.isConnected()) throw new IllegalStateException("Connection closed during world reset");
                caveRoute = route;
            }
        }

        /** Forward an isolated-world frame only for the route that owns this connection. */
        public void sendCaveFrame(CaveRoute owner, PacketSerializer.WirePacket frame) throws IOException{
            synchronized(routeLock){
                if(owner == null || owner != caveRoute || frame == null || !connection.isConnected()){
                    throw new IOException("Cave route is no longer active");
                }
                int sent = frame.reliable() ? connection.sendTCP(frame) : connection.sendUDP(frame);
                if(sent <= 0) throw new IOException("Failed to send isolated-world frame");
            }
        }

        private void routeDisconnected(){
            CaveRoute route;
            synchronized(routeLock){
                route = caveRoute;
                caveRoute = null;
            }
            if(route != null){
                try{ route.disconnected(); }catch(Throwable error){ Log.err(error); }
            }
        }

        @Override
        public boolean isConnected(){
            return connection.isConnected();
        }

        @Override
        public void blacklist(){
            //Blacklist TCP address
            super.blacklist();
            //Blacklist UDP address
            var address = connection.getRemoteAddressUDP();
            if(address != null){
                netServer.admins.blacklistDos(address.getAddress().getHostAddress());
            }
        }

        @Override
        public void sendStream(Streamable stream){
            synchronized(routeLock){
                if(caveRoute != null) return;
                if(!caveRoutingEnabled){
                    // Preserve the normal provider's existing stream behavior.
                    connection.addListener(new InputStreamSender(stream.stream, 1024){
                        int id;
                        @Override protected void start(){
                            StreamBegin begin = new StreamBegin();
                            begin.total = stream.stream.available();
                            begin.type = Net.getPacketId(stream);
                            connection.sendTCP(begin);
                            id = begin.id;
                        }
                        @Override protected Object next(byte[] bytes){
                            StreamChunk chunk = new StreamChunk();
                            chunk.id = id;
                            chunk.data = bytes;
                            return chunk;
                        }
                    });
                    return;
                }
                surfaceStreams++;
                try{
                    connection.addListener(new TcpIdleSender(){
                        final byte[] buffer = new byte[1024];
                        int id;
                        boolean finished;
                        @Override protected void start(){
                            StreamBegin begin = new StreamBegin();
                            begin.total = stream.stream.available();
                            begin.type = Net.getPacketId(stream);
                            connection.sendTCP(begin);
                            id = begin.id;
                        }
                        @Override protected Object next(){
                            int length = stream.stream.read(buffer, 0, buffer.length);
                            if(length < 0){
                                // This occurs only on the invocation *after*
                                // the last chunk was handed to sendTCP.
                                synchronized(routeLock){
                                    if(!finished){ finished = true; surfaceStreams--; }
                                }
                                return null;
                            }
                            StreamChunk chunk = new StreamChunk();
                            chunk.id = id;
                            chunk.data = length == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, length);
                            return chunk;
                        }
                    });
                }catch(RuntimeException error){
                    surfaceStreams--;
                    throw error;
                }
            }
        }

        @Override
        public void send(Object object, boolean reliable){
            try{
                synchronized(routeLock){
                    if(caveRoute == null && connection.isConnected()){
                        if(reliable){
                            connection.sendTCP(object);
                        }else{
                            connection.sendUDP(object);
                        }
                    }
                }
            }catch(Exception e){
                Log.err("Error sending packet. Disconnecting invalid client!", e);
                connection.close(DcReason.error);

                if(connection.getArbitraryData() instanceof ArcConnection k){
                    connections.remove(k);
                }
            }
        }

        @Override
        public void close(){
            if(connection.isConnected()) connection.close(DcReason.closed);
        }
    }

    public static class PacketSerializer implements NetSerializer{
        // A relay can contain both server and client endpoints in one JVM. The
        // packet direction must follow the endpoint, not the global net mode.
        private final Boolean receivingServer;
        private final boolean retainWirePackets, trackTransport;
        // ArcNet's pinned implementation keeps a distinct read buffer for each
        // TCP connection and one for UDP. Registration identifies the buffer.
        // This is only used by the opt-in relay, never by ordinary networking.
        private ByteBuffer registeredTransportBuffer;

        /** Legacy behavior for callers without a fixed endpoint direction. */
        public PacketSerializer(){ receivingServer = null; retainWirePackets = false; trackTransport = false; }
        public PacketSerializer(boolean receivingServer){ this(receivingServer, false); }

        /**
         * Experimental relay endpoint: retain application frames without resolving
         * entity references against the wrong world. Framework messages remain local.
         * This does not implement routing, authentication or transport ordering.
         */
        public PacketSerializer(boolean receivingServer, boolean retainWirePackets){
            this(receivingServer, retainWirePackets, false);
        }

        /** Track the receive transport using the pinned ArcNet registration sequence. */
        public PacketSerializer(boolean receivingServer, boolean retainWirePackets, boolean trackTransport){
            if(trackTransport && !retainWirePackets) throw new IllegalArgumentException("Transport tracking requires relay frames");
            this.receivingServer = receivingServer;
            this.retainWirePackets = retainWirePackets;
            this.trackTransport = trackTransport;
        }

        /** Immutable application wire frame, created only by relay-mode reads. */
        public static final class WirePacket{
            private final byte[] bytes;
            private final Boolean reliable;
            private WirePacket(byte[] bytes, Boolean reliable){ this.bytes = bytes; this.reliable = reliable; }
            public int size(){ return bytes.length; }
            public int packetId(){ return bytes[0] & 0xff; }
            /** Whether the original frame used TCP. Only available with transport tracking. */
            public boolean reliable(){
                if(reliable == null) throw new IllegalStateException("Transport was not tracked for this frame");
                return reliable;
            }
        }

        /** Decode a retained frame for the owning endpoint without modifying it. */
        public Packet decode(WirePacket wire){
            if(retainWirePackets || receivingServer == null || wire == null) throw new IllegalStateException("A fixed non-relay decoder is required");
            Object decoded = read(ByteBuffer.wrap(wire.bytes));
            if(!(decoded instanceof Packet packet)) throw new IllegalArgumentException("Invalid application frame");
            return packet;
        }

        //for debugging total read/write speeds
        private static final boolean debug = false;

        ThreadLocal<ByteBuffer> decompressBuffer = Threads.local(() -> ByteBuffer.allocate(32768));
        ThreadLocal<Reads> reads = Threads.local(() -> new Reads(new ByteBufferInput(decompressBuffer.get())));
        ThreadLocal<Writes> writes = Threads.local(() -> new Writes(new ByteBufferOutput(decompressBuffer.get())));

        //for debugging network write counts
        static WindowedMean upload = new WindowedMean(5), download = new WindowedMean(5);
        static long lastUpload, lastDownload, uploadAccum, downloadAccum;
        static int lastPos;

        @Override
        public Object read(ByteBuffer byteBuffer){
            //fixes invalid 0-length packets on some servers
            if(byteBuffer.limit() == 0) return null;

            if(debug){
                if(Time.timeSinceMillis(lastDownload) >= 1000){
                    lastDownload = Time.millis();
                    download.add(downloadAccum);
                    downloadAccum = 0;
                    Log.info("Download: @ b/s", download.mean());
                }
                downloadAccum += byteBuffer.remaining();
            }

            byte id = byteBuffer.get();
            if(id == -2){
                FrameworkMessage message = readFramework(byteBuffer);
                if(trackTransport && (receivingServer ? message instanceof RegisterUDP : message instanceof RegisterTCP)){
                    if(registeredTransportBuffer != null && registeredTransportBuffer != byteBuffer){
                        throw new RuntimeException("ArcNet transport registration buffer changed");
                    }
                    registeredTransportBuffer = byteBuffer;
                }
                return message;
            }else{
                //read length int, followed by compressed lz4 data
                Packet packet = Net.newPacket(id);
                if(!packet.allow(receivingServer == null ? net.server() : receivingServer)) throw new RuntimeException("Invalid packet type for endpoint: " + packet.getClass());
                if(retainWirePackets){
                    // The transport already supplies a bounded frame. Check its
                    // envelope without deserializing data in this world; the
                    // destination will perform complete decoding and validation.
                    if(byteBuffer.remaining() < 3) throw new RuntimeException("Truncated relay packet");
                    int length = byteBuffer.getShort() & 0xffff;
                    int compression = byteBuffer.get() & 0xff;
                    int payload = byteBuffer.remaining();
                    if(length > 32768 || (compression != 0 && compression != 1) ||
                        (compression == 0 && payload != length) || (compression == 1 && payload == 0)){
                        throw new RuntimeException("Invalid relay packet envelope");
                    }
                    byte[] bytes = new byte[4 + payload];
                    bytes[0] = id;
                    bytes[1] = (byte)(length >>> 8);
                    bytes[2] = (byte)length;
                    bytes[3] = (byte)compression;
                    byteBuffer.get(bytes, 4, payload);
                    Boolean reliable = null;
                    if(trackTransport){
                        if(registeredTransportBuffer == null) throw new RuntimeException("Application frame before ArcNet transport registration");
                        // Server tracks its single UDP read buffer; client tracks
                        // its TCP read buffer. All other read buffers are the
                        // opposite transport for this fixed ArcNet revision.
                        reliable = receivingServer ? byteBuffer != registeredTransportBuffer : byteBuffer == registeredTransportBuffer;
                    }
                    return new WirePacket(bytes, reliable);
                }
                var buffer = decompressBuffer.get();
                int length = byteBuffer.getShort() & 0xffff;
                byte compression = byteBuffer.get();

                //no compression, copy over buffer
                if(compression == 0){
                    buffer.position(0).limit(length);
                    buffer.put(byteBuffer.array(), byteBuffer.position(), length);
                    buffer.position(0);
                    packet.read(reads.get(), length);
                    //move read packets forward
                    byteBuffer.position(byteBuffer.position() + buffer.position());
                }else{
                    //decompress otherwise
                    int compressedLength = byteBuffer.limit() - byteBuffer.position();
                    decompressor.decompress(byteBuffer, byteBuffer.position(), compressedLength, buffer, 0, length);

                    buffer.position(0);
                    buffer.limit(length);
                    packet.read(reads.get(), length);
                    //move buffer forward based on bytes read by decompressor
                    byteBuffer.position(byteBuffer.position() + compressedLength);
                }

                return packet;
            }
        }

        @Override
        public void write(ByteBuffer byteBuffer, Object o){
            if(debug){
                lastPos = byteBuffer.position();
            }

            //write raw buffer
            if(o instanceof WirePacket wire){
                if(receivingServer == null) throw new RuntimeException("Relay output requires an explicit endpoint direction");
                Packet packet = Net.newPacket(wire.bytes[0]);
                if(!packet.allow(!receivingServer)) throw new RuntimeException("Invalid packet type for relay destination: " + packet.getClass());
                byteBuffer.put(wire.bytes);
            }else if(o instanceof ByteBuffer raw){
                byteBuffer.put(raw);
            }else if(o instanceof FrameworkMessage msg){
                byteBuffer.put((byte)-2); //code for framework message
                writeFramework(byteBuffer, msg);
            }else{
                if(!(o instanceof Packet pack)) throw new RuntimeException("All sent objects must extend Packet! Class: " + o.getClass());
                byte id = Net.getPacketId(pack);
                byteBuffer.put(id);

                var temp = decompressBuffer.get();
                temp.position(0);
                temp.limit(temp.capacity());
                pack.write(writes.get());

                short length = (short)temp.position();

                //write length, uncompressed
                byteBuffer.putShort(length);

                //don't bother with small packets
                if(length < 36 || pack instanceof StreamChunk){
                    //write direct contents...
                    byteBuffer.put((byte)0); //0 = no compression
                    byteBuffer.put(temp.array(), 0, length);
                }else{
                    byteBuffer.put((byte)1); //1 = compression
                    //write compressed data; this does not modify position!
                    int written = compressor.compress(temp, 0, temp.position(), byteBuffer, byteBuffer.position(), byteBuffer.remaining());
                    //skip to indicate the written, compressed data
                    byteBuffer.position(byteBuffer.position() + written);
                }
            }

            if(debug){
                if(Time.timeSinceMillis(lastUpload) >= 1000){
                    lastUpload = Time.millis();
                    upload.add(uploadAccum);
                    uploadAccum = 0;
                    Log.info("Upload: @ b/s", upload.mean());
                }
                uploadAccum += byteBuffer.position() - lastPos;
            }
        }

        public void writeFramework(ByteBuffer buffer, FrameworkMessage message){
            if(message instanceof Ping p){
                buffer.put((byte)0);
                buffer.putInt(p.id);
                buffer.put(p.isReply ? 1 : (byte)0);
            }else if(message instanceof DiscoverHost){
                buffer.put((byte)1);
            }else if(message instanceof KeepAlive){
                buffer.put((byte)2);
            }else if(message instanceof RegisterUDP p){
                buffer.put((byte)3);
                buffer.putInt(p.connectionID);
            }else if(message instanceof RegisterTCP p){
                buffer.put((byte)4);
                buffer.putInt(p.connectionID);
            }
        }

        public FrameworkMessage readFramework(ByteBuffer buffer){
            byte id = buffer.get();

            if(id == 0){
                Ping p = new Ping();
                p.id = buffer.getInt();
                p.isReply = buffer.get() == 1;
                return p;
            }else if(id == 1){
                return FrameworkMessage.discoverHost;
            }else if(id == 2){
                return FrameworkMessage.keepAlive;
            }else if(id == 3){
                RegisterUDP p = new RegisterUDP();
                p.connectionID = buffer.getInt();
                return p;
            }else if(id == 4){
                RegisterTCP p = new RegisterTCP();
                p.connectionID = buffer.getInt();
                return p;
            }else{
                throw new RuntimeException("Unknown framework message!");
            }
        }
    }

}
