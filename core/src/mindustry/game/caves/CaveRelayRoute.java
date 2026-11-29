package mindustry.game.caves;

import mindustry.gen.Call;
import mindustry.net.ArcNetProvider;
import mindustry.net.ArcNetProvider.PacketSerializer.WirePacket;
import mindustry.net.Packets.ConnectPacket;

import java.io.IOException;
import java.util.ArrayDeque;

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
    private static final int maxPendingFrames = 256;
    private final Object lock = new Object();
    private final ArcNetProvider.ArcConnection surface;
    private final ArrayDeque<WirePacket> pending = new ArrayDeque<>();
    private CaveRelayLink link;
    private boolean active, closed;

    private CaveRelayRoute(ArcNetProvider.ArcConnection surface){ this.surface = surface; }

    /**
     * Prepare a privately authenticated cave connection away from the game and
     * network threads. The cave may produce its world stream immediately; hold
     * it in a bounded queue until activate() installs the real surface route.
     * A successful socket handshake alone does not prove admission.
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
            try{
                Call.worldDataBegin(surface);
                surface.installCaveRoute(this);
                active = true;
                while(!pending.isEmpty()) surface.sendCaveFrame(this, pending.removeFirst());
            }catch(IOException | RuntimeException failure){
                fail(false);
                surface.close(); // reset may already have reached the client
                throw new IOException("Failed to activate cave route; client disconnected", failure);
            }
        }
    }

    /** Called by the real surface listener on the game thread. */
    @Override public void receive(WirePacket frame) throws IOException{
        synchronized(lock){
            if(closed || !active || link == null) throw new IOException("Cave route is not active");
            link.send(frame);
        }
    }

    /** Called by the surface listener after the external connection disappears. */
    @Override public void disconnected(){ fail(false); }

    private void fromCave(WirePacket frame){
        synchronized(lock){
            if(closed) return;
            if(!active){
                if(pending.size() >= maxPendingFrames){
                    fail(false);
                    throw new IllegalStateException("Cave route preparation queue overflow");
                }
                pending.addLast(frame);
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
            boolean shouldDisconnect = disconnectSurface && active;
            if(link != null) link.close();
            if(shouldDisconnect) surface.close();
        }
    }

    /** An active route must disconnect rather than fall back into the old world. */
    @Override public void close(){ fail(true); }
}
