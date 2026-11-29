import mindustry.core.GameState.State;
import mindustry.game.Team;
import mindustry.game.caves.CaveAdmissionTickets;
import mindustry.game.caves.CaveArchive;
import mindustry.game.caves.CaveMultiplayer;
import mindustry.game.caves.CavePlayerTransfers;
import mindustry.game.caves.CaveSaveStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

class CaveMultiplayerTests{
    private static final String playerA = "multiplayer-test-a", playerB = "multiplayer-test-b";

    @BeforeAll
    static void init(){ ApplicationTests.launchApplication(); }

    @BeforeEach
    void load(){
        logic.reset();
        world.loadMap(ApplicationTests.testMap);
        state.set(State.playing);
        // PlayerJoin/PlayerLeave are fired by NetServer only, so the registry
        // starts empty here; stale entries from a failed assertion are cleared.
        CaveMultiplayer.instance.stop();
        CaveMultiplayer.instance.disconnectPlayer(playerA);
        CaveMultiplayer.instance.disconnectPlayer(playerB);
        CaveSaveStore.instance.clear();
        state.rules.caves = true;
    }

    @AfterEach
    void cleanup(){
        CaveMultiplayer.instance.stop();
        CaveMultiplayer.instance.disconnectPlayer(playerA);
        CaveMultiplayer.instance.disconnectPlayer(playerB);
        CaveSaveStore.instance.clear();
    }

    @Test
    void travelRemainsDisabledUntilHandoffExists(){
        assertFalse(CaveMultiplayer.travelEnabled(), "Portal travel must stay disabled until the handoff transaction exists");
    }

    @Test
    void startRequiresCavesRuleAndUnpairedWorld(){
        assertTrue(CaveMultiplayer.platformSupported(), "Tests run on a headless JVM that can launch the cave server");
        state.rules.caves = false;
        assertFalse(CaveMultiplayer.instance.canStart());
        assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, Team.sharded.id));

        state.rules.caves = true;
        assertTrue(CaveMultiplayer.instance.canStart(), "A cave-enabled custom world can start a cave child");
        assertNotNull(Team.sharded.core(), "Test map must have a Sharded core");
        CaveSaveStore.instance.setArchive(new CaveArchive(false, 1, new byte[]{1}));
        assertFalse(CaveMultiplayer.instance.canStart());
        assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, Team.sharded.id));
        CaveSaveStore.instance.clear();

        state.rules.caveInterior = true;
        assertFalse(CaveMultiplayer.instance.canStart(), "A cave interior cannot start another cave");
        assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, Team.sharded.id));
        state.rules.caveInterior = false;
        assertTrue(CaveMultiplayer.instance.canStart());
    }

    @Test
    void campaignEditorAndMenuCannotStart(){
        state.rules.caves = true;
        state.set(State.menu);
        assertFalse(CaveMultiplayer.instance.canStart());
        assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, Team.sharded.id));

        state.set(State.playing);
        state.rules.editor = true;
        assertFalse(CaveMultiplayer.instance.canStart());
        state.rules.editor = false;

        state.rules.sector = mindustry.content.SectorPresets.groundZero.sector;
        assertFalse(CaveMultiplayer.instance.canStart());
        assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, Team.sharded.id));
        state.rules.sector = null;
        assertTrue(CaveMultiplayer.instance.canStart());
    }

    @Test
    void startRejectsInvalidOrCorelessTeam(){
        assertThrows(IllegalArgumentException.class, () -> CaveMultiplayer.instance.start(1, -1));
        assertThrows(IllegalArgumentException.class, () -> CaveMultiplayer.instance.start(1, 256));
        Team coreless = null;
        for(Team team : Team.all){
            if(team != null && team.core() == null){
                coreless = team;
                break;
            }
        }
        if(coreless != null){
            Team rejected = coreless;
            assertThrows(IllegalStateException.class, () -> CaveMultiplayer.instance.start(1, rejected.id));
            assertFalse(CaveMultiplayer.instance.isStarting(), "A rejected start must not leave the manager busy");
            assertTrue(CaveMultiplayer.instance.canStart());
        }
    }

    @Test
    void registryTracksIndependentPlayers(){
        CaveMultiplayer.instance.connectPlayer(playerA);
        CaveMultiplayer.instance.connectPlayer(playerB);
        assertEquals(CavePlayerTransfers.World.surface, CaveMultiplayer.instance.worldOf(playerA));
        assertEquals(CavePlayerTransfers.World.surface, CaveMultiplayer.instance.worldOf(playerB));

        var ticket = CaveMultiplayer.instance.beginTransfer(playerA, CavePlayerTransfers.World.cave);
        assertEquals(CavePlayerTransfers.Status.applied, CaveMultiplayer.instance.commitTransfer(ticket));
        assertEquals(CavePlayerTransfers.World.cave, CaveMultiplayer.instance.worldOf(playerA));
        assertEquals(CavePlayerTransfers.World.surface, CaveMultiplayer.instance.worldOf(playerB),
            "One player's transfer must not move another player");

        assertTrue(CaveMultiplayer.instance.disconnectPlayer(playerA));
        assertNull(CaveMultiplayer.instance.worldOf(playerA));
        assertFalse(CaveMultiplayer.instance.disconnectPlayer(playerA), "Second disconnect must be a no-op");
    }

    @Test
    void registryIsIdempotentAndRejectsUnknownPlayers(){
        CaveMultiplayer.instance.connectPlayer(playerA);
        CaveMultiplayer.instance.connectPlayer(playerA);
        assertEquals(CavePlayerTransfers.World.surface, CaveMultiplayer.instance.worldOf(playerA));
        assertNull(CaveMultiplayer.instance.worldOf("multiplayer-test-unknown"));
        assertThrows(IllegalStateException.class,
            () -> CaveMultiplayer.instance.beginTransfer("multiplayer-test-unknown", CavePlayerTransfers.World.cave));
        assertNull(CaveMultiplayer.instance.worldOf(null));
        assertNull(CaveMultiplayer.instance.worldOf("x".repeat(129)));
        assertFalse(CaveMultiplayer.instance.disconnectPlayer(null));
    }

    @Test
    void stoppedStateIsFailClosedAndIdempotent(){
        assertFalse(CaveMultiplayer.instance.isRunning());
        assertFalse(CaveMultiplayer.instance.isStarting());
        assertNull(CaveMultiplayer.instance.status());
        assertEquals(-1, CaveMultiplayer.instance.port());
        assertThrows(IllegalStateException.class,
            () -> CaveMultiplayer.instance.issueTicket(new CaveAdmissionTickets.Identity(playerA, "session", 0, "Name", "en", 0, false), 1000));
        assertThrows(java.io.IOException.class, () -> CaveMultiplayer.instance.call(client -> client.status()));
        CaveMultiplayer.instance.revokeTicket(playerA);
        CaveMultiplayer.instance.stop();
        CaveMultiplayer.instance.stop();
        assertFalse(CaveMultiplayer.instance.isRunning());
    }
}
