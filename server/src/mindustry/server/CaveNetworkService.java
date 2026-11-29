package mindustry.server;

import arc.ApplicationListener;
import arc.Core;
import arc.mock.MockGraphics;
import arc.util.Time;
import mindustry.content.CaveContent;
import mindustry.core.GameState.State;
import mindustry.game.Team;
import mindustry.game.caves.CaveAdmissionTickets;
import mindustry.game.caves.CaveArchive;
import mindustry.game.caves.CaveNetworkProtocol;
import mindustry.game.caves.CaveSaveStore;
import mindustry.game.caves.CaveSimulationExchange;
import mindustry.game.caves.CaveWorldTransfer;
import mindustry.net.ArcNetProvider;
import mindustry.net.Net;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.modules.ItemModule;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static mindustry.Vars.*;

/**
 * Experimental disposable isolated cave server. Not launched by gameplay.
 *
 * A parent can start it with a cave snapshot and communicate exclusively via
 * inherited stdin/stdout. The TCP/UDP listener is loopback-only and requires
 * single-use tickets, but there is no router, shared inventory, consistent paired
 * save, crash recovery or authenticated parent implementation. Do not use it for
 * real multiplayer games and do not expose the loopback listener externally.
 */
public final class CaveNetworkService{
    public static final int magic = CaveNetworkProtocol.magic, version = CaveNetworkProtocol.version;
    public static final int status = CaveNetworkProtocol.status, issue = CaveNetworkProtocol.issue;
    public static final int revoke = CaveNetworkProtocol.revoke, quit = CaveNetworkProtocol.quit, snapshot = CaveNetworkProtocol.snapshot;
    public static final int freeze = CaveNetworkProtocol.freeze, resume = CaveNetworkProtocol.resume;
    public static final int inventory = CaveNetworkProtocol.inventory, replaceInventory = CaveNetworkProtocol.replaceInventory, advance = CaveNetworkProtocol.advance;
    private static final long requestTimeout = 10;

    private CaveNetworkService(){}

    public static void main(String[] args){
        DataOutputStream output = new DataOutputStream(new BufferedOutputStream(System.out));
        System.setOut(System.err);
        boolean generate = args.length == 7 && "--generate".equals(args[3]) && "--frozen".equals(args[6]);
        if(!generate && args.length != 3 && (args.length != 4 || !"--frozen".equals(args[3]))){
            System.err.println("Usage: CaveNetworkService input.msav isolated-data-directory loopback-port [--frozen | --generate seed team --frozen]");
            System.exit(2);
        }
        try{
            Path input = Path.of(args[0]).toAbsolutePath().normalize();
            Path data = Path.of(args[1]).toAbsolutePath().normalize();
            int port = Integer.parseInt(args[2]);
            boolean initiallyFrozen = args.length == 4 || generate;
            long seed = generate ? Long.parseLong(args[4]) : 0;
            int team = generate ? Integer.parseInt(args[5]) : 0;
            if(!Files.isRegularFile(input) || Files.size(input) < 1 || Files.size(input) > CaveArchive.maxSnapshotBytes || port < 1 || port > 65535 || team < 0 || team > 255){
                throw new IllegalArgumentException("Invalid cave snapshot or port");
            }
            byte[] expectedHash = CaveSimulationExchange.digest(input);
            var tickets = new CaveAdmissionTickets();
            new CaveBarrierApplication(new ApplicationListener(){
                @Override public void init(){
                    try{
                        CaveSimulationWorker.initializeWorld(input, data, new Net(new ArcNetProvider(true)), generate);
                        // Snapshot must not change between identity verification and load.
                        if(!java.util.Arrays.equals(expectedHash, CaveSimulationExchange.digest(input))){
                            throw new IOException("World snapshot changed during startup");
                        }
                        if(generate) CaveWorldTransfer.createInIsolatedProcess(seed, Team.get(team));
                        netServer.requireCaveAdmission(tickets);
                        // Advertise content visibility in world data only; this
                        // does not enable ordinary multiplayer or portal travel.
                        state.rules.caveNetworkContent = true;
                        state.set(State.playing);
                        net.host(port);
                        if(initiallyFrozen) ((CaveBarrierApplication)Core.app).freeze();
                        output.writeInt(magic);
                        output.writeInt(version);
                        output.writeInt(port);
                        output.write(expectedHash);
                        output.writeBoolean(initiallyFrozen);
                        output.writeBoolean(generate);
                        if(generate){
                            asyncCore.awaitWorldTasks();
                            byte[] generated = CaveSaveStore.instance.captureWorld();
                            output.writeInt(generated.length);
                            output.write(CaveSimulationExchange.digest(generated));
                            output.write(generated);
                        }
                        output.flush();
                        Thread reader = new Thread(() -> serve(new DataInputStream(new BufferedInputStream(System.in)), output, tickets, initiallyFrozen), "Cave server control");
                        reader.setDaemon(true);
                        reader.start();
                    }catch(Throwable error){
                        error.printStackTrace(System.err);
                        tickets.close();
                        System.exit(1);
                    }
                }

                @Override public void update(){
                    if(((CaveBarrierApplication)Core.app).frozen()) return;
                    asyncCore.begin();
                    logic.update();
                    netServer.update();
                    asyncCore.end();
                }
            }, error -> {
                error.printStackTrace(System.err);
                tickets.close();
                System.exit(1);
            });
        }catch(Throwable error){
            error.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void serve(DataInputStream in, DataOutputStream out, CaveAdmissionTickets tickets, boolean initiallyFrozen){
        long nextBarrier = 1, activeBarrier = 0;
        boolean unclaimedStartupBarrier = initiallyFrozen;
        try{
            while(true){
                int command = in.read();
                if(command < 0) break; // parent disappeared; never leave an orphan server
                if(command == quit){
                    out.writeByte(quit); out.flush();
                    break;
                }else if(command == status){
                    double[] snapshot = onMain(() -> new double[]{state.tick, mindustry.gen.Groups.player.size(), mindustry.gen.Groups.weather.size(), CaveContent.available() ? 1 : 0});
                    out.writeByte(status); out.writeDouble(snapshot[0]);
                    out.writeInt((int)snapshot[1]); out.writeInt((int)snapshot[2]); out.writeBoolean(snapshot[3] != 0); out.flush();
                }else if(command == snapshot){
                    // This captures the child at a single game-thread boundary.
                    // It is NOT a consistent paired save with the surface.
                    byte[] data = onMain(() -> {
                        asyncCore.awaitWorldTasks();
                        return CaveSaveStore.instance.captureWorld();
                    });
                    out.writeByte(snapshot); out.writeInt(data.length);
                    out.write(CaveSimulationExchange.digest(data)); out.write(data); out.flush();
                }else if(command == freeze){
                    if(activeBarrier != 0 || nextBarrier == Long.MAX_VALUE) throw new IOException("Invalid cave freeze request");
                    long barrier = nextBarrier++;
                    boolean alreadyFrozen = unclaimedStartupBarrier;
                    byte[] data = onMain(() -> {
                        var app = (CaveBarrierApplication)Core.app;
                        if(alreadyFrozen){
                            if(!app.frozen()) throw new IllegalStateException("Startup barrier was lost");
                        }else{
                            app.freeze();
                        }
                        asyncCore.awaitWorldTasks();
                        return CaveSaveStore.instance.captureWorld();
                    });
                    unclaimedStartupBarrier = false;
                    activeBarrier = barrier;
                    out.writeByte(freeze); out.writeLong(barrier); out.writeInt(data.length);
                    out.write(CaveSimulationExchange.digest(data)); out.write(data); out.flush();
                }else if(command == resume){
                    long barrier = in.readLong();
                    if(activeBarrier == 0 || barrier != activeBarrier) throw new IOException("Invalid cave barrier token");
                    onMain(() -> { ((CaveBarrierApplication)Core.app).resume(); return null; });
                    activeBarrier = 0;
                    out.writeByte(resume); out.writeLong(barrier); out.flush();
                }else if(command == inventory){
                    long barrier = in.readLong(); int team = in.readInt();
                    if(activeBarrier == 0 || barrier != activeBarrier || team < 0 || team > 255) throw new IOException("Invalid cave inventory request");
                    InventoryData data = onMain(() -> readInventory(team));
                    out.writeByte(inventory); out.writeLong(barrier); out.writeInt(team);
                    out.writeInt(data.capacity()); out.writeLong(data.revision()); out.writeInt(data.names().length);
                    for(int i = 0; i < data.names().length; i++){
                        out.writeUTF(data.names()[i]); out.writeInt(data.counts()[i]);
                    }
                    out.flush();
                }else if(command == replaceInventory || command == advance){
                    long barrier = in.readLong(); int team = in.readInt(), capacity = in.readInt();
                    long revision = in.readLong(); int length = in.readInt();
                    int ticks = command == advance ? in.readInt() : 0;
                    int sharedCapacity = command == advance ? in.readInt() : capacity;
                    if(activeBarrier == 0 || barrier != activeBarrier || team < 0 || team > 255 || capacity < 1 ||
                        revision < 0 || length < 1 || length > 4096 || sharedCapacity < 1 || sharedCapacity > capacity ||
                        (command == advance && (ticks < 1 || ticks > CaveNetworkProtocol.maxAdvanceTicks))){
                        throw new IOException("Invalid cave inventory replacement");
                    }
                    int[] counts = new int[length]; long total = 0;
                    for(int i = 0; i < length; i++){
                        counts[i] = in.readInt();
                        if(counts[i] < 0 || counts[i] > sharedCapacity) throw new IOException("Invalid cave item amount");
                        total += counts[i];
                    }
                    if(total > Integer.MAX_VALUE) throw new IOException("Cave inventory overflow");
                    Replacement result = onMain(() -> replaceInventory(team, capacity, revision, counts, ticks, sharedCapacity));
                    out.writeByte(command); out.writeLong(barrier); out.writeInt(team); out.writeLong(result.revision());
                    if(command == advance){
                        out.writeInt(result.counts().length);
                        for(int amount : result.counts()) out.writeInt(amount);
                    }
                    out.writeInt(result.snapshot().length); out.write(CaveSimulationExchange.digest(result.snapshot()));
                    out.write(result.snapshot()); out.flush();
                }else if(command == issue){
                    String player = in.readUTF(), usid = in.readUTF();
                    int team = in.readInt();
                    String name = in.readUTF(), locale = in.readUTF();
                    int color = in.readInt(); boolean mobile = in.readBoolean();
                    long lifetime = in.readLong();
                    var identity = new CaveAdmissionTickets.Identity(player, usid, team, name, locale, color, mobile);
                    String token = onMain(() -> {
                        if(Team.get(team).core() == null || Team.get(team).core().block != CaveContent.caveCore){
                            throw new IllegalArgumentException("Requested team has no cave core");
                        }
                        return tickets.issue(identity, lifetime);
                    });
                    out.writeByte(issue); out.writeUTF(token); out.flush();
                }else if(command == revoke){
                    String player = in.readUTF();
                    tickets.revoke(player);
                    out.writeByte(revoke); out.flush();
                }else{
                    throw new IOException("Unknown cave server command");
                }
            }
            tickets.close();
            System.exit(0);
        }catch(Throwable failure){
            failure.printStackTrace(System.err);
            tickets.close();
            System.exit(1);
        }
    }

    private record InventoryData(int capacity, long revision, String[] names, int[] counts){}
    private record Replacement(long revision, int[] counts, byte[] snapshot){}

    private static CoreBuild caveCore(int team){
        if(!((CaveBarrierApplication)Core.app).frozen()) throw new IllegalStateException("Cave inventory requires a barrier");
        CoreBuild core = Team.get(team).core();
        if(core == null || core.block != CaveContent.caveCore || core.items == null || core.storageCapacity < 1){
            throw new IllegalStateException("Cave core unavailable");
        }
        return core;
    }

    private static InventoryData readInventory(int team){
        CoreBuild core = caveCore(team);
        int size = content.items().size;
        if(size < 1 || size > 4096 || core.items.length() != size) throw new IllegalStateException("Invalid cave item registry");
        ItemModule module = core.items;
        long revision = module.revision();
        String[] names = new String[size]; int[] counts = new int[size]; long total = 0;
        for(int i = 0; i < size; i++){
            names[i] = content.item(i).name;
            counts[i] = module.get(content.item(i));
            if(counts[i] < 0 || counts[i] > core.storageCapacity) throw new IllegalStateException("Invalid cave inventory");
            total += counts[i];
        }
        if(total > Integer.MAX_VALUE || revision < 0 || core.items != module || module.revision() != revision){
            throw new IllegalStateException("Invalid or changing cave inventory");
        }
        return new InventoryData(core.storageCapacity, revision, names, counts);
    }

    private static Replacement replaceInventory(int team, int capacity, long revision, int[] counts, int ticks, int sharedCapacity){
        CoreBuild core = caveCore(team);
        ItemModule module = core.items;
        if(core.storageCapacity != capacity || module.revision() != revision || counts.length != content.items().size || module.length() != counts.length){
            throw new IllegalStateException("Stale cave inventory transaction");
        }
        // Reductions first keep the aggregate item total within the integer
        // bound even when items move between types.
        for(int i = 0; i < counts.length; i++) if(counts[i] < module.get(content.item(i))) module.set(content.item(i), counts[i]);
        for(int i = 0; i < counts.length; i++) if(counts[i] > module.get(content.item(i))) module.set(content.item(i), counts[i]);
        // The parent must keep the surface game thread blocked during these
        // ticks; the child remains frozen between explicit advances. Pending
        // game tasks are replayed before the first tick, never between worlds.
        int originalRuleCapacity = state.rules.caveStorageCapacity;
        InventoryData result;
        try{
            if(ticks > 0){
                state.rules.caveStorageCapacity = sharedCapacity;
                core.storageCapacity = sharedCapacity;
                ((CaveBarrierApplication)Core.app).drainFrozen();
                for(int i = 0; i < ticks; i++){
                    ((MockGraphics)Core.graphics).incrementFrameId();
                    Time.updateGlobal();
                    asyncCore.begin();
                    logic.update();
                    netServer.update();
                    asyncCore.end();
                }
            }
            asyncCore.awaitWorldTasks();
            result = readInventory(team);
            if(ticks > 0 && (core.storageCapacity != sharedCapacity || state.rules.caveStorageCapacity != sharedCapacity)){
                throw new IllegalStateException("Shared cave capacity changed during advance");
            }
        }finally{
            if(ticks > 0){
                state.rules.caveStorageCapacity = originalRuleCapacity;
                if(Team.get(team).core() == core) core.storageCapacity = capacity;
            }
        }
        if(Team.get(team).core() != core || core.items != module || core.storageCapacity != capacity){
            throw new IllegalStateException("Cave core changed during inventory advance");
        }
        byte[] snapshot = CaveSaveStore.instance.captureWorld();
        if(Team.get(team).core() != core || core.items != module || core.storageCapacity != capacity || module.revision() != result.revision()){
            throw new IllegalStateException("Cave core changed during inventory capture");
        }
        return new Replacement(result.revision(), result.counts(), snapshot);
    }

    private static <T> T onMain(Supplier<T> action) throws Exception{
        var result = new CompletableFuture<T>();
        ((CaveBarrierApplication)Core.app).postControl(() -> {
            try{ result.complete(action.get()); }
            catch(Throwable failure){ result.completeExceptionally(failure); }
        });
        return result.get(requestTimeout, TimeUnit.SECONDS);
    }
}
