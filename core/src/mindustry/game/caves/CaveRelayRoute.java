package mindustry.game.caves;

import mindustry.gen.Call;
import mindustry.gen.ConnectConfirmCallPacket;
import mindustry.gen.ServerPacketReliableCallPacket;
import mindustry.net.ArcNetProvider;
import mindustry.net.ArcNetProvider.PacketSerializer;
import mindustry.net.ArcNetProvider.PacketSerializer.WirePacket;
import mindustry.net.Net;
import mindustry.net.Packets.AssetRequirementStream;
import mindustry.net.Packets.ConnectPacket;
import mindustry.net.Packets.StreamBegin;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static mindustry.Vars.*;

/**
 * Connects a real surface ArcConnection to one isolated cave connection.
 *
 * This is a transport component, not a player-transfer transaction. Gameplay
 * does not start it: a caller must authenticate the source, quiesce and move
 * its player/unit and carried items, own both worlds, and establish recoverable
 * ownership before activating it. It cannot yet switch back to the surface or
 * prevent stale UDP frames crossing the world boundary. Do not enable cave
 * multiplayer or remove any hosting guard on the basis of this class.
 */
public final class CaveRelayRoute implements ArcNetProvider.CaveRoute, AutoCloseable{
    public static final String worldReadyPacket = "arena-cave-world-ready-v1";
    private static final int maxPendingFrames = 256;
    private final Object lock = new Object();
    private final String worldNonce = UUID.randomUUID().toString();
    private final ArcNetProvider.ArcConnection surface;
    private final ArrayDeque<WirePacket> pending = new ArrayDeque<>();
    private final PacketSerializer clientDecoder = new PacketSerializer(false);
    private final PacketSerializer serverDecoder = new PacketSerializer(true);
    private CaveRelayLink link;
    private WirePacket pendingConfirm;
    private boolean active, closed, worldReady, clientConfirmed;

    private CaveRelayRoute(ArcNetProvider.ArcConnection surface){ this.surface = surface; }

    /**
     * Prepare a privately authenticated cave connection away from the game and
     * network threads. The cave may produce its world stream immediately; hold
     * it in a bounded queue until activate() installs the real surface route.
     * Wait for the cave's world-stream header before returning: a successful
     * socket handshake alone does not prove admission. Asset negotiation is
     * not yet supported and is rejected before resetting the source client.
     */
    public static CaveRelayRoute prepare(ArcNetProvider.ArcConnection surface, int port, int timeoutMillis,
                                         String ticket, ConnectPacket source) throws IOException{
        if(surface == null || !surface.isConnected() || !surface.hasConnected || surface.hasDisconnected || surface.player == null){
            throw new IllegalArgumentException("Expected an authenticated surface connection");
        }
        var route = new CaveRelayRoute(surface);
        CaveRelayLink opened = CaveRelayLink.open(port, timeoutMillis, ticket, source, route::fromCave, route::linkClosed);
        synchronized(route.lock){
            if(route.closed){
                opened.close();
                throw new IOException("Cave route closed during preparation");
            }
            route.link = opened;
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try{
                while(!route.closed && !route.worldReady){
                    long remaining = deadline - System.nanoTime();
                    if(remaining <= 0){
                        route.fail(false);
                        throw new IOException("Timed out waiting for the cave world stream");
                    }
                    TimeUnit.NANOSECONDS.timedWait(route.lock, remaining);
                }
            }catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();
                route.fail(false);
                throw new IOException("Interrupted while preparing cave route", interrupted);
            }
            if(route.closed) throw new IOException("Cave route closed before admission");
        }
        return route;
    }

    /**
     * Activate on the surface game thread only, after the source player is no
     * longer in the surface entity group. Send the existing world-data reset
     * before forwarding the cave stream. Any error after the reset disconnects
     * the client; it must not silently resume against the wrong world.
     */
    public void activate() throws IOException{
        synchronized(lock){
            if(closed || active || link == null || link.isClosed() || net == null || !net.server() ||
                surface.player == null || surface.player.isAdded() || !surface.isConnected()){
                throw new IOException("Cave route is not ready for activation");
            }
            boolean[] resetStarted = {false};
            try{
                surface.installCaveRoute(this, () -> {
                    resetStarted[0] = true;
                    // Ordered before worldDataBegin on the same TCP stream;
                    // the client echoes this nonce only after loading the cave.
                    Call.clientPacketReliable(surface, worldReadyPacket, worldNonce);
                    Call.worldDataBegin(surface);
                });
                active = true;
                while(!pending.isEmpty()) surface.sendCaveFrame(this, pending.removeFirst());
            }catch(IOException | RuntimeException failure){
                if(resetStarted[0]){
                    fail(false);
                    surface.close(); // reset may already have reached the client
                    throw new IOException("Failed to activate cave route; client disconnected", failure);
                }
                // For example, a previous surface stream may still be draining.
                // Nothing was sent to the source client and activation may retry.
                throw new IOException("Surface connection is not ready for cave routing", failure);
            }
        }
    }

    /** Called by the real surface listener on the game thread. */
    @Override public void receive(WirePacket frame) throws IOException{
        synchronized(lock){
            if(closed || !active || link == null) throw new IOException("Cave route is not active");
            if(!clientConfirmed){
                // A delayed surface connectConfirm is indistinguishable by ID.
                // Hold it until the client echoes this route's fresh nonce after
                // loading the cave; do not forward any other source-world data.
                if(!frame.reliable()) return;
                if(frame.packetId() == (Net.getPacketClassId(ConnectConfirmCallPacket.class) & 0xff)){
                    pendingConfirm = frame;
                    return;
                }
                if(frame.packetId() != (Net.getPacketClassId(ServerPacketReliableCallPacket.class) & 0xff)) return;
                var packet = (ServerPacketReliableCallPacket)serverDecoder.decode(frame);
                packet.handled();
                if(!worldReadyPacket.equals(packet.type) || !worldNonce.equals(packet.contents) || pendingConfirm == null) return;
                link.send(pendingConfirm);
                pendingConfirm = null;
                clientConfirmed = true;
                return;
            }
            link.send(frame);
        }
    }

    /** Called by the surface listener after the external connection disappears. */
    @Override public void disconnected(){ fail(false); }

    private void fromCave(WirePacket frame){
        synchronized(lock){
            if(closed) return;
            // Cave snapshots arriving before the client finishes loading are
            // transient and must not be replayed into the newly loaded world.
            if(!clientConfirmed && !frame.reliable()) return;
            if(!active){
                if(pending.size() >= maxPendingFrames){
                    fail(false);
                    throw new IllegalStateException("Cave route preparation queue overflow");
                }
                pending.addLast(frame);
                if(frame.packetId() == (Net.getPacketClassId(StreamBegin.class) & 0xff)){
                    var begin = (StreamBegin)clientDecoder.decode(frame);
                    if(begin.type == Net.getPacketClassId(AssetRequirementStream.class)){
                        fail(false);
                        throw new IllegalStateException("Cave asset negotiation is not supported during handoff");
                    }
                    if(begin.type == Net.packetIdWorldStream){
                        worldReady = true;
                        lock.notifyAll();
                    }
                }
            }else{
                try{
                    surface.sendCaveFrame(this, frame);
                }catch(IOException | RuntimeException failure){
                    fail(true);
                    throw new IllegalStateException("Cave frame delivery failed", failure);
                }
            }
        }
    }

    private void linkClosed(){ fail(true); }

    private void fail(boolean disconnectSurface){
        synchronized(lock){
            if(closed) return;
            closed = true;
            pending.clear();
            pendingConfirm = null;
            lock.notifyAll();
            boolean shouldDisconnect = disconnectSurface && active;
            if(link != null) link.close();
            if(shouldDisconnect) surface.close();
        }
    }

    /** An active route must disconnect rather than fall back into the old world. */
    @Override public void close(){ fail(true); }
}
