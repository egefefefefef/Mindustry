package mindustry.game.caves;

import java.io.*;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.*;

/**
 * Bounded process-pipe client for the isolated cave server. Not connected to
 * gameplay: it does not authenticate callers, route players, coordinate
 * inventory, commit paired saves, or recover state after a child failure.
 */
public final class CaveNetworkClient implements AutoCloseable{
    private final Process process;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final ExecutorService executor;
    private final long timeoutMillis;
    private final byte[] initialHash;
    private volatile boolean closed;
    private volatile Future<?> inFlight;
    private FrozenSnapshot frozen;
    private boolean initiallyFrozen;
    private byte[] generatedInitialSnapshot;
    private boolean initialStateAvailable = true;

    private CaveNetworkClient(Process process, long timeoutMillis, byte[] initialHash){
        this.process = process;
        this.timeoutMillis = timeoutMillis;
        this.initialHash = initialHash.clone();
        input = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        output = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()));
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "Cave network control");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Launch a trusted child command, checking its protocol, port and snapshot hash. */
    public static CaveNetworkClient launch(List<String> command, Path stderrLog, Path snapshot, int port, long timeoutMillis) throws IOException{
        if(command == null || command.isEmpty() || stderrLog == null || snapshot == null ||
            port < 1 || port > 65535 || timeoutMillis < 1){
            throw new IllegalArgumentException("Invalid cave network process parameters");
        }
        byte[] expected = CaveSimulationExchange.digest(snapshot);
        Process process = new ProcessBuilder(command).redirectError(stderrLog.toFile()).start();
        var client = new CaveNetworkClient(process, timeoutMillis, expected);
        try{
            client.call(() -> {
                if(client.input.readInt() != CaveNetworkProtocol.magic || client.input.readInt() != CaveNetworkProtocol.version ||
                    client.input.readInt() != port) throw new IOException("Cave server protocol or port mismatch");
                byte[] actual = new byte[32];
                client.input.readFully(actual);
                if(!MessageDigest.isEqual(expected, actual)) throw new IOException("Cave server snapshot mismatch");
                client.initiallyFrozen = client.input.readBoolean();
                boolean generated = client.input.readBoolean();
                if(generated){
                    if(!client.initiallyFrozen) throw new IOException("Generated cave must start frozen");
                    client.generatedInitialSnapshot = client.readSnapshot();
                }
                return null;
            });
            return client;
        }catch(IOException | RuntimeException failure){
            client.abort();
            throw failure;
        }
    }

    /** Whether this child was held before its first game tick. */
    public boolean initiallyFrozen(){ return initiallyFrozen; }

    /** Generated cave snapshot, or null when the child loaded an existing cave. */
    public byte[] generatedInitialSnapshot(){
        return generatedInitialSnapshot == null ? null : generatedInitialSnapshot.clone();
    }

    synchronized FrozenSnapshot freezeInitial(byte[] snapshot) throws IOException{
        byte[] expectedHash = generatedInitialSnapshot == null ? initialHash : CaveSimulationExchange.digest(generatedInitialSnapshot);
        if(closed || !initiallyFrozen || !initialStateAvailable || snapshot == null ||
            !MessageDigest.isEqual(expectedHash, CaveSimulationExchange.digest(snapshot))){
            throw new IOException("Cave child does not match an untouched frozen snapshot");
        }
        return freeze();
    }

    public record Status(double tick, int players, int weather, boolean caveContentAvailable){}

    /** Return a point-in-time status from the child game thread. */
    public synchronized Status status() throws IOException{
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.status); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.status) throw new IOException("Invalid cave status response");
            double tick = input.readDouble(); int players = input.readInt(), weather = input.readInt();
            boolean caveContentAvailable = input.readBoolean();
            if(!Double.isFinite(tick) || tick < 0 || players < 0 || players > 100_000 || weather < 0 || weather > 100_000){
                throw new IOException("Invalid cave status");
            }
            return new Status(tick, players, weather, caveContentAvailable);
        });
    }

    /**
     * Capture this child's world at a game-thread boundary. This is NOT a
     * consistent surface/cave checkpoint and must not be published as a paired
     * save without quiescing both worlds and coordinating inventory and players.
     */
    public synchronized byte[] snapshot() throws IOException{
        initialStateAvailable = false;
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.snapshot); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.snapshot) throw new IOException("Invalid cave snapshot response");
            return readSnapshot();
        });
    }

    /** An opaque, single-use barrier and its frozen child snapshot. */
    public static final class FrozenSnapshot{
        private final CaveNetworkClient owner;
        private final long token;
        private volatile byte[] snapshot;
        private FrozenSnapshot(CaveNetworkClient owner, long token, byte[] snapshot){
            this.owner = owner; this.token = token; this.snapshot = snapshot;
        }
        public byte[] snapshot(){ return snapshot.clone(); }
    }

    /**
     * Pause the child and hold its posted game tasks until resume. This is only
     * one side of a save barrier: the parent must independently stop surface
     * changes, reconcile shared inventories and transfers, and atomically save
     * both worlds. Until then the result must not be used as a paired save.
     */
    public synchronized FrozenSnapshot freeze() throws IOException{
        if(frozen != null) throw new IllegalStateException("Cave server is already frozen");
        initialStateAvailable = false;
        FrozenSnapshot result = call(() -> {
            output.writeByte(CaveNetworkProtocol.freeze); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.freeze) throw new IOException("Invalid cave freeze response");
            long token = input.readLong();
            if(token < 1) throw new IOException("Invalid cave barrier token");
            return new FrozenSnapshot(this, token, readSnapshot());
        });
        frozen = result;
        return result;
    }

    /** Resume exactly the barrier returned by this client; reject stale/foreign barriers locally. */
    public synchronized void resume(FrozenSnapshot barrier) throws IOException{
        if(barrier == null || barrier.owner != this || barrier != frozen) throw new IllegalArgumentException("Invalid cave barrier");
        call(() -> {
            output.writeByte(CaveNetworkProtocol.resume); output.writeLong(barrier.token); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.resume || input.readLong() != barrier.token){
                throw new IOException("Invalid cave resume response");
            }
            return null;
        });
        frozen = null;
    }

    /** A child core inventory tied to one frozen barrier and mutation revision. */
    public static final class Inventory{
        private final CaveNetworkClient owner;
        private final FrozenSnapshot barrier;
        private final int team, capacity;
        private final long revision;
        private final int[] counts;
        private Inventory(CaveNetworkClient owner, FrozenSnapshot barrier, int team, int capacity, long revision, int[] counts){
            this.owner = owner; this.barrier = barrier; this.team = team;
            this.capacity = capacity; this.revision = revision; this.counts = counts.clone();
        }
        public int team(){ return team; }
        public int capacity(){ return capacity; }
        public long revision(){ return revision; }
        public int[] counts(){ return counts.clone(); }
    }

    /** Read a frozen core, rejecting incompatible item registries. */
    public synchronized Inventory inventory(FrozenSnapshot barrier, int team, String[] expectedNames) throws IOException{
        requireBarrier(barrier);
        if(team < 0 || team > 255 || expectedNames == null || expectedNames.length < 1 || expectedNames.length > 4096){
            throw new IllegalArgumentException("Invalid cave inventory request");
        }
        String[] names = expectedNames.clone();
        for(String name : names) if(!valid(name)) throw new IllegalArgumentException("Invalid item identity");
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.inventory); output.writeLong(barrier.token); output.writeInt(team); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.inventory || input.readLong() != barrier.token || input.readInt() != team){
                throw new IOException("Invalid cave inventory response");
            }
            int capacity = input.readInt(); long revision = input.readLong(); int length = input.readInt();
            if(capacity < 1 || revision < 0 || length != names.length) throw new IOException("Incompatible cave inventory header");
            int[] counts = new int[length]; long total = 0;
            for(int i = 0; i < length; i++){
                if(!names[i].equals(input.readUTF())) throw new IOException("Cave item registry differs from surface");
                counts[i] = input.readInt();
                if(counts[i] < 0 || counts[i] > capacity) throw new IOException("Invalid cave item amount");
                total += counts[i];
            }
            if(total > Integer.MAX_VALUE) throw new IOException("Cave inventory overflow");
            return new Inventory(this, barrier, team, capacity, revision, counts);
        });
    }

    /**
     * Compare-and-replace the frozen cave core and update the barrier's snapshot.
     * This does not update the surface and is NOT an atomic two-world commit.
     * The caller must discard the child if it cannot publish both worlds safely.
     */
    public synchronized Inventory replaceInventory(FrozenSnapshot barrier, Inventory expected, int[] replacement) throws IOException{
        requireBarrier(barrier);
        if(expected == null || expected.owner != this || expected.barrier != barrier || replacement == null ||
            replacement.length != expected.counts.length) throw new IllegalArgumentException("Invalid cave inventory transaction");
        int[] counts = replacement.clone(); long total = 0;
        for(int amount : counts){
            if(amount < 0 || amount > expected.capacity) throw new IllegalArgumentException("Invalid cave item amount");
            total += amount;
        }
        if(total > Integer.MAX_VALUE) throw new IllegalArgumentException("Cave inventory overflow");
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.replaceInventory); output.writeLong(barrier.token);
            output.writeInt(expected.team); output.writeInt(expected.capacity); output.writeLong(expected.revision); output.writeInt(counts.length);
            for(int amount : counts) output.writeInt(amount);
            output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.replaceInventory || input.readLong() != barrier.token ||
                input.readInt() != expected.team) throw new IOException("Invalid cave inventory replacement response");
            long revision = input.readLong();
            if(revision < expected.revision) throw new IOException("Invalid cave inventory revision");
            byte[] snapshot = readSnapshot();
            barrier.snapshot = snapshot;
            return new Inventory(this, barrier, expected.team, expected.capacity, revision, counts);
        });
    }

    /**
     * Replace one frozen core, process queued cave tasks and advance bounded
     * ticks while the caller holds the surface game thread. This is a prototype:
     * pending deferred tasks, multiple teams, world transfer and crash-safe
     * publication are not coordinated. Never use it for gameplay yet.
     */
    public synchronized Inventory advanceFrozen(FrozenSnapshot barrier, Inventory expected, int[] inputCounts, int ticks) throws IOException{
        return advanceFrozen(barrier, expected, inputCounts, ticks, expected == null ? 0 : expected.capacity);
    }

    public synchronized Inventory advanceFrozen(FrozenSnapshot barrier, Inventory expected, int[] inputCounts, int ticks, int sharedCapacity) throws IOException{
        requireBarrier(barrier);
        if(expected == null || expected.owner != this || expected.barrier != barrier || inputCounts == null ||
            inputCounts.length != expected.counts.length || ticks < 1 || ticks > CaveNetworkProtocol.maxAdvanceTicks ||
            sharedCapacity < 1 || sharedCapacity > expected.capacity){
            throw new IllegalArgumentException("Invalid frozen cave step");
        }
        int[] source = inputCounts.clone(); long total = 0;
        for(int amount : source){
            if(amount < 0 || amount > sharedCapacity) throw new IllegalArgumentException("Invalid cave step inventory");
            total += amount;
        }
        if(total > Integer.MAX_VALUE) throw new IllegalArgumentException("Cave step inventory overflow");
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.advance); output.writeLong(barrier.token);
            output.writeInt(expected.team); output.writeInt(expected.capacity); output.writeLong(expected.revision);
            output.writeInt(source.length); output.writeInt(ticks); output.writeInt(sharedCapacity);
            for(int amount : source) output.writeInt(amount);
            output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.advance || input.readLong() != barrier.token || input.readInt() != expected.team){
                throw new IOException("Invalid frozen cave step response");
            }
            long revision = input.readLong(); int length = input.readInt();
            if(revision < expected.revision || length != source.length) throw new IOException("Invalid cave step revision or item count");
            int[] result = new int[length]; long sum = 0;
            for(int i = 0; i < result.length; i++){
                result[i] = input.readInt();
                if(result[i] < 0 || result[i] > sharedCapacity) throw new IOException("Invalid cave step item amount");
                sum += result[i];
            }
            if(sum > Integer.MAX_VALUE) throw new IOException("Cave step inventory overflow");
            byte[] snapshot = readSnapshot();
            barrier.snapshot = snapshot;
            return new Inventory(this, barrier, expected.team, expected.capacity, revision, result);
        });
    }

    private void requireBarrier(FrozenSnapshot barrier){
        if(barrier == null || barrier.owner != this || barrier != frozen) throw new IllegalArgumentException("Invalid cave barrier");
    }

    private byte[] readSnapshot() throws IOException{
        int length = input.readInt();
        if(length < 1 || length > CaveArchive.maxSnapshotBytes) throw new IOException("Invalid cave snapshot size");
        byte[] expected = new byte[32], data = new byte[length];
        input.readFully(expected); input.readFully(data);
        if(!MessageDigest.isEqual(expected, CaveSimulationExchange.digest(data))) throw new IOException("Cave snapshot checksum mismatch");
        return data;
    }

    /**
     * Provision a short-lived bearer ticket for an identity already authenticated
     * by the caller. Never expose the ticket over an unprotected connection.
     */
    public synchronized String issue(CaveAdmissionTickets.Identity identity, long lifetimeMillis) throws IOException{
        if(identity == null || lifetimeMillis < 1 || lifetimeMillis > 120_000){
            throw new IllegalArgumentException("Invalid cave admission request");
        }
        initialStateAvailable = false;
        return call(() -> {
            output.writeByte(CaveNetworkProtocol.issue);
            output.writeUTF(identity.playerId()); output.writeUTF(identity.usid()); output.writeInt(identity.team());
            output.writeUTF(identity.name()); output.writeUTF(identity.locale());
            output.writeInt(identity.color()); output.writeBoolean(identity.mobile()); output.writeLong(lifetimeMillis); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.issue) throw new IOException("Invalid cave admission response");
            String token = input.readUTF();
            try{
                byte[] bytes = Base64.getUrlDecoder().decode(token);
                if(bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(token)){
                    throw new IOException("Invalid cave admission token");
                }
            }catch(IllegalArgumentException malformed){
                throw new IOException("Invalid cave admission token", malformed);
            }
            return token;
        });
    }

    public synchronized void revoke(String playerId) throws IOException{
        if(!valid(playerId)) throw new IllegalArgumentException("Invalid cave player identity");
        initialStateAvailable = false;
        call(() -> {
            output.writeByte(CaveNetworkProtocol.revoke); output.writeUTF(playerId); output.flush();
            if(input.readUnsignedByte() != CaveNetworkProtocol.revoke) throw new IOException("Invalid cave revocation response");
            return null;
        });
    }

    private static boolean valid(String value){ return value != null && !value.isEmpty() && value.length() <= 128; }

    private <T> T call(Callable<T> action) throws IOException{
        if(closed || !process.isAlive()){
            abort();
            throw new IOException("Cave server is not running");
        }
        Future<T> future;
        try{ future = executor.submit(action); }
        catch(RejectedExecutionException rejected){ abort(); throw new IOException("Cave server has been discarded", rejected); }
        inFlight = future;
        if(closed) future.cancel(true);
        try{
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt(); future.cancel(true); abort();
            throw new IOException("Interrupted while waiting for cave server", interrupted);
        }catch(TimeoutException timeout){
            future.cancel(true); abort(); throw new IOException("Cave server timed out; session discarded", timeout);
        }catch(ExecutionException failure){
            abort(); throw new IOException("Cave server failed; session discarded", failure.getCause());
        }catch(CancellationException cancelled){
            abort(); throw new IOException("Cave server request was cancelled", cancelled);
        }finally{
            if(inFlight == future) inFlight = null;
        }
    }

    /** Immediately discard the child after an uncommitted cross-world operation fails. */
    public void discard(){ abort(); }

    private void abort(){
        closed = true;
        Future<?> pending = inFlight;
        if(pending != null) pending.cancel(true);
        // A blocked pipe reader may hold a stream monitor; destroy the process
        // instead of closing buffered streams synchronously on the caller.
        process.destroyForcibly();
        executor.shutdownNow();
    }

    @Override public synchronized void close(){
        if(closed) return;
        try{
            call(() -> {
                output.writeByte(CaveNetworkProtocol.quit); output.flush();
                if(input.readUnsignedByte() != CaveNetworkProtocol.quit) throw new IOException("Invalid cave shutdown response");
                return null;
            });
        }catch(IOException ignored){
            // No player or world state is committed by this prototype.
        }finally{
            abort();
        }
    }
}
