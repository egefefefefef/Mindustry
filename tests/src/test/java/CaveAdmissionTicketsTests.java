import mindustry.game.caves.CaveAdmissionTickets;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Ticket-store tests only; no server, client, IPC, or multiplayer gameplay. */
class CaveAdmissionTicketsTests{
    private static CaveAdmissionTickets.Identity identity(String id, String usid, int team){
        return new CaveAdmissionTickets.Identity(id, usid, team, "Player", "en", 0x123456ff, false);
    }

    @Test void oneUseExpiryReplacementAndDisconnectAreFailClosed(){
        var now = new AtomicLong();
        try(var tickets = new CaveAdmissionTickets(now::get)){
            var first = tickets.issue(identity("alice", "session-a", 1), 1000);
            assertEquals(43, first.length());
            var identity = tickets.redeem(first);
            assertNotNull(identity);
            assertEquals("alice", identity.playerId());
            assertEquals("session-a", identity.usid());
            assertEquals(1, identity.team());
            assertEquals("Player", identity.name());
            assertEquals("en", identity.locale());
            assertEquals(0x123456ff, identity.color());
            assertFalse(identity.mobile());
            assertFalse(identity.toString().contains("session-a"));
            assertNull(tickets.redeem(first), "A consumed token cannot be replayed");

            var previous = tickets.issue(identity("alice", "session-a", 1), 1000);
            var current = tickets.issue(identity("alice", "session-a", 1), 1000);
            assertNull(tickets.redeem(previous), "Reissuing invalidates old handoffs");
            var other = tickets.issue(identity("bob", "session-b", 2), 1000);
            tickets.revoke("alice");
            assertNull(tickets.redeem(current));
            assertNotNull(tickets.redeem(other), "Other players are independent");

            var expired = tickets.issue(identity("alice", "session-a", 1), 50);
            now.addAndGet(50_000_000);
            assertNull(tickets.redeem(expired));
            assertNull(tickets.redeem(expired));
            assertNull(tickets.redeem(null));
            assertNull(tickets.redeem("malformed"));
        }
    }

    @Test void fullQueueDoesNotEvictAnUnrelatedPlayerAndExpiryReleasesCapacity(){
        var now = new AtomicLong();
        try(var tickets = new CaveAdmissionTickets(now::get)){
            String first = null;
            for(int i = 0; i < 1024; i++){
                String token = tickets.issue(identity("player-" + i, "session", 1), 1);
                if(i == 0) first = token;
            }
            assertThrows(IllegalStateException.class, () -> tickets.issue(identity("new", "session", 1), 1));
            assertNotNull(tickets.redeem(first));
            String fresh = tickets.issue(identity("new", "session", 1), 1);
            now.set(1_000_000);
            assertNull(tickets.redeem(fresh));
            assertNotNull(tickets.issue(identity("new", "session", 1), 1));
        }
    }

    @Test void invalidInputAndShutdownNeverAdmitPlayers(){
        var tickets = new CaveAdmissionTickets();
        assertThrows(IllegalArgumentException.class, () -> new CaveAdmissionTickets.Identity("a", "s", 1, "", "en", 0, false));
        assertThrows(IllegalArgumentException.class, () -> new CaveAdmissionTickets.Identity("a", "s", 1, "name", "", 0, false));
        assertThrows(IllegalArgumentException.class, () -> tickets.issue(identity("", "s", 1), 1));
        assertThrows(IllegalArgumentException.class, () -> tickets.issue(identity("a", "s", -1), 1));
        assertThrows(IllegalArgumentException.class, () -> tickets.issue(identity("a", "s", 256), 1));
        assertThrows(IllegalArgumentException.class, () -> tickets.issue(identity("a", "s", 1), 0));
        assertThrows(IllegalArgumentException.class, () -> tickets.issue(identity("a", "s", 1), 120001));
        String token = tickets.issue(identity("a", "s", 1), 500);
        assertNull(tickets.redeem(token.substring(0, 42) + "!"));
        tickets.close();
        assertNull(tickets.redeem(token));
        assertThrows(IllegalStateException.class, () -> tickets.issue(identity("a", "s", 1), 500));
    }

    @Test void competingRedeemsCannotDuplicatePlayer() throws Exception{
        try(var tickets = new CaveAdmissionTickets()){
            String token = tickets.issue(identity("alice", "session", 1), 5000);
            var pool = Executors.newFixedThreadPool(12);
            var start = new CountDownLatch(1);
            try{
                var futures = new java.util.ArrayList<Future<CaveAdmissionTickets.Identity>>();
                for(int i = 0; i < 12; i++) futures.add(pool.submit(() -> { start.await(); return tickets.redeem(token); }));
                start.countDown();
                int successes = 0;
                for(var future : futures) if(future.get(5, TimeUnit.SECONDS) != null) successes++;
                assertEquals(1, successes);
            }finally{
                pool.shutdownNow();
            }
        }
    }
}
