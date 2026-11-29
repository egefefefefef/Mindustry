package mindustry.game.caves;

import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.modules.ItemModule;

import java.io.IOException;
import java.util.Arrays;
import java.util.function.Supplier;

import static mindustry.Vars.*;

/**
 * Experimental single-team serialized simulation bridge; not installed in the
 * game. The child must start frozen, and the caller must exclusively own the
 * child and block the surface game thread through each step. Cave ticks and
 * queued cave tasks then execute against the latest surface inventory, followed
 * by one publication to the surface core and cave archive.
 *
 * This is not production multiplayer: player handoff, multiple teams, deferred
 * task recovery, snapshots of active units, crash-safe saves, and performance
 * are unresolved. A failure requires stopping both worlds and restoring a prior
 * valid checkpoint. Never use this class to lift the multiplayer cave guards.
 */
public final class CaveSerialNetworkBridge implements AutoCloseable{
    private final Thread owner = Thread.currentThread();
    private final CaveNetworkClient child;
    private final Supplier<CoreBuild> coreProvider;
    private final int team;
    private final String[] names;
    private final CaveNetworkClient.FrozenSnapshot barrier;
    private CaveNetworkClient.Inventory caveInventory;
    private CaveArchive expected;
    private boolean failed, closed;

    public CaveSerialNetworkBridge(CaveNetworkClient child, Supplier<CoreBuild> coreProvider, int team) throws IOException{
        if(child == null || coreProvider == null || team < 0 || team > 255 || content == null ||
            content.items().size < 1 || content.items().size > 4096) throw new IllegalArgumentException("Invalid serial cave bridge");
        this.child = child; this.coreProvider = coreProvider; this.team = team;
        names = new String[content.items().size];
        for(var item : content.items()) names[item.id] = item.name;
        expected = CaveSaveStore.instance.archive();
        try{
            checkContext();
            Surface surface = capture();
            barrier = child.freezeInitial(expected.inactiveWorld());
            caveInventory = child.inventory(barrier, team, names);
            if(!Arrays.equals(surface.counts, caveInventory.counts()) ||
                !valid(surface.counts, Math.min(surface.capacity, caveInventory.capacity()))){
                throw new IOException("Frozen cave does not match the surface inventory");
            }
            verify(surface);
        }catch(IOException | RuntimeException failure){
            failed = true;
            child.discard();
            throw failure;
        }
    }

    /** Advance the cave only while this call owns the surface game thread. */
    public void step(int ticks) throws IOException{
        ensureUsable();
        if(ticks < 1 || ticks > CaveNetworkProtocol.maxAdvanceTicks) throw new IllegalArgumentException("Invalid cave step size");
        try{
            if(asyncCore != null) asyncCore.awaitWorldTasks();
            Surface before = capture();
            int capacity = Math.min(before.capacity, caveInventory.capacity());
            if(!valid(before.counts, capacity)) throw new IOException("Surface exceeds shared cave capacity");
            var result = child.advanceFrozen(barrier, caveInventory, before.counts, ticks, capacity);
            int[] counts = result.counts();
            if(!valid(counts, capacity)) throw new IOException("Cave result exceeds shared capacity");
            CaveArchive next = new CaveArchive(false, expected.seed(), barrier.snapshot());
            verify(before);
            // Reductions first prevent aggregate integer overflow mid-update.
            for(int i = 0; i < counts.length; i++) if(counts[i] < before.module.get(content.item(i))) before.module.set(content.item(i), counts[i]);
            for(int i = 0; i < counts.length; i++) if(counts[i] > before.module.get(content.item(i))) before.module.set(content.item(i), counts[i]);
            CaveSaveStore.instance.setArchive(next);
            expected = next;
            caveInventory = result;
        }catch(IOException | RuntimeException failure){
            failed = true;
            child.discard();
            throw failure;
        }
    }

    private void checkContext() throws IOException{
        if(state == null || !state.isGame() || state.isPaused() || state.rules.caveInterior || state.isCampaign() || state.isEditor() ||
            net == null || CaveSaveStore.instance.isTransferring() || CaveSaveStore.instance.archive() != expected ||
            expected == null || expected.inCave() || CaveBackground.instance.plan() != null){
            throw new IOException("Serial cave context changed");
        }
    }

    private Surface capture() throws IOException{
        checkContext();
        CoreBuild core = coreProvider.get();
        if(core == null || core.team.id != team || core.items == null || core.items.length() != names.length ||
            core.storageCapacity < 1 || content.items().size != names.length) throw new IOException("Surface core or registry changed");
        ItemModule module = core.items;
        int capacity = core.storageCapacity;
        long revision = module.revision();
        int[] counts = new int[names.length];
        for(int i = 0; i < counts.length; i++){
            if(!names[i].equals(content.item(i).name)) throw new IOException("Surface item registry changed");
            counts[i] = module.get(content.item(i));
        }
        if(!valid(counts, capacity) || core.items != module || core.storageCapacity != capacity || module.revision() != revision){
            throw new IOException("Invalid or changing surface inventory");
        }
        return new Surface(core, module, capacity, revision, counts);
    }

    private void verify(Surface before) throws IOException{
        checkContext();
        if(coreProvider.get() != before.core || before.core.items != before.module || before.core.storageCapacity != before.capacity ||
            before.module.revision() != before.revision) throw new IOException("Surface changed during serialized cave step");
    }

    private static boolean valid(int[] counts, int capacity){
        if(capacity < 1 || counts == null || counts.length < 1) return false;
        long total = 0;
        for(int amount : counts){
            if(amount < 0 || amount > capacity) return false;
            total += amount;
        }
        return total <= Integer.MAX_VALUE;
    }

    private void ensureUsable() throws IOException{
        if(Thread.currentThread() != owner) throw new IllegalStateException("Serial cave bridge must run on its owning game thread");
        if(closed || failed) throw new IOException("Serial cave bridge failed or closed; restore a valid checkpoint");
    }

    public boolean failed(){ return failed; }

    @Override public void close(){
        if(Thread.currentThread() != owner) throw new IllegalStateException("Serial cave bridge must close on its owning game thread");
        if(!closed){ closed = true; child.close(); }
    }

    private record Surface(CoreBuild core, ItemModule module, int capacity, long revision, int[] counts){}
}
