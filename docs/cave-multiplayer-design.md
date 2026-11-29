# Multiplayer caves: groundwork, not yet enabled

The requested mode allows different players to inhabit the surface and the cave
at the same time, both with a player-hosted server and a headless dedicated
server. **Player travel is not implemented yet.** The existing paired-save hosting
restriction and all local-only cave guards must remain in place until the whole
feature is safe. `CaveMultiplayer` now owns the surface-side orchestration
(child lifecycle, player registry, tickets) and the dedicated server exposes
`cave start/status/stop`, but no portal, relay route, player entity or save
uses it to move players yet.

## Constraints

- Mindustry uses one process-wide `Vars.world`, entity groups, logic, time and
  network state. The existing persistent worker has no multiplayer listener or
  player routing and its current synchronous snapshots cannot independently host
  connected players. Running a second world on another thread is unsafe.
- The existing cave archive is deliberately omitted from network snapshots;
  clients cannot independently restore the dormant world. The current transfer
  resets the whole active world and player, so it cannot transfer one player
  while others continue playing.
- Surface and cave cores need a single authoritative inventory per team. The
  local paired bridge handles only a stopped/checkpointed worker step for one
  team, and cannot merge a live remote player's operations or serve multiple
  teams. Save/reload and failure recovery must not duplicate or lose items.
- A graphical host is also a player, unlike a dedicated server. Transferring
  that local player must not stop the server or disconnect other clients.

## Orchestration (implemented, travel still disabled)

`CaveMultiplayer` is the surface-side manager shared by both host types. It
owns one `CavePlayerTransfers` registry (authenticated player UUID to
authoritative world, populated from `PlayerJoin`/`PlayerLeave` and cleaned on
world reset), launches and stops one isolated `CaveNetworkService` child with
`--generate <seed> <team> --frozen` from a read-only surface snapshot, and
issues/revokes single-use admission tickets through `CaveNetworkClient`. The
dedicated server exposes this as `cave start [seed]`, `cave status` and
`cave stop`; `start` requires a hosted custom game with `rules.caves`, no
paired save and a team core, and fails closed otherwise. The child starts
frozen and stays frozen: without the handoff transaction below, no player can
enter it, so starting it is preparation only, not playable caves.
`CaveMultiplayer.travelEnabled()` is always false and the portal, hosting and
content-visibility guards are unchanged. Unit tests cover the guards, the
registry and the stopped state; they do not launch a child process.

## Prototype

`CavePlayerTransfers` records one authoritative world per authenticated,
connected player. One opaque server-side ticket permits at most one pending
handoff; commit or abort consumes it, and disconnect invalidates it. Unrelated
players can transfer concurrently. Tests cover independent travel, replay,
abort, reconnect, foreign tickets, invalid requests and racing commit/abort.
This registry does not authenticate identities, move or freeze entities, persist
state, communicate with clients or guarantee crash recovery. It must not be used
as a security token or be mistaken for an atomic multi-process transaction.

The production Arc network provider now supports an **opt-in loopback-only**
listener (`new ArcNetProvider(true)`). It binds both TCP and UDP to 127.0.0.1
and disables LAN multicast discovery; normal servers retain their existing bind
and discovery. This is not yet used to launch a second world or route players.
Loopback is not authentication: another local process can still connect, so an
internal cave service must authenticate requests and reject unauthorized game
connections before this transport can be enabled. Tests check the actual bound
socket addresses and normal discovery configuration.

`CaveAdmissionTickets` provides a bounded, expiring, one-use bearer-ticket
store. `NetServer.requireCaveAdmission` now optionally enforces these tickets
before processing a connection, only on a headless cave world using a loopback
provider. It restores the issuer's identity and team, rejects replay, and keeps
ordinary servers unchanged. Handler-level tests exercise these rules; they do
not prove real network routing or crash-safe transfer. This gate is not enabled
in the game and **is not an authentication system by itself**: the real parent
must authenticate the original connection, privately provide a ticket to the
child, revoke on disconnect, and safely route the admitted connection. The
ticket contains the trusted ID, session, team, name, locale, color and mobile
flag; the cave server restores these fields rather than trusting the connecting
packet. Other mutable player state and permissions still need a secure handoff.
Restart invalidates all outstanding tickets. Bearer tokens require protection in transit. Do not enable
the private listener until the complete integration is tested.

`CaveNetworkService` is an isolated, disposable headless cave server for
integration work. It loads an unpaired cave snapshot, or can generate a new cave
from an unpaired cave-enabled surface snapshot inside the child process using
`--generate <seed> <team> --frozen`. Generation copies the team's core inventory
and returns the bounded, checksummed generated snapshot in the startup handshake;
the child cannot advance before a serialized bridge claims its initial barrier.
This avoids temporarily replacing the parent surface to create the cave. Only
unmodded custom worlds with a valid team core are supported. It advances the real
world in its own JVM, listens on loopback, enforces ticket admission, and accepts a small
control protocol over inherited process pipes. Its control channel stops the
child when the parent closes the pipe. The admission-gated cave server advertises
cave content in its world rules, and connected clients show the items and build
UI even when their local experimental preference is off. Clients do not generate
entrances. This visibility marker does not authorize travel or paired hosting;
normal multiplayer surface guards are unchanged. It is not launched by either gameplay
host, does not forward real players, does not synchronize inventory, and does
not write paired saves. Do not use its state as authoritative production data.
The ArcNet packet serializer can be bound to the direction of its actual endpoint,
so a future surface-side relay client can safely receive client-only packets even
while the parent JVM is hosting the surface. Its experimental opt-in wire-frame
mode retains generated packets without resolving their entity references in the
wrong world, verifies packet direction and envelope bounds, and leaves framework
messages local to each ArcNet connection. `CaveRelayLink` implements a bounded,
per-player loopback leg with a private handshake, fail-closed bounded queue and
idempotent close notification; it is not attached to gameplay. A fault-injection
test stalls its receiver and verifies that queue overflow closes the connection.
ArcNet does not report the original protocol to its receive listener. The opt-in
relay serializer now identifies the pinned ArcNet revision's distinct TCP/UDP
read buffers from registration messages, and supplies a transport flag with each
frame. The relay must forward using this flag; untracked frames cannot request it.
This depends on ArcNet internals and must be revalidated if that dependency changes.
It does not establish ordering across transports or a safe switch boundary. A
complete router still must manage authenticated handoffs, ordering, congestion,
and boundaries between old and new worlds.

`CaveNetworkClient` provides bounded parent-side pipe calls, checks the child's
snapshot hash, protocol and port, and discards the process on timeout or protocol
failure. It can also freeze the child at a game-thread boundary and capture a
checksum-verified snapshot while clients are connected. While frozen, logic and
posted application tasks are held in a bounded queue until the matching single-use
resume; overflow terminates the child. While frozen, IPC can read a cave team's
core inventory with item-name and revision checks, then compare-and-replace its
counts and capture the updated snapshot. Tests verify ticks stop, a disconnect
waits until resume, and updated counts survive loading a new child. These are not
a two-world transaction: the caller still has to freeze the surface, reconcile
inventory and player locations, handle failure and atomically persist both worlds.
An experimental bounded frozen-step command replaces one team's cave inventory,
executes queued game tasks and advances a few cave ticks while the parent is
expected to block its own game thread. It can help establish a serial schedule,
but deferred tasks, transfer handoffs, multi-team inventory, performance, and
crash recovery remain unsolved; its snapshots are not production saves.
The child snapshot by itself is not a paired save and must not be published as one.

`CaveSerialNetworkBridge` is another uninstalled single-team experiment. It
requires a child started frozen before its first tick, synchronizes the surface
core before each bounded cave step, and publishes the resulting inventory and
cave snapshot while the surface game thread is blocked. The child's temporary
shared capacity cannot exceed either core's capacity. Tests exercise a real
cave item source, a smaller surface capacity, and two network clients in the
stepped child alongside a separate surface world. This does not implement player
handoffs, recovery of deferred work, durable paired saves, multiple teams, or
acceptable frame-time guarantees; it must not be used to enable gameplay.

`CaveLiveInventoryBridge` is an uninstalled single-team experiment: it freezes
one child, checks core identities/revisions, merges both inventories relative to
an initial shared baseline, rejects negative or over-capacity results, and writes
an atomic paired checkpoint. A process test verifies both world snapshots and
fail-closed double-spend detection. **This merge does not prove that gameplay
operations across the two worlds have a valid serial order**, and failures require
stopping both worlds and recovering the last checkpoint. Complete player/unit
state, crash recovery, directory-entry durability and multiple teams are also
unresolved. Never use the bridge to enable multiplayer gameplay. Integration tests run the child alongside a separate surface world and
use ArcNet clients to check admission, revocation and replay rejection. A test-only
external ArcNet listener forwards one real client's frames through `CaveRelayLink`
to the cave process and forwards the world stream back; another client connects
independently. This is not the game's surface listener and does not test playable
world transfers, shared inventory, or a graphical host.

`CaveNetworkCheckpoint` is a separate, disconnected prototype for storing a
surface snapshot, a cave snapshot and player world/team locations in a single
bounded, SHA-256-checked file. A flushed temporary file is atomically renamed
into place; unsupported atomic moves fail without falling back to an unsafe copy.
Tests cover replacement, invalid data, corruption, concurrent reads and
serialization of real generated surface/cave saves. The latter test deliberately
restores the saves one at a time; it does not exercise multiplayer or shared
inventory. The caller must first establish a consistent, quiescent boundary across both worlds;
this class does not do so, does not persist unit state or in-flight transfers,
does not coordinate writers and does not guarantee directory-entry durability
on power loss. It is not wired to save/reload or either server runtime.

## Continuation point

The isolated server can now generate its cave without mutating the parent and
advertise cave content to its connected clients. Its relay can identify TCP and
UDP frames with the pinned ArcNet implementation. An opt-in mode of the real
`ArcNetProvider` can dispatch retained frames to a per-connection route and
suppress surface broadcasts to that connection. It refuses attachment to an
unconfirmed/added player or while a surface stream is pending. `CaveRelayRoute`
connects that API to the private relay, waits for the admitted cave world-stream
header, buffers early child frames and sends `worldDataBegin` before forwarding
them. The pending-stream check and client reset share the surface send boundary,
so an unfinished stream is rejected before the reset, and may be retried. Child
asset negotiation is rejected before resetting the source client.
Until the client confirms the cave world over TCP and echoes a fresh route nonce
issued immediately before the reset, the route drops client actions and transient
cave UDP snapshots. The nonce prevents a stale surface confirmation from opening
the route; this loading gate does not eliminate old UDP that arrives after
confirmation. An integration test now uses the real surface
provider, a real client and the isolated cave process, and verifies that the reset
precedes the cave world stream while the surface remains in place. The source
player in that test is a detached stub, not a handoff. No gameplay code installs
the route; this transport does not handle player ownership, stale UDP, a switch
back to the surface, or recovery. There is no player transfer: `CavePortal.configTapped`
still rejects multiplayer, no authoritative source unit is frozen or moved, and
no destination ownership is committed. The desktop host player cannot simply
switch `Vars.world` without also replacing the server's surface world. The
serial inventory bridge only works for one team and has no coordinated recovery.
The normal host guard must therefore remain in force. No graphical end-to-end
transition has been verified.

The next implementation should route an already authenticated surface connection
through a server-owned handoff that first quiesces the player's unit and inventory,
then reserves the isolated destination, sends `worldDataBegin` and its world stream,
and commits ownership only after acknowledgement. Rollback and disconnection at
each boundary must not duplicate or destroy the unit or its items. The local host
needs an isolated surface-server/client arrangement or another solution that does
not replace the host's authoritative surface. Both worlds and player state need a
single recovery boundary before either runtime can enable this path.

## Work required before enabling

1. Define a server-authoritative, isolated second world for both host types,
   including process lifecycle, authenticated transport and protection against
   exposing the private cave service. Route individual players and world packets
   without moving the host or other players. Establish compatible client and
   content versions, and handle reconnects and transfer timeouts.
   (Process lifecycle and the player registry now exist in `CaveMultiplayer`;
   routing individual players through `CaveRelayRoute` is still missing.)
2. Quiesce the source player and its unit, reserve the destination, then commit
   one ownership change. Make handoffs idempotent and recoverable if a client,
   server or cave process fails at every point. The in-memory prototype alone
   cannot implement this transaction or prevent duplicated entities.
3. Design a single authoritative shared inventory for every supported team and
   serialize spending, deposits, capacity changes, transfers and simulation in
   both worlds. Atomically persist a consistent pair of worlds, inventories and
   player locations; recover from partial writes and worker failure. Resolve
   legacy single-player paired saves and unsupported content safely.
4. Implement server-side cave generation and portal permissions, synchronize the
   clients' cave content and world data, support host and dedicated config, and
   specify behavior for PvP, team changes, disconnection, death, mods, and saves.
5. Test with real multiple clients and both host types: independent concurrent
   play, repeated travel, simultaneous item operations, save/reload, network loss,
   process failure and malicious/replayed requests. Measure latency and server
   cost. Do not enable multiplayer cave content or remove hosting guards until
   these cases pass.
