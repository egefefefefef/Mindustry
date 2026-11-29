import arc.Core;
import arc.net.Client;
import arc.net.Connection;
import arc.net.DcReason;
import arc.net.NetListener;
import arc.net.Server;
import arc.struct.Seq;
import mindustry.content.Blocks;
import mindustry.content.Weathers;
import mindustry.type.Weather.WeatherEntry;
import mindustry.core.GameState.State;
import mindustry.core.Version;
import mindustry.game.Team;
import mindustry.game.caves.CaveSaveStore;
import mindustry.game.caves.CaveWorldTransfer;
import mindustry.game.caves.CaveNetworkClient;
import mindustry.game.caves.CaveAdmissionTickets;
import mindustry.game.caves.CaveRelayLink;
import mindustry.game.caves.CaveRelayRoute;
import mindustry.game.caves.CaveLiveInventoryBridge;
import mindustry.game.caves.CaveNetworkCheckpoint;
import mindustry.game.caves.CaveSerialNetworkBridge;
import mindustry.gen.ConnectConfirmCallPacket;
import mindustry.net.ArcNetProvider;
import mindustry.net.Net;
import mindustry.net.Packets.ConnectPacket;
import mindustry.net.Packets.StreamBegin;
import mindustry.server.CaveNetworkService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static mindustry.Vars.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real process and ArcNet handshake; does not implement a playable cave transfer. */
class CaveNetworkProcessTests{
    @TempDir Path directory;
    @BeforeAll static void init(){ ApplicationTests.launchApplication(); }

    @Test void isolatedCaveTicksAndAuthenticatesRealConnectionsWithoutReplacingSurface() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        var previousGraphics = Core.graphics;
        Process child = null;
        ExecutorService reads = Executors.newSingleThreadExecutor();
        RelayHarness first = null;
        Client second = null, rejected = null;
        Path log = directory.resolve("child.log");
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            world.tile(5, 5).setBlock(Blocks.copperWall, Team.sharded);
            var surfaceRain = new WeatherEntry(Weathers.rain);
            surfaceRain.always = true;
            state.rules.weather.add(surfaceRain);
            CaveWorldTransfer.createCave(12345);
            // Simulate an old cave save with an invalid weather rule. The live
            // child must still suppress it while surface rain remains active.
            var staleCaveRain = new WeatherEntry(Weathers.rain);
            staleCaveRain.always = true;
            state.rules.weather.add(staleCaveRain);
            byte[] cave = CaveSaveStore.instance.captureWorld();
            CaveWorldTransfer.travel();
            assertFalse(state.rules.caveInterior);
            double surfaceTick = state.tick;
            Path snapshot = directory.resolve("cave.msav");
            Files.write(snapshot, cave);
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var socket = new ServerSocket(0, 1, localhost)){
                port = socket.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            assertNotNull(classpath);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            child = new ProcessBuilder(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                snapshot.toString(), directory.resolve("child-data").toString(), String.valueOf(port))
                .redirectError(log.toFile()).start();
            var in = new DataInputStream(new BufferedInputStream(child.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(child.getOutputStream()));
            assertEquals(CaveNetworkService.magic, read(reads, in::readInt));
            assertEquals(CaveNetworkService.version, read(reads, in::readInt));
            assertEquals(port, read(reads, in::readInt));
            byte[] digest = new byte[32]; read(reads, () -> { in.readFully(digest); return null; });
            assertArrayEquals(mindustry.game.caves.CaveSimulationExchange.digest(snapshot), digest);
            assertFalse(read(reads, in::readBoolean));
            assertFalse(read(reads, in::readBoolean)); // existing cave, not generated from a surface

            double before = tick(out, in, reads);
            assertEquals(surfaceTick, state.tick, "Child cannot mutate the parent world");
            Core.graphics = new arc.mock.MockGraphics(){ @Override public float getDeltaTime(){ return 1f / 60f; } };
            logic.update();
            assertTrue(state.tick > surfaceTick, "Surface world advances independently");
            assertTrue(Weathers.rain.isActive(), "Surface rain must remain active");
            Thread.sleep(250);
            double after = tick(out, in, reads);
            assertTrue(after > before, "Child must advance its own world without a step request");
            assertSame(Blocks.copperWall, world.tile(5, 5).block());

            String token1 = issue(out, in, reads, "player-one", "session-one");
            String token2 = issue(out, in, reads, "player-two", "session-two");
            var firstReady = new CountDownLatch(1);
            var secondReady = new CountDownLatch(1);
            var firstClosed = new CountDownLatch(1);
            first = RelayHarness.start(port, token1, firstReady, firstClosed);
            assertTrue(firstReady.await(20, TimeUnit.SECONDS), "First client should receive cave world through the relay");
            first.external.sendTCP(new ConnectConfirmCallPacket());
            second = connect(port, token2, "Two", secondReady, null);
            assertTrue(secondReady.await(20, TimeUnit.SECONDS), "Second client should receive cave world");
            second.sendTCP(new ConnectConfirmCallPacket());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int connectedPlayers;
            do{
                connectedPlayers = players(out, in, reads);
                if(connectedPlayers == 2) break;
                Thread.sleep(50);
            }while(System.nanoTime() < deadline);
            assertEquals(2, connectedPlayers, "Both authenticated clients must be active in the child world");
            byte[] liveSnapshot = snapshot(out, in, reads);
            assertTrue(mindustry.io.SaveIO.getMeta(new DataInputStream(new java.util.zip.InflaterInputStream(
                new ByteArrayInputStream(liveSnapshot)))).rules.caveInterior);
            assertEquals(2, players(out, in, reads), "Capturing a cave snapshot must not disconnect players");
            assertFalse(state.rules.caveInterior, "Capturing the child must not replace the surface world");
            var rejectedClosed = new CountDownLatch(1);
            var unexpectedWorld = new AtomicBoolean();
            rejected = connect(port, token1, "Replay", null, new Rejection(rejectedClosed, unexpectedWorld));
            assertTrue(rejectedClosed.await(20, TimeUnit.SECONDS), "Replayed token must be rejected");
            assertFalse(unexpectedWorld.get(), "Rejected client must not receive the cave world");
            Frozen frozen = freeze(out, in, reads);
            assertTrue(mindustry.io.SaveIO.getMeta(new DataInputStream(new java.util.zip.InflaterInputStream(
                new ByteArrayInputStream(frozen.snapshot())))).rules.caveInterior);
            double frozenTick = tick(out, in, reads);
            first.close();
            assertTrue(firstClosed.await(5, TimeUnit.SECONDS));
            assertTrue(first.link.isClosed());
            Thread.sleep(250);
            assertEquals(frozenTick, tick(out, in, reads), "Frozen cave must not advance");
            assertEquals(2, players(out, in, reads), "Network disconnect must be held behind the cave barrier");
            resume(out, in, reads, frozen.token());
            CaveRelayLink closedLink = first.link;
            assertThrows(IOException.class, () -> closedLink.send(captureClientFrame(new ConnectConfirmCallPacket()), true));
            closedLink.close(); // idempotent
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            do{
                connectedPlayers = players(out, in, reads);
                if(connectedPlayers == 1) break;
                Thread.sleep(50);
            }while(System.nanoTime() < deadline);
            assertEquals(1, connectedPlayers, "Closing one relay must leave the other player active");
            assertSame(Blocks.copperWall, world.tile(5, 5).block());
            assertFalse(state.rules.caveInterior);
            out.writeByte(CaveNetworkService.quit); out.flush();
            assertEquals(CaveNetworkService.quit, read(reads, in::readUnsignedByte));
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Child should exit on parent shutdown");
            assertEquals(0, child.exitValue(), Files.exists(log) ? Files.readString(log) : "No child log");
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Isolated cave process test failed. Child log: " + childLog, failure);
        }finally{
            if(first != null) first.close();
            if(second != null) second.stop();
            if(rejected != null) rejected.stop();
            if(child != null && child.isAlive()) child.destroyForcibly();
            reads.shutdownNow();
            Core.graphics = previousGraphics;
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void parentControlClientChecksIdentityAndDiscardsFailedSession() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("client-child.log");
        Client replay = null, admitted = null;
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            CaveWorldTransfer.createCave(54321);
            Path snapshot = directory.resolve("client-cave.msav");
            Files.write(snapshot, CaveSaveStore.instance.captureWorld());
            CaveWorldTransfer.travel();
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var tcp = new ServerSocket(0, 1, localhost)){
                port = tcp.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                snapshot.toString(), directory.resolve("client-data").toString(), String.valueOf(port));
            try(var control = CaveNetworkClient.launch(command, log, snapshot, port, 30000)){
                assertTrue(control.status().tick() >= 0);
                assertEquals(0, control.status().players());
                assertEquals(0, control.status().weather());
                assertTrue(control.status().caveContentAvailable(), "Private cave server must enable cave content");
                byte[] snapshotData = control.snapshot();
                assertTrue(mindustry.io.SaveIO.getMeta(new DataInputStream(new java.util.zip.InflaterInputStream(
                    new ByteArrayInputStream(snapshotData)))).rules.caveInterior);
                var barrier = control.freeze();
                assertTrue(barrier.snapshot().length > 0);
                double frozenTick = control.status().tick();
                Thread.sleep(100);
                assertEquals(frozenTick, control.status().tick());
                assertThrows(IllegalStateException.class, control::freeze);
                String[] itemNames = new String[content.items().size];
                for(var item : content.items()) itemNames[item.id] = item.name;
                var inventory = control.inventory(barrier, Team.sharded.id, itemNames);
                int[] replacement = inventory.counts();
                int copper = mindustry.content.Items.copper.id;
                replacement[copper] += replacement[copper] == inventory.capacity() ? -1 : 1;
                assertThrows(IllegalArgumentException.class, () -> control.advanceFrozen(barrier, inventory, replacement, 0));
                double beforeAdvance = control.status().tick();
                var advanced = control.advanceFrozen(barrier, inventory, replacement, 3);
                assertEquals(beforeAdvance + 3d, control.status().tick(), 0.0001d);
                assertArrayEquals(replacement, advanced.counts());
                Thread.sleep(100);
                assertEquals(beforeAdvance + 3d, control.status().tick(), 0.0001d, "Child remains frozen between explicit steps");
                replacement[copper] += replacement[copper] == advanced.capacity() ? -1 : 1;
                var updated = control.replaceInventory(barrier, advanced, replacement);
                assertArrayEquals(replacement, updated.counts());
                assertTrue(updated.revision() > inventory.revision());
                int[] invalid = replacement.clone(); invalid[copper] = -1;
                assertThrows(IllegalArgumentException.class, () -> control.replaceInventory(barrier, updated, invalid));
                assertArrayEquals(replacement, control.inventory(barrier, Team.sharded.id, itemNames).counts());
                Path restoredSnapshot = directory.resolve("updated-cave.msav");
                Files.write(restoredSnapshot, barrier.snapshot());
                int restoredPort;
                try(var tcp = new ServerSocket(0, 1, localhost)){
                    restoredPort = tcp.getLocalPort();
                    try(var udp = new DatagramSocket(new InetSocketAddress(localhost, restoredPort))){ assertEquals(restoredPort, udp.getLocalPort()); }
                }
                var restoredCommand = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                    restoredSnapshot.toString(), directory.resolve("restored-data").toString(), String.valueOf(restoredPort));
                try(var restored = CaveNetworkClient.launch(restoredCommand, directory.resolve("restored.log"), restoredSnapshot, restoredPort, 30000)){
                    var restoredBarrier = restored.freeze();
                    assertArrayEquals(replacement, restored.inventory(restoredBarrier, Team.sharded.id, itemNames).counts(),
                        "Updated inventory must survive loading the captured cave snapshot");
                    restored.resume(restoredBarrier);
                }
                control.resume(barrier);
                assertThrows(IllegalArgumentException.class, () -> control.resume(barrier));
                assertThrows(IllegalArgumentException.class, () -> control.inventory(barrier, Team.sharded.id, itemNames));
                String admittedToken = control.issue(new CaveAdmissionTickets.Identity("active-player", "active-session", Team.sharded.id, "Active", "en", 0xff00ffff, false), 30000);
                var worldReady = new CountDownLatch(1);
                admitted = connect(port, admittedToken, "Active", worldReady, null);
                assertTrue(worldReady.await(20, TimeUnit.SECONDS));
                admitted.sendTCP(new ConnectConfirmCallPacket());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while(control.status().players() != 1 && System.nanoTime() < deadline) Thread.sleep(50);
                assertEquals(1, control.status().players());
                var secondBarrier = control.freeze();
                admitted.stop();
                Thread.sleep(250);
                assertEquals(1, control.status().players(), "Disconnect stays queued while frozen");
                var prior = control.inventory(secondBarrier, Team.sharded.id, itemNames);
                control.advanceFrozen(secondBarrier, prior, prior.counts(), 1);
                assertEquals(0, control.status().players(), "Explicit frozen step processes queued disconnect");
                control.resume(secondBarrier);
                String token = control.issue(new CaveAdmissionTickets.Identity("player", "session", Team.sharded.id, "Player", "en", 0xff00ffff, false), 30000);
                control.revoke("player");
                var disconnected = new CountDownLatch(1);
                var unexpectedWorld = new AtomicBoolean();
                replay = connect(port, token, "Revoked", null, new Rejection(disconnected, unexpectedWorld));
                assertTrue(disconnected.await(20, TimeUnit.SECONDS));
                assertFalse(unexpectedWorld.get());
                // A request for a team without a cave core must fail closed and
                // invalidate the entire child process and control session.
                assertThrows(IOException.class, () -> control.issue(new CaveAdmissionTickets.Identity("player", "session", Team.crux.id, "Player", "en", 0xff00ffff, false), 30000));
                assertThrows(IOException.class, control::status);
            }
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Cave control client test failed. Child log: " + childLog, failure);
        }finally{
            if(replay != null) replay.stop();
            if(admitted != null) admitted.stop();
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void reconcilesBothRealWorldsAndFailsClosedOnDoubleSpend() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("bridge-child.log");
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            Team.sharded.core().items.clear();
            Team.sharded.core().items.set(mindustry.content.Items.copper, 100);
            CaveWorldTransfer.createCave(45678);
            Path snapshot = directory.resolve("bridge-cave.msav");
            Files.write(snapshot, CaveSaveStore.instance.captureWorld());
            CaveWorldTransfer.travel();
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var tcp = new ServerSocket(0, 1, localhost)){
                port = tcp.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                snapshot.toString(), directory.resolve("bridge-data").toString(), String.valueOf(port));
            String[] names = new String[content.items().size];
            for(var item : content.items()) names[item.id] = item.name;
            int copper = mindustry.content.Items.copper.id;
            Path checkpoint = directory.resolve("pair.checkpoint");
            try(var control = CaveNetworkClient.launch(command, log, snapshot, port, 30000);
                var bridge = new CaveLiveInventoryBridge(control, Team.sharded::core, Team.sharded.id, 0)){
                // Independently simulate a surface withdrawal and cave deposit.
                Team.sharded.core().items.set(mindustry.content.Items.copper, 90);
                var barrier = control.freeze();
                var cave = control.inventory(barrier, Team.sharded.id, names);
                int[] counts = cave.counts(); counts[copper] = 107;
                control.replaceInventory(barrier, cave, counts);
                control.resume(barrier);
                bridge.checkpoint(checkpoint, Map.of());
                assertEquals(97, Team.sharded.core().items.get(mindustry.content.Items.copper));
                var after = control.freeze();
                assertEquals(97, control.inventory(after, Team.sharded.id, names).counts()[copper]);
                control.resume(after);
                var saved = CaveNetworkCheckpoint.read(checkpoint);
                assertEquals(1, saved.revision());
                byte[] published = Files.readAllBytes(checkpoint);

                // Both worlds spend the same 97 items; an invalid negative merge
                // must discard the worker without replacing the last good pair.
                Team.sharded.core().items.set(mindustry.content.Items.copper, 0);
                var conflicting = control.freeze();
                var before = control.inventory(conflicting, Team.sharded.id, names);
                counts = before.counts(); counts[copper] = 0;
                control.replaceInventory(conflicting, before, counts);
                control.resume(conflicting);
                assertThrows(IOException.class, () -> bridge.checkpoint(checkpoint, Map.of()));
                assertTrue(bridge.failed());
                assertArrayEquals(published, Files.readAllBytes(checkpoint));
                assertThrows(IOException.class, control::status);

                mindustry.io.SaveIO.load(new java.util.zip.InflaterInputStream(new ByteArrayInputStream(saved.surface())), world.context);
                assertFalse(state.rules.caveInterior);
                assertEquals(97, Team.sharded.core().items.get(mindustry.content.Items.copper));
                mindustry.io.SaveIO.load(new java.util.zip.InflaterInputStream(new ByteArrayInputStream(saved.cave())), world.context);
                assertTrue(state.rules.caveInterior);
                assertEquals(97, Team.sharded.core().items.get(mindustry.content.Items.copper));
            }
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Cave inventory bridge test failed. Child log: " + childLog, failure);
        }finally{
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void failedPairWriteRestoresSurfaceInventoryAndDiscardsChild() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("write-failure-child.log");
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            Team.sharded.core().items.clear();
            Team.sharded.core().items.set(mindustry.content.Items.copper, 100);
            CaveWorldTransfer.createCave(1234);
            Path input = directory.resolve("write-failure-cave.msav");
            Files.write(input, CaveSaveStore.instance.captureWorld());
            CaveWorldTransfer.travel();
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var tcp = new ServerSocket(0, 1, localhost)){
                port = tcp.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                input.toString(), directory.resolve("write-failure-data").toString(), String.valueOf(port));
            String[] names = new String[content.items().size];
            for(var item : content.items()) names[item.id] = item.name;
            try(var control = CaveNetworkClient.launch(command, log, input, port, 30000);
                var bridge = new CaveLiveInventoryBridge(control, Team.sharded::core, Team.sharded.id, 0)){
                Team.sharded.core().items.set(mindustry.content.Items.copper, 95);
                var barrier = control.freeze();
                var cave = control.inventory(barrier, Team.sharded.id, names);
                int[] counts = cave.counts(); counts[mindustry.content.Items.copper.id] = 105;
                control.replaceInventory(barrier, cave, counts);
                control.resume(barrier);
                Path target = directory.resolve("nonempty-target");
                Files.createDirectory(target);
                Files.writeString(target.resolve("keep"), "unchanged");
                assertThrows(IOException.class, () -> bridge.checkpoint(target, Map.of()));
                assertTrue(bridge.failed());
                assertEquals(95, Team.sharded.core().items.get(mindustry.content.Items.copper),
                    "An unpublished merge must roll back the surface core");
                assertEquals("unchanged", Files.readString(target.resolve("keep")));
                assertThrows(IOException.class, control::status);
            }
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Cave checkpoint failure test failed. Child log: " + childLog, failure);
        }finally{
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void serializedCaveTicksPublishRealProductionAndRespectSharedCapacity() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("serial-child.log");
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            Team.sharded.core().items.clear();
            Team.sharded.core().items.set(mindustry.content.Items.copper, 100);
            CaveWorldTransfer.createCave(24680);
            int x = Team.sharded.core().tile.x, y = Team.sharded.core().tile.y;
            world.tile(x + 2, y).setBlock(Blocks.itemSource, Team.sharded);
            var source = (mindustry.world.blocks.sandbox.ItemSource.ItemSourceBuild)world.tile(x + 2, y).build;
            source.outputItem = mindustry.content.Items.copper;
            CaveWorldTransfer.travel();
            // The headless local test harness otherwise installs the legacy
            // approximation; the serial prototype must own cave production.
            mindustry.game.caves.CaveBackground.instance.setPlan(null);
            byte[] cave = CaveSaveStore.instance.archive().inactiveWorld();
            Path input = directory.resolve("serial-cave.msav");
            Files.write(input, cave);
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var tcp = new ServerSocket(0, 1, localhost)){
                port = tcp.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                input.toString(), directory.resolve("serial-data").toString(), String.valueOf(port), "--frozen");
            byte[] savedCave;
            try(var control = CaveNetworkClient.launch(command, log, input, port, 30000)){
                assertTrue(control.initiallyFrozen());
                double initialTick = control.status().tick();
                Thread.sleep(150);
                assertEquals(initialTick, control.status().tick(), "Child must not advance before its first coordinated step");
                try(var bridge = new CaveSerialNetworkBridge(control, Team.sharded::core, Team.sharded.id)){
                    Team.sharded.core().items.set(mindustry.content.Items.copper, 90);
                    bridge.step(8);
                    int produced = Team.sharded.core().items.get(mindustry.content.Items.copper);
                    assertTrue(produced > 90, "Actual cave item source must produce into the shared surface inventory");
                    assertEquals(initialTick + 8, control.status().tick(), 0.0001);
                    Thread.sleep(100);
                    assertEquals(initialTick + 8, control.status().tick(), 0.0001, "Cave remains frozen between steps");
                    Team.sharded.core().storageCapacity = 100;
                    Team.sharded.core().items.set(mindustry.content.Items.copper, 98);
                    bridge.step(8);
                    assertEquals(100, Team.sharded.core().items.get(mindustry.content.Items.copper),
                        "Cave production must obey the smaller shared surface capacity");
                    assertFalse(bridge.failed());
                    savedCave = CaveSaveStore.instance.archive().inactiveWorld();
                }
            }
            mindustry.io.SaveIO.load(new java.util.zip.InflaterInputStream(new ByteArrayInputStream(savedCave)), world.context);
            assertTrue(state.rules.caveInterior);
            assertEquals(100, Team.sharded.core().items.get(mindustry.content.Items.copper));
            assertTrue(Team.sharded.core().storageCapacity > 100, "Snapshot retains the cave's original capacity");
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Serialized cave simulation test failed. Child log: " + childLog, failure);
        }finally{
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void serializedCaveAcceptsPlayersWithoutReplacingSurfaceWorld() throws Exception{
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("serial-players.log");
        Client first = null, second = null;
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            world.tile(5, 5).setBlock(Blocks.copperWall, Team.sharded);
            Team.sharded.core().items.clear();
            Team.sharded.core().items.set(mindustry.content.Items.copper, 100);
            mindustry.game.caves.CaveBackground.instance.setPlan(null);
            Path input = directory.resolve("serial-players.msav");
            Files.write(input, CaveSaveStore.instance.captureWorld());
            InetAddress localhost = InetAddress.getByName("127.0.0.1");
            int port;
            try(var tcp = new ServerSocket(0, 1, localhost)){
                port = tcp.getLocalPort();
                try(var udp = new DatagramSocket(new InetSocketAddress(localhost, port))){ assertEquals(port, udp.getLocalPort()); }
            }
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                input.toString(), directory.resolve("serial-players-data").toString(), String.valueOf(port),
                "--generate", "36912", String.valueOf(Team.sharded.id), "--frozen");
            try(var control = CaveNetworkClient.launch(command, log, input, port, 30000)){
                byte[] cave = control.generatedInitialSnapshot();
                assertNotNull(cave);
                assertFalse(state.rules.caveInterior);
                assertSame(Blocks.copperWall, world.tile(5, 5).block());
                CaveSaveStore.instance.setArchive(new mindustry.game.caves.CaveArchive(false, 36912, cave));
                try(var bridge = new CaveSerialNetworkBridge(control, Team.sharded::core, Team.sharded.id)){
                    String token1 = control.issue(new CaveAdmissionTickets.Identity("serial-one", "session-one", Team.sharded.id, "One", "en", 0xffffffff, false), 30000);
                    String token2 = control.issue(new CaveAdmissionTickets.Identity("serial-two", "session-two", Team.sharded.id, "Two", "en", 0xffffffff, false), 30000);
                    var ready1 = new CountDownLatch(1);
                    var ready2 = new CountDownLatch(1);
                    first = connect(port, token1, "One", ready1, null);
                    second = connect(port, token2, "Two", ready2, null);
                    for(int i = 0; i < 40 && (ready1.getCount() != 0 || ready2.getCount() != 0); i++){
                        Thread.sleep(50);
                        bridge.step(1);
                    }
                    assertEquals(0, ready1.getCount(), "First cave client must receive its world");
                    assertEquals(0, ready2.getCount(), "Second cave client must receive its world");
                    first.sendTCP(new ConnectConfirmCallPacket());
                    second.sendTCP(new ConnectConfirmCallPacket());
                    for(int i = 0; i < 40 && control.status().players() != 2; i++){
                        Thread.sleep(50);
                        bridge.step(1);
                    }
                    assertEquals(2, control.status().players());
                    assertFalse(state.rules.caveInterior);
                    assertSame(Blocks.copperWall, world.tile(5, 5).block());
                    // A real connected cave player withdraws from the cave core.
                    // The client packet contains only the destination tile position;
                    // it is resolved against the child's cave world, not the surface.
                    var caveCoreReference = Blocks.copperWall.newBuilding();
                    caveCoreReference.tile = new mindustry.world.Tile(64, 64);
                    var request = new mindustry.gen.RequestItemCallPacket();
                    request.build = caveCoreReference;
                    request.item = mindustry.content.Items.copper;
                    request.amount = 5;
                    first.sendTCP(request);
                    for(int i = 0; i < 40 && Team.sharded.core().items.get(mindustry.content.Items.copper) == 100; i++){
                        Thread.sleep(50);
                        bridge.step(1);
                    }
                    assertEquals(95, Team.sharded.core().items.get(mindustry.content.Items.copper),
                        "A cave player's real withdrawal must reach the surface inventory exactly once");
                    first.stop();
                    for(int i = 0; i < 40 && control.status().players() != 1; i++){
                        Thread.sleep(50);
                        bridge.step(1);
                    }
                    assertEquals(1, control.status().players(), "The other cave player remains connected");
                    assertFalse(state.rules.caveInterior);
                    assertSame(Blocks.copperWall, world.tile(5, 5).block());
                }
            }
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Serialized cave player test failed. Child log: " + childLog, failure);
        }finally{
            if(first != null) first.stop();
            if(second != null) second.stop();
            Core.settings.put("experimental-caves", previous);
        }
    }

    @Test void realSurfaceProviderForwardsWorldStreamToOneCaveClient() throws Exception{
        var oldNet = net;
        var oldApp = Core.app;
        boolean previous = Core.settings.getBool("experimental-caves", false);
        Path log = directory.resolve("routed-child.log");
        Client client = null;
        CaveRelayRoute route = null;
        ArcNetProvider provider = null;
        try{
            logic.reset();
            world.loadMap(ApplicationTests.testMap);
            state.set(State.playing);
            state.rules.caves = true;
            Core.settings.put("experimental-caves", true);
            world.tile(5, 5).setBlock(Blocks.copperWall, Team.sharded);
            CaveWorldTransfer.createCave(79123);
            Path snapshot = directory.resolve("routed-cave.msav");
            Files.write(snapshot, CaveSaveStore.instance.captureWorld());
            CaveWorldTransfer.travel();
            CaveSaveStore.instance.clear();
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            int childPort = freePort(loopback), surfacePort = freePort(loopback);
            while(surfacePort == childPort) surfacePort = freePort(loopback);
            String classpath = System.getProperty("cave.worker.test.classpath");
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var command = List.of(java, "-cp", classpath, "mindustry.server.CaveNetworkService",
                snapshot.toString(), directory.resolve("routed-data").toString(), String.valueOf(childPort));
            try(var control = CaveNetworkClient.launch(command, log, snapshot, childPort, 30000)){
                provider = new ArcNetProvider(true, true);
                Core.app = new arc.mock.MockApplication();
                net = new Net(provider);
                var connected = new LinkedBlockingQueue<ArcNetProvider.ArcConnection>();
                net.handleServer(mindustry.net.Packets.Connect.class, (con, packet) -> {
                    con.hasConnected = true;
                    con.player = mindustry.gen.Player.create(); // detached test source, not a real handoff
                    connected.add((ArcNetProvider.ArcConnection)con);
                });
                net.host(surfacePort);
                var events = new LinkedBlockingQueue<String>();
                client = new Client(16384, 25000, new ArcNetProvider.PacketSerializer(false));
                client.addListener(new NetListener(){
                    @Override public void received(Connection con, Object object){
                        if(object instanceof mindustry.gen.ClientPacketReliableCallPacket packet){
                            packet.handled();
                            if(CaveRelayRoute.worldReadyPacket.equals(packet.type)) events.add("nonce:" + packet.contents);
                        }
                        if(object instanceof mindustry.gen.WorldDataBeginCallPacket) events.add("reset");
                        if(object instanceof StreamBegin begin && begin.type == Net.packetIdWorldStream) events.add("world");
                    }
                });
                client.start(); client.connect(10000, "127.0.0.1", surfacePort, surfacePort);
                var surface = connected.poll(10, TimeUnit.SECONDS);
                assertNotNull(surface);
                String token = control.issue(new CaveAdmissionTickets.Identity("routed-player", "routed-session", Team.sharded.id,
                    "Routed Player", "en", 0xffffffff, false), 30000);
                var source = new ConnectPacket();
                source.uuid = Base64.getEncoder().encodeToString(new byte[8]);
                source.usid = "authenticated-surface-session";
                source.name = "Routed Player";
                source.locale = "en";
                source.versionType = Version.type;
                source.mods = new Seq<>();
                assertThrows(IOException.class, () -> CaveRelayRoute.prepare(surface, childPort, 10000, "A".repeat(43), source));
                assertTrue(surface.isConnected(), "Rejected admission must leave the source connection intact");
                assertNull(events.poll(250, TimeUnit.MILLISECONDS), "Rejected admission must not reset the source client");
                route = CaveRelayRoute.prepare(surface, childPort, 10000, token, source);
                route.activate();
                String marker = events.poll(20, TimeUnit.SECONDS);
                assertNotNull(marker);
                assertTrue(marker.startsWith("nonce:"));
                String nonce = marker.substring("nonce:".length());
                assertEquals("reset", events.poll(20, TimeUnit.SECONDS));
                assertEquals("world", events.poll(20, TimeUnit.SECONDS));
                assertTrue(client.sendUDP(new ConnectConfirmCallPacket()) > 0);
                Thread.sleep(250);
                assertEquals(0, control.status().players(), "UDP cannot confirm a new cave world");
                client.sendTCP(new ConnectConfirmCallPacket());
                var echo = new mindustry.gen.ServerPacketReliableCallPacket();
                echo.type = CaveRelayRoute.worldReadyPacket;
                echo.contents = "not-the-route-nonce";
                client.sendTCP(echo);
                Thread.sleep(250);
                assertEquals(0, control.status().players(), "A stale confirmation or wrong nonce must not admit the player");
                echo.contents = nonce;
                client.sendTCP(echo);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while(control.status().players() != 1 && System.nanoTime() < deadline) Thread.sleep(50);
                assertEquals(1, control.status().players());
                assertFalse(state.rules.caveInterior);
                assertSame(Blocks.copperWall, world.tile(5, 5).block());
            }
        }catch(Throwable failure){
            String childLog = Files.exists(log) ? Files.readString(log) : "child did not start";
            throw new IllegalStateException("Real provider cave route failed. Child log: " + childLog, failure);
        }finally{
            if(route != null) route.close();
            if(client != null){ client.stop(); client.dispose(); }
            if(provider != null){
                var serverField = ArcNetProvider.class.getDeclaredField("server"); serverField.setAccessible(true);
                var threadField = ArcNetProvider.class.getDeclaredField("serverThread"); threadField.setAccessible(true);
                var server = (Server)serverField.get(provider);
                var thread = (Thread)threadField.get(provider);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                do{ server.stop(); if(thread != null) thread.join(100); }
                while(thread != null && thread.isAlive() && System.nanoTime() < deadline);
                if(thread != null) assertFalse(thread.isAlive());
                server.dispose();
            }
            net = oldNet;
            Core.app = oldApp;
            Core.settings.put("experimental-caves", previous);
        }
    }

    private static int freePort(InetAddress loopback) throws IOException{
        try(var tcp = new ServerSocket(0, 1, loopback)){
            int port = tcp.getLocalPort();
            try(var udp = new DatagramSocket(new InetSocketAddress(loopback, port))){ return port; }
        }
    }

    private record Rejection(CountDownLatch disconnected, AtomicBoolean worldReceived){}

    /** Test-only external listener: not wired to the real surface server. */
    private static final class RelayHarness implements AutoCloseable{
        final Server listener = new Server(45000, 25000, new ArcNetProvider.PacketSerializer(true, true, true));
        final Client external = new Client(16384, 25000, new ArcNetProvider.PacketSerializer(false));
        final AtomicReference<CaveRelayLink> route = new AtomicReference<>();
        final AtomicBoolean stopped = new AtomicBoolean();
        CaveRelayLink link;
        Thread serverThread;

        static RelayHarness start(int childPort, String token, CountDownLatch worldReady, CountDownLatch closed) throws Exception{
            var harness = new RelayHarness();
            try{
                InetAddress address = InetAddress.getByName("127.0.0.1");
                int port;
                try(var tcp = new ServerSocket(0, 1, address)){
                    port = tcp.getLocalPort();
                    try(var udp = new DatagramSocket(new InetSocketAddress(address, port))){ assertEquals(port, udp.getLocalPort()); }
                }
                var connected = new CountDownLatch(1);
                var connection = new AtomicReference<Connection>();
                harness.listener.addListener(new NetListener(){
                    @Override public void connected(Connection con){ connection.set(con); connected.countDown(); }
                    @Override public void received(Connection con, Object object){
                        CaveRelayLink link = harness.route.get();
                        if(object instanceof ArcNetProvider.PacketSerializer.WirePacket wire && link != null){
                            try{ link.send(wire); }catch(IOException failure){ con.close(DcReason.error); }
                        }
                    }
                });
                harness.external.addListener(new NetListener(){
                    @Override public void received(Connection con, Object object){
                        if(object instanceof StreamBegin begin && begin.type == Net.packetIdWorldStream) worldReady.countDown();
                    }
                });
                var endpoint = new InetSocketAddress(address, port);
                harness.listener.bind(endpoint, endpoint);
                harness.serverThread = new Thread(harness.listener::run, "Test surface relay");
                harness.serverThread.setDaemon(true);
                harness.serverThread.start();
                harness.external.start();
                harness.external.connect(10000, "127.0.0.1", port, port);
                assertTrue(connected.await(10, TimeUnit.SECONDS));
                var packet = new ConnectPacket();
                packet.name = "Untrusted Name";
                packet.locale = "en";
                packet.versionType = Version.type;
                packet.mods = new Seq<>();
                packet.usid = "original session is not a cave ticket";
                packet.uuid = Base64.getEncoder().encodeToString(new byte[8]);
                harness.link = CaveRelayLink.open(childPort, 10000, token, packet, wire -> {
                    int sent = wire.reliable() ? connection.get().sendTCP(wire) : connection.get().sendUDP(wire);
                    if(sent <= 0) throw new IllegalStateException("External connection closed");
                }, closed::countDown);
                harness.route.set(harness.link);
                assertEquals("original session is not a cave ticket", packet.usid, "Do not mutate the source handshake");
                return harness;
            }catch(Throwable failure){
                harness.close();
                throw failure;
            }
        }

        @Override public void close(){
            if(!stopped.compareAndSet(false, true)) return;
            if(link != null) link.close();
            external.stop();
            listener.stop();
            try{
                if(serverThread != null) serverThread.join(5000);
                external.dispose();
                listener.dispose();
            }catch(Exception failure){ throw new IllegalStateException(failure); }
        }
    }

    private static ArcNetProvider.PacketSerializer.WirePacket captureClientFrame(mindustry.net.Packet packet){
        var client = new ArcNetProvider.PacketSerializer(false);
        var server = new ArcNetProvider.PacketSerializer(true, true);
        ByteBuffer buffer = ByteBuffer.allocate(32772);
        client.write(buffer, packet);
        buffer.flip();
        return (ArcNetProvider.PacketSerializer.WirePacket)server.read(buffer);
    }

    private static Client connect(int port, String token, String name, CountDownLatch worldReady, Rejection rejection) throws Exception{
        var client = new Client(16384, 25000, new ArcNetProvider.PacketSerializer(false));
        client.addListener(new NetListener(){
            @Override public void received(Connection con, Object object){
                if(object instanceof StreamBegin begin && begin.type == Net.packetIdWorldStream){
                    if(worldReady != null) worldReady.countDown();
                    if(rejection != null) rejection.worldReceived().set(true);
                }
            }
            @Override public void disconnected(Connection con, DcReason reason){
                if(rejection != null) rejection.disconnected().countDown();
            }
        });
        client.start();
        try{
            client.connect(10000, "127.0.0.1", port, port);
            var packet = new ConnectPacket();
            packet.name = name;
            packet.locale = "en";
            packet.versionType = Version.type;
            packet.mods = new Seq<>();
            packet.usid = token;
            packet.uuid = Base64.getEncoder().encodeToString(new byte[8]);
            client.sendTCP(packet);
            return client;
        }catch(Exception failure){
            client.stop();
            throw failure;
        }
    }

    private static double tick(DataOutputStream out, DataInputStream in, ExecutorService reads) throws Exception{
        out.writeByte(CaveNetworkService.status); out.flush();
        assertEquals(CaveNetworkService.status, read(reads, in::readUnsignedByte));
        double tick = read(reads, in::readDouble);
        read(reads, in::readInt); // connected player count
        assertEquals(0, read(reads, in::readInt), "Cave must not create weather");
        assertTrue(read(reads, in::readBoolean), "Cave worker must expose cave content");
        return tick;
    }

    private static int players(DataOutputStream out, DataInputStream in, ExecutorService reads) throws Exception{
        out.writeByte(CaveNetworkService.status); out.flush();
        assertEquals(CaveNetworkService.status, read(reads, in::readUnsignedByte));
        read(reads, in::readDouble);
        int players = read(reads, in::readInt);
        assertEquals(0, read(reads, in::readInt), "Cave must not create weather");
        assertTrue(read(reads, in::readBoolean), "Cave worker must expose cave content");
        return players;
    }

    private record Frozen(long token, byte[] snapshot){}

    private static Frozen freeze(DataOutputStream out, DataInputStream in, ExecutorService reads) throws Exception{
        out.writeByte(CaveNetworkService.freeze); out.flush();
        assertEquals(CaveNetworkService.freeze, read(reads, in::readUnsignedByte));
        long token = read(reads, in::readLong);
        assertTrue(token > 0);
        return new Frozen(token, readSnapshot(in, reads));
    }

    private static void resume(DataOutputStream out, DataInputStream in, ExecutorService reads, long token) throws Exception{
        out.writeByte(CaveNetworkService.resume); out.writeLong(token); out.flush();
        assertEquals(CaveNetworkService.resume, read(reads, in::readUnsignedByte));
        assertEquals(token, read(reads, in::readLong));
    }

    private static byte[] snapshot(DataOutputStream out, DataInputStream in, ExecutorService reads) throws Exception{
        out.writeByte(CaveNetworkService.snapshot); out.flush();
        assertEquals(CaveNetworkService.snapshot, read(reads, in::readUnsignedByte));
        return readSnapshot(in, reads);
    }

    private static byte[] readSnapshot(DataInputStream in, ExecutorService reads) throws Exception{
        int length = read(reads, in::readInt);
        assertTrue(length > 0 && length <= mindustry.game.caves.CaveArchive.maxSnapshotBytes);
        byte[] digest = new byte[32], data = new byte[length];
        read(reads, () -> { in.readFully(digest); in.readFully(data); return null; });
        assertArrayEquals(digest, mindustry.game.caves.CaveSimulationExchange.digest(data));
        return data;
    }

    private static String issue(DataOutputStream out, DataInputStream in, ExecutorService reads, String player, String usid) throws Exception{
        out.writeByte(CaveNetworkService.issue); out.writeUTF(player); out.writeUTF(usid);
        out.writeInt(Team.sharded.id); out.writeUTF(player); out.writeUTF("en");
        out.writeInt(0xff00ffff); out.writeBoolean(false); out.writeLong(30000); out.flush();
        assertEquals(CaveNetworkService.issue, read(reads, in::readUnsignedByte));
        return read(reads, in::readUTF);
    }

    private static <T> T read(ExecutorService executor, Callable<T> operation) throws Exception{
        return executor.submit(operation).get(30, TimeUnit.SECONDS);
    }
}
