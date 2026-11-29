package mindustry.game.caves;

import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.modules.ItemModule;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Supplier;

import static mindustry.Vars.*;

/**
 * Experimental single-team reconciliation and paired-checkpoint prototype.
 * Not installed in gameplay. Both worlds must be controlled exclusively by the
 * caller, and the surface game thread must remain blocked for every operation.
 *
 * Delta merging detects negative balances and capacity conflicts, but does not
 * establish a serial order for all recipes, buildings, units, or player actions.
 * Therefore even a successful merge is NOT sufficient for multiplayer gameplay.
 * On any failure the caller must stop both worlds and restore the last valid
 * paired checkpoint; this class cannot roll back entities or player connections.
 */
public final class CaveLiveInventoryBridge implements AutoCloseable{
    private final Thread owner = Thread.currentThread();
    private final CaveNetworkClient child;
    private final Supplier<CoreBuild> surfaceCore;
    private final int team;
    private final String[] names;
    private int[] baseline;
    private long revision;
    private boolean closed, failed;

    /** Establish a baseline only if both cores already contain the same items. */
    public CaveLiveInventoryBridge(CaveNetworkClient child, Supplier<CoreBuild> surfaceCore, int team, long revision) throws IOException{
        if(child == null || surfaceCore == null || team < 0 || team > 255 || revision < 0 || content == null ||
            content.items().size < 1 || content.items().size > 4096) throw new IllegalArgumentException("Invalid live cave bridge");
        this.child = child; this.surfaceCore = surfaceCore; this.team = team; this.revision = revision;
        names = new String[content.items().size];
        for(var item : content.items()) names[item.id] = item.name;
        try{
            Surface surface = readSurface();
            var barrier = child.freeze();
            var cave = child.inventory(barrier, team, names);
            if(!Arrays.equals(surface.counts, cave.counts()) || !valid(surface.counts, Math.min(surface.capacity, cave.capacity()))){
                throw new IOException("Cave and surface inventories do not share a valid baseline");
            }
            assertSurfaceUnchanged(surface);
            child.resume(barrier);
            baseline = surface.counts.clone();
        }catch(IOException | RuntimeException failure){
            failed = true;
            child.discard();
            throw failure;
        }
    }

    /**
     * Freeze the child, reconcile one team's independent inventory deltas, then
     * write both snapshots atomically. Directory-entry durability is not guaranteed,
     * and complete player/unit recovery is omitted. This is not a production save.
     * On error this bridge
     * permanently fails closed and kills the child; restore the prior checkpoint.
     */
    public void checkpoint(Path path, Map<String, CaveNetworkCheckpoint.Location> players) throws IOException{
        ensureUsable();
        if(path == null || players == null) throw new IllegalArgumentException("Missing paired checkpoint parameters");
        Map<String, CaveNetworkCheckpoint.Location> locations = Map.copyOf(players);
        Surface before = null;
        long writtenRevision = -1;
        boolean published = false;
        try{
            if(revision == Long.MAX_VALUE) throw new IOException("Paired checkpoint revision exhausted");
            if(asyncCore != null) asyncCore.awaitWorldTasks();
            before = readSurface();
            var barrier = child.freeze();
            var cave = child.inventory(barrier, team, names);
            int[] merged = merge(baseline, before.counts, cave.counts(), Math.min(before.capacity, cave.capacity()));
            child.replaceInventory(barrier, cave, merged);
            assertSurfaceUnchanged(before);
            replaceCounts(before.module, merged);
            writtenRevision = before.module.revision();
            byte[] surface = CaveSaveStore.instance.captureWorld();
            if(surfaceCore.get() != before.core || before.core.items != before.module || before.module.revision() != writtenRevision || before.core.storageCapacity != before.capacity){
                throw new IOException("Surface inventory changed during checkpoint");
            }
            var checkpoint = new CaveNetworkCheckpoint(revision + 1, surface, barrier.snapshot(), locations);
            checkpoint.writeAtomically(path);
            published = true;
            child.resume(barrier);
            baseline = merged;
            revision++;
        }catch(IOException | RuntimeException failure){
            failed = true;
            child.discard();
            // Before atomic publication no game tasks can run on this thread;
            // restore only if no unexpected mutation happened after our writes.
            if(!published && before != null && writtenRevision >= 0){
                try{
                    if(surfaceCore.get() != before.core || before.core.items != before.module || before.module.revision() != writtenRevision || before.core.storageCapacity != before.capacity){
                        throw new IllegalStateException("Surface changed; recover from prior checkpoint");
                    }
                    replaceCounts(before.module, before.counts);
                }catch(RuntimeException rollback){ failure.addSuppressed(rollback); }
            }
            throw failure;
        }
    }

    private Surface readSurface() throws IOException{
        CoreBuild core = surfaceCore.get();
        if(core == null || core.items == null || core.team.id != team || core.storageCapacity < 1 ||
            content.items().size != names.length || core.items.length() != names.length){
            throw new IOException("Surface core unavailable or changed");
        }
        ItemModule module = core.items;
        long itemRevision = module.revision();
        int capacity = core.storageCapacity;
        int[] counts = new int[names.length];
        for(int i = 0; i < counts.length; i++){
            if(!names[i].equals(content.item(i).name)) throw new IOException("Surface item registry changed");
            counts[i] = module.get(content.item(i));
        }
        if(!valid(counts, capacity) || core.items != module || core.storageCapacity != capacity || itemRevision != module.revision()){
            throw new IOException("Invalid or changing surface inventory");
        }
        return new Surface(core, module, capacity, itemRevision, counts);
    }

    private void assertSurfaceUnchanged(Surface snapshot) throws IOException{
        if(surfaceCore.get() != snapshot.core || snapshot.core.items != snapshot.module ||
            snapshot.core.storageCapacity != snapshot.capacity || snapshot.module.revision() != snapshot.revision){
            throw new IOException("Surface core changed while cave was frozen");
        }
    }

    private static void replaceCounts(ItemModule module, int[] counts){
        // Preserve a representable aggregate total during intermediate writes.
        for(int i = 0; i < counts.length; i++) if(counts[i] < module.get(content.item(i))) module.set(content.item(i), counts[i]);
        for(int i = 0; i < counts.length; i++) if(counts[i] > module.get(content.item(i))) module.set(content.item(i), counts[i]);
    }

    /** Refuse underflow, overflow, over-capacity and arithmetic overflow. */
    static int[] merge(int[] baseline, int[] surface, int[] cave, int capacity) throws IOException{
        if(baseline == null || surface == null || cave == null || surface.length != baseline.length || cave.length != baseline.length ||
            !valid(baseline, capacity) || !valid(surface, capacity) || !valid(cave, capacity)) throw new IOException("Incompatible shared inventory");
        int[] merged = new int[baseline.length];
        long total = 0;
        for(int i = 0; i < merged.length; i++){
            long value = (long)surface[i] + cave[i] - baseline[i];
            if(value < 0 || value > capacity) throw new IOException("Conflicting cave and surface inventory changes");
            merged[i] = (int)value;
            total += value;
        }
        if(total > Integer.MAX_VALUE) throw new IOException("Shared inventory overflow");
        return merged;
    }

    private static boolean valid(int[] counts, int capacity){
        if(capacity < 1 || counts == null || counts.length < 1) return false;
        long total = 0;
        for(int count : counts){
            if(count < 0 || count > capacity) return false;
            total += count;
        }
        return total <= Integer.MAX_VALUE;
    }

    private void ensureUsable() throws IOException{
        if(Thread.currentThread() != owner) throw new IllegalStateException("Paired bridge must run on the owning game thread");
        if(closed || failed) throw new IOException("Paired bridge is closed or failed; restore the last checkpoint");
    }

    public boolean failed(){ return failed; }

    @Override public void close(){
        if(Thread.currentThread() != owner) throw new IllegalStateException("Paired bridge must close on the owning game thread");
        if(!closed){ closed = true; child.close(); }
    }

    private record Surface(CoreBuild core, ItemModule module, int capacity, long revision, int[] counts){}
}
