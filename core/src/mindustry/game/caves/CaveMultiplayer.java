package mindustry.game.caves;

import arc.Core;
import arc.Events;
import arc.util.Log;
import mindustry.game.EventType.PlayerJoin;
import mindustry.game.EventType.PlayerLeave;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.Team;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Stream;

import static mindustry.Vars.*;

/**
 * Surface-side orchestration for multiplayer caves.
 *
 * <p>This owns the isolated cave child process lifecycle (launch with
 * {@code --generate}, monitor, stop), the authenticated player-to-world
 * registry ({@link CavePlayerTransfers}) and single-use admission tickets.
 * It is the component a future player-handoff transaction will build on.
 *
 * <p>It does <b>not</b> move players yet: no portal, relay route or gameplay
 * code calls {@link #beginTransfer} or {@link #issueTicket}. The child starts
 * frozen and stays frozen until the handoff transaction (quiesce source
 * unit, reserve destination, commit ownership, shared inventory, paired
 * saves, switch-back) exists and is tested with real clients. All existing
 * multiplayer guards (portal travel, paired-save hosting, cave content
 * visibility) must remain in place until then. See
 * {@code docs/cave-multiplayer-design.md}.
 *
 * <p>Game-thread methods never block on the child's IPC pipe: the surface
 * snapshot is captured synchronously (the world must not change mid-capture),
 * while the child launch, ticket revocation and shutdown run on a daemon
 * thread. Starting requires a hosted custom game with {@code rules.caves}
 * enabled, no paired save and a team core; the surface world is only read
 * and never mutated.
 */
public final class CaveMultiplayer{
    public static final CaveMultiplayer instance = new CaveMultiplayer();
    private static final long launchTimeoutMillis = 30000;
    private static boolean installed;

    private enum Phase{ idle, starting, running }

    private final CavePlayerTransfers transfers = new CavePlayerTransfers();
    // Dedicated daemon thread so a slow IPC call can never block the game thread.
    private final ExecutorService ipc = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "cave-ipc");
        thread.setDaemon(true);
        return thread;
    });

    private Phase phase = Phase.idle;
    private CaveNetworkClient child;
    private Path directory;
    private int port = -1, teamId = -1;
    private long seed;

    private CaveMultiplayer(){}

    /** Register world/player listeners once. Safe to call repeatedly. */
    public static void install(){
        if(installed) return;
        installed = true;
        Events.on(ResetEvent.class, e -> instance.stop());
        Events.on(PlayerJoin.class, e -> {
            if(e.player != null) instance.connectPlayer(e.player.uuid());
        });
        Events.on(PlayerLeave.class, e -> {
            if(e.player != null){
                instance.disconnectPlayer(e.player.uuid());
                instance.revokeTicket(e.player.uuid());
            }
        });
    }

    /**
     * Whether portal travel between surface and cave is playable in
     * multiplayer. Always false until the handoff transaction exists; the
     * portal must keep rejecting multiplayer travel while this is false.
     */
    public static boolean travelEnabled(){
        return false;
    }

    /**
     * Whether a cave child could be launched on this platform. The cave
     * server is a separate JVM, so this only supports the desktop client and
     * headless servers; mobile and the browser cannot start one.
     */
    public static boolean platformSupported(){
        return headless || Core.app != null && Core.app.isDesktop();
    }

    /** Whether a cave child could be started for the current world. */
    public synchronized boolean canStart(){
        if(!platformSupported()) return false;
        if(state == null || !state.isGame() || state.isCampaign() || state.isEditor()) return false;
        if(state.rules == null || !state.rules.caves || state.rules.caveInterior) return false;
        if(CaveSaveStore.instance.archive() != null) return false;
        return phase == Phase.idle;
    }

    /**
     * Capture the surface world and begin launching a frozen isolated cave
     * server generated from it. The surface keeps running untouched; the
     * child listens on loopback only and enforces admission tickets. Returns
     * the child's loopback port immediately; the launch itself is
     * asynchronous. On launch failure the manager returns to {@code idle}.
     */
    public synchronized int start(long seed, int teamId) throws IOException{
        if(!platformSupported()) throw new IllegalStateException("Multiplayer cave requires a desktop or headless server JVM");
        if(phase != Phase.idle) throw new IllegalStateException("Multiplayer cave is already starting or running");
        if(state == null || !state.isGame() || state.isCampaign() || state.isEditor()){
            throw new IllegalStateException("Multiplayer cave requires a hosted custom game");
        }
        if(state.rules == null || !state.rules.caves || state.rules.caveInterior){
            throw new IllegalStateException("Caves are not enabled in this surface's rules");
        }
        if(CaveSaveStore.instance.archive() != null){
            throw new IllegalStateException("Paired cave saves cannot be hosted");
        }
        if(teamId < 0 || teamId > 255) throw new IllegalArgumentException("Invalid team");
        CoreBuild core = Team.get(teamId).core();
        if(core == null) throw new IllegalStateException("Team has no core to share resources with the cave");
        if(core.storageCapacity < 1) throw new IllegalStateException("Team core has no storage capacity");
        String classpath = System.getProperty("java.class.path");
        if(javaPath == null || javaPath.isEmpty() || classpath == null || classpath.isEmpty()){
            throw new IOException("Java runtime or classpath unavailable for cave server");
        }
        // The child launches mindustry.server.*; a packaged server without that
        // class would start a JVM that immediately dies. Fail closed up front.
        try{
            Class.forName("mindustry.server.CaveNetworkService");
        }catch(ClassNotFoundException | LinkageError error){
            throw new IOException("Cave server classes are not on this runtime's classpath", error);
        }
        if(asyncCore != null) asyncCore.awaitWorldTasks();
        byte[] surface = CaveSaveStore.instance.captureWorld();
        int freePort;
        try(var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))){
            freePort = socket.getLocalPort();
        }
        Path dir = Files.createTempDirectory("mindustry-cave-mp-");
        Launch launch;
        try{
            Path input = dir.resolve("surface.msav");
            Files.write(input, surface, StandardOpenOption.CREATE_NEW);
            launch = new Launch(dir, input, List.of(javaPath, "-cp", classpath, "mindustry.server.CaveNetworkService",
                input.toString(), dir.resolve("data").toString(), String.valueOf(freePort),
                "--generate", String.valueOf(seed), String.valueOf(teamId), "--frozen"), freePort);
        }catch(IOException | RuntimeException error){
            deleteTemporary(dir);
            throw error;
        }
        phase = Phase.starting;
        directory = dir;
        port = freePort;
        this.seed = seed;
        this.teamId = teamId;
        try{
            ipc.execute(() -> startChild(launch));
        }catch(RejectedExecutionException error){
            phase = Phase.idle;
            directory = null;
            port = -1;
            this.teamId = -1;
            deleteTemporary(dir);
            throw new IOException("Cave launcher is shutting down", error);
        }
        return freePort;
    }

    private void startChild(Launch launch){
        CaveNetworkClient client;
        try{
            client = CaveNetworkClient.launch(launch.command, launch.directory.resolve("cave.log"),
                launch.input, launch.port, launchTimeoutMillis);
        }catch(IOException | RuntimeException error){
            boolean current;
            synchronized(this){
                current = phase == Phase.starting && directory != null && directory.equals(launch.directory);
                if(current){
                    phase = Phase.idle;
                    directory = null;
                    port = -1;
                    teamId = -1;
                }
            }
            // A stop() during startup deletes this directory on purpose; only a
            // launch that was still expected is worth reporting as a failure.
            if(current) Log.err("Multiplayer cave server failed to start; no cave was enabled.", error);
            deleteTemporary(launch.directory);
            return;
        }
        boolean published;
        synchronized(this){
            published = phase == Phase.starting && directory != null && directory.equals(launch.directory);
            if(published){
                child = client;
                phase = Phase.running;
            }
        }
        if(!published){
            // Stopped or replaced while the child was starting.
            try{ client.close(); }catch(Exception ignored){}
            deleteTemporary(launch.directory);
        }
    }

    /**
     * Stop the cave child and delete its temporary files. Idempotent and
     * non-blocking: the manager is detached synchronously, the bounded
     * shutdown handshake runs on a daemon thread.
     */
    public void stop(){
        Stopped stopped;
        synchronized(this){
            stopped = new Stopped(child, directory);
            child = null;
            directory = null;
            port = -1;
            teamId = -1;
            phase = Phase.idle;
        }
        if(stopped.child == null && stopped.directory == null) return;
        Thread thread = new Thread(() -> dispose(stopped), "cave-shutdown");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized boolean isRunning(){ return phase == Phase.running; }
    public synchronized boolean isStarting(){ return phase == Phase.starting; }
    public synchronized int port(){ return port; }
    public synchronized int teamId(){ return teamId; }
    public synchronized long seed(){ return seed; }

    /** Child status, or null when no cave server is running. */
    public CaveNetworkClient.Status status() throws IOException{
        CaveNetworkClient current = runningChild();
        if(current == null) return null;
        CaveNetworkClient.Status status;
        try{
            status = current.status();
        }catch(IOException error){
            // A dead child cannot recover; drop it instead of reporting a stale session.
            invalidate(current);
            throw error;
        }
        return status;
    }

    /**
     * Run a bounded IPC call against the running child. The manager monitor
     * is not held during the call, so a stalled child cannot block player
     * registry updates on the game thread.
     */
    public <T> T call(CaveCall<T> action) throws IOException{
        CaveNetworkClient current = runningChild();
        if(current == null) throw new IOException("Multiplayer cave is not running");
        return action.run(current);
    }

    private synchronized CaveNetworkClient runningChild(){
        return phase == Phase.running ? child : null;
    }

    private void invalidate(CaveNetworkClient stale){
        Path staleDirectory;
        synchronized(this){
            if(child != stale) return;
            child = null;
            staleDirectory = directory;
            directory = null;
            phase = Phase.idle;
            port = -1;
            teamId = -1;
        }
        Path cleanup = staleDirectory;
        Thread thread = new Thread(() -> dispose(new Stopped(stale, cleanup)), "cave-shutdown");
        thread.setDaemon(true);
        thread.start();
    }

    /** Register an authenticated player on the surface. Idempotent. */
    public synchronized void connectPlayer(String uuid){
        if(!validPlayer(uuid)) return;
        if(transfers.world(uuid) != null) return;
        transfers.connect(uuid, CavePlayerTransfers.World.surface);
    }

    /** Remove a player and invalidate any in-flight handoff. */
    public synchronized boolean disconnectPlayer(String uuid){
        if(!validPlayer(uuid)) return false;
        return transfers.disconnect(uuid);
    }

    /** Authoritative world for an authenticated player, or null if unknown. */
    public synchronized CavePlayerTransfers.World worldOf(String uuid){
        if(!validPlayer(uuid)) return null;
        return transfers.world(uuid);
    }

    /** Begin one handoff for a registered player. Not yet called by gameplay. */
    public synchronized CavePlayerTransfers.Ticket beginTransfer(String uuid, CavePlayerTransfers.World destination){
        return transfers.begin(uuid, destination);
    }

    /** Publish ownership after the external handoff has been prepared. */
    public synchronized CavePlayerTransfers.Status commitTransfer(CavePlayerTransfers.Ticket ticket){
        return transfers.commit(ticket);
    }

    /** Abort a handoff, leaving ownership in the source world. */
    public synchronized CavePlayerTransfers.Status abortTransfer(CavePlayerTransfers.Ticket ticket){
        return transfers.abort(ticket);
    }

    /**
     * Provision a short-lived single-use ticket for an identity already
     * authenticated by the caller. Never expose the ticket over an
     * unprotected connection. Not yet called by gameplay.
     */
    public String issueTicket(CaveAdmissionTickets.Identity identity, long lifetimeMillis) throws IOException{
        CaveNetworkClient current = runningChild();
        if(current == null) throw new IllegalStateException("Multiplayer cave is not running");
        return current.issue(identity, lifetimeMillis);
    }

    /**
     * Best-effort revocation on disconnect; no-op when no cave server runs.
     * The IPC round-trip is queued so a disconnect never blocks the game
     * thread. Any per-call IPC failure discards the child, which also
     * invalidates every outstanding ticket.
     */
    public synchronized void revokeTicket(String uuid){
        if(phase != Phase.running || child == null || !validPlayer(uuid)) return;
        CaveNetworkClient target = child;
        try{
            ipc.execute(() -> {
                try{
                    target.revoke(uuid);
                }catch(IOException ignored){
                    // The child is discarded by CaveNetworkClient; tickets die with it.
                }
            });
        }catch(RejectedExecutionException ignored){
            // The manager is shutting down; the child is already being discarded.
        }
    }

    private static boolean validPlayer(String uuid){
        return uuid != null && !uuid.isEmpty() && uuid.length() <= 128;
    }

    private static void dispose(Stopped stopped){
        if(stopped.child != null){
            try{ stopped.child.close(); }catch(Exception ignored){}
        }
        if(stopped.directory != null){
            deleteTemporary(stopped.directory);
        }
    }

    private static void deleteTemporary(Path directory){
        try(Stream<Path> entries = Files.walk(directory)){
            entries.sorted(Comparator.reverseOrder()).forEach(path -> {
                try{ Files.deleteIfExists(path); }catch(IOException ignored){}
            });
        }catch(IOException ignored){}
    }

    private record Launch(Path directory, Path input, List<String> command, int port){}
    private record Stopped(CaveNetworkClient child, Path directory){}

    /** A bounded call against the running cave child. */
    public interface CaveCall<T>{
        T run(CaveNetworkClient child) throws IOException;
    }
}
