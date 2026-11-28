package mindustry.game.caves;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Short-lived, single-use bearer tickets for a future isolated cave server.
 *
 * NetServer can optionally enforce these tickets on an isolated loopback cave
 * listener. The experimental IPC can issue them, but gameplay and routing are not
 * integrated. A trusted parent must issue a ticket only after authenticating the original connection,
 * transfer it to the child over a protected channel, and revoke it on disconnect.
 * TLS or an equivalent protected route is still required if a ticket can traverse
 * a network visible to other machines. Loopback alone is not authentication.
 * Tickets are intentionally not persisted: a restarted child must fail closed.
 */
public final class CaveAdmissionTickets implements AutoCloseable{
    private static final int tokenBytes = 32, maxTickets = 1024;
    private static final long maxLifetimeNanos = 120_000_000_000L;
    private final SecureRandom random = new SecureRandom();
    private final LongSupplier clock;
    private final Map<String, Entry> pending = new HashMap<>();
    private boolean closed;

    /** Restored identity is provided only by a successful authenticated handoff. */
    public record Identity(String playerId, String usid, int team, String name, String locale, int color, boolean mobile){
        public Identity{
            if(!valid(playerId) || !valid(usid) || team < 0 || team > 255 || !valid(name) || !valid(locale)){
                throw new IllegalArgumentException("Invalid cave admission identity");
            }
        }
        @Override public String toString(){ return "Identity[redacted]"; }
    }

    private static final class Entry{
        final Identity identity;
        final long issued, lifetime;
        Entry(Identity identity, long issued, long lifetime){
            this.identity = identity;
            this.issued = issued;
            this.lifetime = lifetime;
        }
        boolean expired(long now){ return now - issued >= lifetime; }
    }

    public CaveAdmissionTickets(){ this(System::nanoTime); }

    /** Monotonic clock injection supports deterministic expiry tests. */
    public CaveAdmissionTickets(LongSupplier clock){
        if(clock == null) throw new IllegalArgumentException("Missing monotonic clock");
        this.clock = clock;
    }

    /**
     * Issue a secret once for an already authenticated player. The caller must
     * keep the returned value private and never log it. An existing player may
     * have at most one pending ticket: issuing another revokes the previous one.
     */
    public synchronized String issue(Identity identity, long lifetimeMillis){
        if(closed) throw new IllegalStateException("Admission service is closed");
        if(identity == null || lifetimeMillis < 1 || lifetimeMillis > 120_000){
            throw new IllegalArgumentException("Invalid admission identity or lifetime");
        }
        long now = clock.getAsLong(), lifetime = lifetimeMillis * 1_000_000L;
        if(lifetime > maxLifetimeNanos) throw new IllegalArgumentException("Ticket lifetime too long");
        removeExpired(now);
        // Replacing this player's ticket must not evict another player's ticket.
        revoke(identity.playerId());
        if(pending.size() >= maxTickets) throw new IllegalStateException("Too many pending cave admissions");
        byte[] bytes = new byte[tokenBytes];
        String encoded, key;
        do{
            random.nextBytes(bytes);
            encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            key = key(bytes);
        }while(pending.containsKey(key));
        pending.put(key, new Entry(identity, now, lifetime));
        return encoded;
    }

    /** Redeem at most once; malformed, expired, revoked and replayed values fail. */
    public synchronized Identity redeem(String ticket){
        if(closed || ticket == null || ticket.length() != 43) return null;
        byte[] bytes;
        try{
            bytes = Base64.getUrlDecoder().decode(ticket);
        }catch(IllegalArgumentException malformed){
            return null;
        }
        // Only canonical encoding is accepted; aliases must not redeem a token.
        if(bytes.length != tokenBytes || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(ticket)) return null;
        Entry entry = pending.remove(key(bytes));
        return entry == null || entry.expired(clock.getAsLong()) ? null : entry.identity;
    }

    /** Invalidate tickets as soon as the original player disconnects. */
    public synchronized void revoke(String playerId){
        if(!valid(playerId)) throw new IllegalArgumentException("Invalid player identity");
        pending.values().removeIf(entry -> entry.identity.playerId().equals(playerId));
    }

    /** Forget all tickets on child failure, server shutdown or map transition. */
    @Override public synchronized void close(){
        pending.clear();
        closed = true;
    }

    private void removeExpired(long now){
        Iterator<Entry> entries = pending.values().iterator();
        while(entries.hasNext()) if(entries.next().expired(now)) entries.remove();
    }

    private static boolean valid(String value){ return value != null && !value.isEmpty() && value.length() <= 128; }
    private static String key(byte[] token){
        try{
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token);
            return Base64.getEncoder().encodeToString(digest);
        }catch(NoSuchAlgorithmException impossible){
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
