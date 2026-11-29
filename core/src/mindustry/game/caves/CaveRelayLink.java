package mindustry.game.caves;

import arc.net.Client;
import arc.net.Connection;
import arc.net.DcReason;
import arc.net.NetListener;
import mindustry.net.ArcNetProvider.PacketSerializer;
import mindustry.net.ArcNetProvider.PacketSerializer.WirePacket;
import mindustry.net.Packets.ConnectPacket;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Experimental isolated-world connection for one already-authenticated player.
 * This is not attached to gameplay and is not an end-to-end player router. The
 * caller must prevent simultaneous world ownership, supply trusted handshake
 * data, revoke tickets on failure and implement safe client/world handoff.
 *
 * Frames carry the transport observed by the opt-in serializer, based on the
 * pinned ArcNet implementation's registration buffers. The caller must forward
 * them using that same transport. This is not sufficient to implement a world
 * handoff: cross-transport boundaries, ownership and recovery are unresolved.
 */
public final class CaveRelayLink implements AutoCloseable{
    private static final int maxQueuedFrames = 256;
    private final Client client;
    private final ArrayBlockingQueue<WirePacket> incoming = new ArrayBlockingQueue<>(maxQueuedFrames);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Consumer<WirePacket> receiver;
    private final Runnable onClosed;
    private final Thread dispatcher;

    private CaveRelayLink(Consumer<WirePacket> receiver, Runnable onClosed){
        this.receiver = receiver;
        this.onClosed = onClosed;
        // Arc Client.run resets its own shutdown flag at entry. Use this
        // link's monotonic close flag instead, including early-close races.
        client = new Client(16384, 25000, new PacketSerializer(false, true, true)){
            @Override public void run(){
                while(!closed.get()){
                    try{ update(250); }
                    catch(IOException | RuntimeException failure){ fail(); break; }
                }
            }
        };
        client.addListener(new NetListener(){
            @Override public void received(Connection con, Object object){
                if(object instanceof WirePacket packet && !closed.get() && !incoming.offer(packet)) fail();
            }
            @Override public void disconnected(Connection con, DcReason reason){ fail(); }
        });
        dispatcher = new Thread(this::dispatch, "Cave relay delivery");
        dispatcher.setDaemon(true);
    }

    /**
     * Connect to the loopback child and send a private one-use admission token.
     * This method blocks for network connection; invoke away from the game and
     * network threads. The callback may run before open returns. A successful
     * socket handshake is not proof that the child admitted the player.
     */
    public static CaveRelayLink open(int port, int timeoutMillis, String ticket, ConnectPacket source,
                                     Consumer<WirePacket> receiver, Runnable onClosed) throws IOException{
        if(port < 1 || port > 65535 || timeoutMillis < 1 || timeoutMillis > 30000 ||
            ticket == null || ticket.length() != 43 || source == null || source.uuid == null ||
            source.versionType == null || source.mods == null || receiver == null || onClosed == null){
            throw new IllegalArgumentException("Invalid cave relay connection");
        }
        var link = new CaveRelayLink(receiver, onClosed);
        try{
            // Never modify the external connection's packet or disclose its USID
            // as a bearer token. The child restores identity/profile from ticket.
            var handshake = new ConnectPacket();
            handshake.uuid = source.uuid;
            handshake.usid = ticket;
            handshake.versionType = source.versionType;
            handshake.mods = source.mods.copy();
            handshake.name = source.name;
            handshake.locale = source.locale;
            handshake.color = source.color;
            handshake.mobile = source.mobile;
            link.dispatcher.start();
            link.client.start();
            link.client.connect(timeoutMillis, "127.0.0.1", port, port);
            if(link.closed.get() || link.client.sendTCP(handshake) <= 0) throw new IOException("Cave relay handshake failed");
            return link;
        }catch(IOException | RuntimeException failure){
            link.fail();
            throw failure;
        }
    }

    /** Forward a tracked client frame using its original transport. */
    public void send(WirePacket packet) throws IOException{
        if(packet == null) throw new IllegalArgumentException("Missing relay packet");
        send(packet, packet.reliable());
    }

    /** Forward a frame with an explicitly supplied transport. */
    public void send(WirePacket packet, boolean reliable) throws IOException{
        if(packet == null) throw new IllegalArgumentException("Missing relay packet");
        if(closed.get()) throw new IOException("Cave relay is closed");
        try{
            int written = reliable ? client.sendTCP(packet) : client.sendUDP(packet);
            if(written <= 0) throw new IOException("Cave relay send failed");
        }catch(IOException | RuntimeException failure){
            fail();
            throw failure;
        }
    }

    public boolean isClosed(){ return closed.get(); }

    private void dispatch(){
        try{
            while(!closed.get()){
                WirePacket packet = incoming.poll(250, TimeUnit.MILLISECONDS);
                if(packet != null && !closed.get()) receiver.accept(packet);
            }
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            fail();
        }catch(Throwable failure){
            fail();
        }
    }

    private void fail(){
        if(!closed.compareAndSet(false, true)) return;
        incoming.clear();
        client.stop();
        try{ client.dispose(); }catch(IOException ignored){}
        dispatcher.interrupt();
        try{ onClosed.run(); }catch(Throwable ignored){ /* callbacks cannot revive a closed link */ }
    }

    @Override public void close(){ fail(); }
}
