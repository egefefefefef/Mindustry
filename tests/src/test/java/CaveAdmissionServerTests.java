import arc.struct.Seq;
import mindustry.core.GameState.State;
import arc.Core;
import mindustry.content.CaveContent;
import mindustry.core.NetServer;
import mindustry.game.Team;
import mindustry.game.caves.CaveAdmissionTickets;
import mindustry.net.ArcNetProvider;
import mindustry.net.Net;
import mindustry.net.NetConnection;
import mindustry.net.Packets.ConnectPacket;
import mindustry.net.Streamable;
import mindustry.core.Version;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the server's admission handler directly, not network routing or cave gameplay. */
class CaveAdmissionServerTests{
    @BeforeAll static void init(){ ApplicationTests.launchApplication(); }

    private static final class Connection extends NetConnection{
        int worlds;
        boolean closed;
        Connection(){ super("127.0.0.1"); }
        @Override public void send(Object object, boolean reliable){}
        @Override public void close(){ closed = true; }
        @Override public void sendStream(Streamable stream, ByteArrayOutputStream data){ worlds++; }
    }

    private static ConnectPacket packet(String ticket){
        var packet = new ConnectPacket();
        packet.uuid = "attacker-provided-identity";
        packet.usid = ticket;
        packet.name = "Cave Player";
        packet.locale = "en";
        packet.mods = new Seq<>();
        packet.version = -1;
        packet.versionType = Version.type;
        return packet;
    }

    @Test void gatedServerAcceptsOnlyOneUseTicketAndRestoresTrustedIdentityAndTeam(){
        var oldNet = net;
        var oldServer = netServer;
        try(var tickets = new CaveAdmissionTickets()){
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caveInterior = true;
            net = new Net(new ArcNetProvider(true));
            netServer = new NetServer();
            netServer.requireCaveAdmission(tickets);
            assertThrows(IllegalStateException.class, () -> netServer.requireCaveAdmission(tickets));

            var rejected = new Connection();
            net.handleServerReceived(rejected, packet("not-a-ticket"));
            assertTrue(rejected.kicked);
            assertNull(rejected.player);
            assertEquals(0, rejected.worlds);

            String token = tickets.issue(new CaveAdmissionTickets.Identity("trusted-player", "trusted-session", Team.sharded.id, "Trusted Name", "ru", 0x123456ff, true), 5000);
            var accepted = new Connection();
            net.handleServerReceived(accepted, packet(token));
            assertFalse(accepted.kicked);
            assertNotNull(accepted.player);
            assertEquals("trusted-player", accepted.uuid);
            assertEquals("trusted-session", accepted.usid);
            assertEquals(Team.sharded, accepted.player.team());
            assertEquals("Trusted Name", accepted.player.name);
            assertEquals("ru", accepted.player.locale);
            assertEquals(0x123456ff, accepted.player.color.rgba());
            assertTrue(accepted.mobile);
            assertEquals(1, accepted.worlds);

            var replay = new Connection();
            net.handleServerReceived(replay, packet(token));
            assertTrue(replay.kicked);
            assertNull(replay.player);
            assertEquals(0, replay.worlds);
        }finally{
            net = oldNet;
            netServer = oldServer;
        }
    }

    @Test void caveContentIsAvailableOnlyToTheGatedIsolatedServer() throws Exception{
        var oldNet = net;
        var oldServer = netServer;
        boolean previous = Core.settings.getBool("experimental-caves", false);
        try(var tickets = new CaveAdmissionTickets()){
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            state.rules.caveInterior = true;
            Core.settings.put("experimental-caves", true);
            net = new Net(new ArcNetProvider(true));
            netServer = new NetServer();
            var active = Net.class.getDeclaredField("active");
            var server = Net.class.getDeclaredField("server");
            active.setAccessible(true); server.setAccessible(true);
            active.setBoolean(net, true); server.setBoolean(net, true);
            assertFalse(CaveContent.available(), "An ungated loopback server is not trusted");
            active.setBoolean(net, false);
            netServer.requireCaveAdmission(tickets);
            active.setBoolean(net, true);
            assertTrue(CaveContent.available());
            assertFalse(CaveContent.ruby.isHidden());
            state.rules.caveInterior = false;
            assertFalse(CaveContent.available(), "The surface multiplayer guard must remain in force");
            state.rules.caveInterior = true;
            state.rules.caves = false;
            assertFalse(CaveContent.available());
        }finally{
            Core.settings.put("experimental-caves", previous);
            net = oldNet;
            netServer = oldServer;
        }
    }

    @Test void cannotInstallGateOnPublicTransportOrSurfaceWorld(){
        var oldNet = net;
        var oldServer = netServer;
        try(var tickets = new CaveAdmissionTickets()){
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caveInterior = true;
            net = new Net(new ArcNetProvider());
            netServer = new NetServer();
            assertThrows(IllegalStateException.class, () -> netServer.requireCaveAdmission(tickets));
            net = new Net(new ArcNetProvider(true));
            netServer = new NetServer();
            state.rules.caveInterior = false;
            assertThrows(IllegalStateException.class, () -> netServer.requireCaveAdmission(tickets));
        }finally{
            net = oldNet;
            netServer = oldServer;
        }
    }
}
