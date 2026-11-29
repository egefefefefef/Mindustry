package mindustry.game.caves;

import mindustry.content.CaveContent;
import mindustry.core.GameState.State;
import mindustry.game.Rules;
import mindustry.game.Team;
import mindustry.io.SaveIO;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.modules.ItemModule;

import java.io.*;
import java.util.zip.InflaterInputStream;

import static mindustry.Vars.*;

/** Transactional switch between two saved worlds, with shared team-core items. */
public final class CaveWorldTransfer{
    private CaveWorldTransfer(){}

    /** Create and enter the first cave; the source world is snapshotted first. */
    public static void createCave(long seed){
        var store = CaveSaveStore.instance;
        if(store.archive() != null || store.isTransferring()) throw new IllegalStateException("Cave already exists or a switch is running");
        if(!CaveContent.available()) throw new IllegalStateException("Caves are not enabled for this local custom game");
        if(control != null && control.saves != null && control.saves.isSaving()) throw new IllegalStateException("Wait for the current save to finish");
        Team team = player != null ? player.team() : state.rules.defaultTeam;
        CoreBuild source = team.core();
        if(source == null) throw new IllegalStateException("A team core is required to share resources");
        if(asyncCore != null) asyncCore.awaitWorldTasks();
        ItemModule items = source.items.copy();
        int capacity = source.storageCapacity;
        for(var item : content.items()){
            if(items.get(item) > capacity) throw new IllegalStateException("Surface core already exceeds its capacity for " + item.name);
        }
        Rules caveRules = state.rules.copy();
        var surfaceMap = state.map;
        State previousState = state.getState();
        byte[] surface = store.captureWorld();
        store.transferring(true);
        try{
            CoreBuild caveCore = generateCave(seed, team, capacity, items, caveRules, surfaceMap);
            store.setArchive(new CaveArchive(true, seed, surface));
            if(player != null){
                player.team(team);
                player.add();
                CoreBlock.playerSpawn(caveCore.tile, player);
            }
            state.set(previousState);
        }catch(Exception failure){
            try{
                load(surface);
                store.clear();
                state.set(previousState);
            }catch(Exception rollback){
                failure.addSuppressed(rollback);
            }
            throw new IllegalStateException("Cave creation failed; surface restored if rollback succeeded", failure);
        }finally{
            store.transferring(false);
        }
    }

    /**
     * Generate in a disposable, headless process from a loaded surface snapshot.
     * The process must not have opened its network listener yet. This replaces
     * its world, so it must never be called in the surface server process.
     * The caller owns failure handling and must discard the child on any error.
     */
    public static void createInIsolatedProcess(long seed, Team team){
        if(!headless || net == null || net.active() || !net.isLoopbackOnly() || state == null || state.isCampaign() || state.isEditor() ||
            state.rules.caveInterior || !state.rules.caves || CaveSaveStore.instance.archive() != null || team == null){
            throw new IllegalStateException("Expected an unpaired cave-enabled surface in an isolated offline process");
        }
        CoreBuild source = team.core();
        if(source == null || source.items == null || source.storageCapacity < 1){
            throw new IllegalStateException("A surface team core is required");
        }
        if(asyncCore != null) asyncCore.awaitWorldTasks();
        ItemModule items = source.items.copy();
        int capacity = source.storageCapacity;
        for(var item : content.items()){
            if(items.get(item) < 0 || items.get(item) > capacity) throw new IllegalStateException("Invalid surface core inventory");
        }
        generateCave(seed, team, capacity, items, state.rules.copy(), state.map);
    }

    private static CoreBuild generateCave(long seed, Team team, int capacity, ItemModule items, Rules caveRules, mindustry.maps.Map surfaceMap){
        logic.reset();
        state.rules = caveRules;
        state.rules.waves = false;
        state.rules.attackMode = false;
        state.rules.pvp = false;
        state.rules.limitMapArea = false;
        state.rules.env = defaultEnv;
        state.rules.weatherCycle = false;
        state.rules.caveInterior = true;
        state.rules.weather.clear();
        state.rules.coreIncinerates = false;
        state.rules.caveStorageCapacity = capacity;
        state.rules.blockWhitelist = false;
        for(var block : content.blocks()) if(block instanceof CoreBlock) state.rules.bannedBlocks.add(block);
        state.map = surfaceMap;
        world.loadGenerator(128, 128, tiles -> {
            CaveMapGenerator.populate(tiles, seed);
            tiles.getn(64, 64).setBlock(CaveContent.caveCore, team);
            tiles.getn(70, 64).setBlock(CaveContent.cavePortal, team);
        });
        CoreBuild caveCore = team.core();
        if(caveCore == null || caveCore.storageCapacity < capacity) throw new IllegalStateException("Failed to create the cave core");
        caveCore.items.set(items);
        return caveCore;
    }

    /** Switch to the inactive world recorded in the current save. */
    public static void travel(){
        var store = CaveSaveStore.instance;
        CaveArchive archive = store.archive();
        if(archive == null) throw new IllegalStateException("No inactive cave world");
        if(store.isTransferring()) throw new IllegalStateException("Already switching worlds");
        if(!archive.inCave() && CaveTickStore.instance.snapshot().ticks() > 0){
            throw new IllegalStateException("Wait for pending cave simulation before travelling");
        }
        if(state == null || !state.isGame() || state.isCampaign() || state.isEditor() || net == null || net.active()){
            throw new IllegalStateException("Cave travel is only available in local custom games");
        }
        if(control != null && control.saves != null && control.saves.isSaving()){
            throw new IllegalStateException("Wait for the current save to finish");
        }
        Team team = player != null ? player.team() : state.rules.defaultTeam;
        CoreBuild origin = team.core();
        if(origin == null) throw new IllegalStateException("A team core is required to share resources");
        if(asyncCore != null) asyncCore.awaitWorldTasks();
        ItemModule items = origin.items.copy();
        State previousState = state.getState();
        byte[] originSnapshot = store.captureWorld();
        byte[] targetSnapshot = archive.inactiveWorld();
        CaveBackground background = CaveBackground.instance;
        CaveBackground.Plan oldPlan = background.plan();
        CaveBackground.Plan nextPlan = archive.inCave() ? (CaveFullRuntime.configured() ? null : CaveBackground.capture(team)) : oldPlan;
        store.transferring(true);
        try{
            load(targetSnapshot);
            CoreBuild target = team.core();
            if(target == null) throw new IllegalStateException("Destination has no team core");
            for(var item : content.items()){
                if(items.get(item) > target.storageCapacity){
                    throw new IllegalStateException("Destination core lacks storage capacity for " + item.name);
                }
            }
            target.items.set(items);
            if(!archive.inCave()) CaveBackground.apply(nextPlan);
            store.setArchive(new CaveArchive(!archive.inCave(), archive.seed(), originSnapshot));
            background.setPlan(archive.inCave() ? nextPlan : null);
            state.set(previousState);
        }catch(Exception failure){
            try{
                load(originSnapshot);
                store.setArchive(archive);
                background.setPlan(oldPlan);
                state.set(previousState);
            }catch(Exception rollback){
                failure.addSuppressed(rollback);
            }
            throw new IllegalStateException("World switch failed; original world restored if rollback succeeded", failure);
        }finally{
            store.transferring(false);
        }
    }

    private static void load(byte[] snapshot){
        SaveIO.load(new InflaterInputStream(new ByteArrayInputStream(snapshot)), world.context);
    }
}
