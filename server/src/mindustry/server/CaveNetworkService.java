package mindustry.server;

import arc.ApplicationListener;
import arc.Core;
import mindustry.content.CaveContent;
import mindustry.core.GameState.State;
import mindustry.game.Team;
import mindustry.game.caves.CaveAdmissionTickets;
import mindustry.game.caves.CaveArchive;
import mindustry.game.caves.CaveNetworkProtocol;
import mindustry.game.caves.CaveSaveStore;
import mindustry.game.caves.CaveSimulationExchange;
import mindustry.net.ArcNetProvider;
import mindustry.net.Net;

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
    private static final long requestTimeout = 10;

    private CaveNetworkService(){}

    public static void main(String[] args){
        DataOutputStream output = new DataOutputStream(new BufferedOutputStream(System.out));
        System.setOut(System.err);
        if(args.length != 3){
            System.err.println("Usage: CaveNetworkService input.msav isolated-data-directory loopback-port");
            System.exit(2);
        }
        try{
            Path input = Path.of(args[0]).toAbsolutePath().normalize();
            Path data = Path.of(args[1]).toAbsolutePath().normalize();
            int port = Integer.parseInt(args[2]);
            if(!Files.isRegularFile(input) || Files.size(input) < 1 || Files.size(input) > CaveArchive.maxSnapshotBytes || port < 1 || port > 65535){
                throw new IllegalArgumentException("Invalid cave snapshot or port");
            }
            byte[] expectedHash = CaveSimulationExchange.digest(input);
            var tickets = new CaveAdmissionTickets();
            new CaveBarrierApplication(new ApplicationListener(){
                @Override public void init(){
                    try{
                        CaveSimulationWorker.initializeWorld(input, data, new Net(new ArcNetProvider(true)));
                        // Snapshot must not change between identity verification and load.
                        if(!java.util.Arrays.equals(expectedHash, CaveSimulationExchange.digest(input))){
                            throw new IOException("Cave snapshot changed during startup");
                        }
                        netServer.requireCaveAdmission(tickets);
                        state.set(State.playing);
                        net.host(port);
                        output.writeInt(magic);
                        output.writeInt(version);
                        output.writeInt(port);
                        output.write(expectedHash);
                        output.flush();
                        Thread reader = new Thread(() -> serve(new DataInputStream(new BufferedInputStream(System.in)), output, tickets), "Cave server control");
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

    private static void serve(DataInputStream in, DataOutputStream out, CaveAdmissionTickets tickets){
        long nextBarrier = 1, activeBarrier = 0;
        try{
            while(true){
                int command = in.read();
                if(command < 0) break; // parent disappeared; never leave an orphan server
                if(command == quit){
                    out.writeByte(quit); out.flush();
                    break;
                }else if(command == status){
                    double[] snapshot = onMain(() -> new double[]{state.tick, mindustry.gen.Groups.player.size(), mindustry.gen.Groups.weather.size()});
                    out.writeByte(status); out.writeDouble(snapshot[0]);
                    out.writeInt((int)snapshot[1]); out.writeInt((int)snapshot[2]); out.flush();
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
                    byte[] data = onMain(() -> {
                        ((CaveBarrierApplication)Core.app).freeze();
                        asyncCore.awaitWorldTasks();
                        return CaveSaveStore.instance.captureWorld();
                    });
                    activeBarrier = barrier;
                    out.writeByte(freeze); out.writeLong(barrier); out.writeInt(data.length);
                    out.write(CaveSimulationExchange.digest(data)); out.write(data); out.flush();
                }else if(command == resume){
                    long barrier = in.readLong();
                    if(activeBarrier == 0 || barrier != activeBarrier) throw new IOException("Invalid cave barrier token");
                    onMain(() -> { ((CaveBarrierApplication)Core.app).resume(); return null; });
                    activeBarrier = 0;
                    out.writeByte(resume); out.writeLong(barrier); out.flush();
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

    private static <T> T onMain(Supplier<T> action) throws Exception{
        var result = new CompletableFuture<T>();
        ((CaveBarrierApplication)Core.app).postControl(() -> {
            try{ result.complete(action.get()); }
            catch(Throwable failure){ result.completeExceptionally(failure); }
        });
        return result.get(requestTimeout, TimeUnit.SECONDS);
    }
}
