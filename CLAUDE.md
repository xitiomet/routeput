# CLAUDE.md

Working notes for AI assistants collaborating on the routeput codebase.

## Project overview

Routeput is a lightweight WebSocket messaging + property-change server. It routes JSON
messages between clients on named channels. Every message carries a `__routeput` envelope
with routing metadata (`channel`, `srcId`, optional `dstId`, `msgId`, `type`, etc.). The
server is written in Java (with GraalVM `native-image` support) using Jetty for WebSocket
and HTTP, and `org.json` for JSON. There are companion client libraries in Java
(`RoutePutClient`), JavaScript (`routeput.js`), PHP, and Python.

## Repository layout

- `src/main/java/org/openstatic/routeput/` — server, session, channel, message, blob code.
    - `RoutePutServerWebsocket.java` — inbound WebSocket per client, dispatches by type.
    - `RoutePutChannel.java` — channel state, membership, broadcast routing.
    - `RoutePutMessage.java` — JSON envelope wrapper (`__routeput` accessors).
    - `RoutePutRemoteSession.java` — subconnection routing (via `dstId`/`srcId`).
    - `BLOBManager.java` / `BLOBFile.java` — blob storage, chunked transfer, have/need.
    - `client/RoutePutClient.java` — Java client library used for upstream/federated
        connections. Ship any protocol change (auth, blob handshake, etc.) here at the
        same time as the server so both sides stay in lockstep.
- `src/main/resources/routeput.js` — browser client library (shipped from JAR + `/`).
- `src/main/resources/*.html` — bundled UI pages.
- `src/main/resources/META-INF/native-image/` — GraalVM reachability config.
- `src/main/php/`, `src/main/python/` — additional client libraries.
- `src/deb/` — Debian packaging (Java and native builds).
- `channel/`, `blob/` — runtime state directories (channel props, blob storage).
- `pom.xml`, `mvnReinstall.sh`, `RunWithNativeImageAgent.cmd` / `.sh` — build/run helpers.

## Build and run

- Java compile: `mvn -q compile`
- Full package: `mvn -q package` (uses `pom.xml`)
- Local reinstall: `./mvnReinstall.sh`
- Native-image agent capture: `./runWithNativeImageAgent.sh` (writes to
    `target/graalvm-reachability-metadata/`)
- Default server port: `6144`; WebSocket path: `/channel/<channelName>/`.
- The `.deb` control files (`src/deb/control-*/control`) use jdeb's `Version: [[version]]`,
    filled from the pom's `<version>` at package time. Bump only the pom; never hardcode it there.

## Message envelope conventions

- Every message JSON has a `__routeput` object with routing metadata.
- Standard fields: `srcId`, `channel`, `type`, `msgId`, optional `dstId`, `ref`.
- Request/response pattern: sender sets `msgId`; responder uses `setResponse(...)`
    which fills `type=response`, `response=<name>`, `ref=<msgId>`, and copies `channel`.
- Message types used today: `connectionId`, `ping`/`pong`, `request`/`response`,
    `propertyChange`, `ConnectionStatus`, `blob`, `error`/`info`/`warning`.

## Member roster reconciliation

- Member tracking is incremental (`ConnectionStatus` join/leave deltas). A client that
    is disconnected when a member leaves never sees that leave, leaving a stale duplicate.
- To self-heal, the server includes an authoritative `channelMembers` roster (array of
    member connectionIds) in the `type:connectionId` handshake, shipped the same way as
    `channelProperties`. On receiving it the client prunes any local member of that channel
    not in the roster (never itself) before the server's `transmitMembers` re-adds the live
    set. `transmitMembers` and `ConnectionStatus` are unchanged, so old clients that ignore
    `channelMembers` stay compatible. Java: `RoutePutRemoteSession.reconcileChildren`;
    the browser (`routeput.js`), Node (`routeput-node.js`), and Python (`__init__.py`) clients
    each run the same prune loop in their `connectionId` handler. Keep all ends in lockstep.
- The handshake roster only reaches the client that (re)connects, so an observer that stays
    connected never re-syncs. To self-heal that case each environment *periodically* resyncs
    its children as an unsolicited `type:memberSync` (`TYPE_MEMBER_SYNC`) carrying `channelMembers`.
    The sync is bidirectional and symmetric: a parent only resyncs *its own* children. For each
    direct (`isRootConnection`) member `m`, `RoutePutChannel.syncMembers` sends the subset of
    members reachable through us but **not** through `m` itself (`!m.containsConnectionId(id)`),
    i.e. exactly the children `m` holds on that link. The server drives `syncAllChannelMembers`
    from `RoutePutServer.everySecond` (every `memberSyncSecs`, default 300, `0` disables,
    timestamp-gated so the interval may exceed the 60s tick); a standalone client drives it from
    the `RoutePutRemoteSession` dead-session sweeper (when `RoutePutServer.instance == null`), so
    a sub-server client resyncs its downstream *up* to its upstream too. A client sending to its
    own link routes the sync up to the server.
- On receipt (either end), `RoutePutRemoteSession.reconcileChildren(link, srcId, channel, roster)`
    acts only when the sender (`srcId`) reaches us through `link` rather than being one of our own
    children echoed back (`isChild(link, srcId)`), and only after confirming every listed member
    we already hold is parented to that same `link`; otherwise it makes no change. It then prunes
    any remote session on `link` the roster no longer lists. `RoutePutServerWebsocket` only handles
    a `memberSync` from the directly-connected client (the `srcId == connectionId` dispatch branch),
    and `RoutePutClient` handles it from its upstream. A peer that predates the type ignores it
    (unknown type), so it stays backward compatible. Federation-safe: a parent only prunes the
    children it itself reaches through that link (never itself or members reached another way), so
    chained/star servers never drop members they still reach another way.


## Channel authentication

- Channels can require a password. It's stored as `channelPassword` on
    `RoutePutChannel` **outside** of `properties` so it is never broadcast to clients.
    The password is persisted per-channel in `channel/<name>/secureProperties.json`
    (written by `saveSecureProperties()` whenever it changes) so a channel that
    hibernates or the server that restarts still enforces the same password on wake.
- If `hasPassword()` is true, the server rejects both the initial handshake
    (`type:connectionId`) and any `type:request, request:"subscribe"` unless the client
    supplied a matching `password` field in the message's `__routeput` meta. Rejections
    come back as `type:error` with `authRequired:true`.
- Brand-new channels can be created with a password via `claimPassword(pw)`: if a
    channel has never been persisted and has no member yet, the first `subscribe`,
    `connectionId`, or `ConnectionStatus`-based join that includes a `password` in
    its meta will adopt that password. Once the channel has a persisted state,
    a stored password, or any member, `claimPassword` is a no-op — existing
    password-less channels cannot be hijacked.
- `adminPassword` in `routeput.json` (default `""` = open) is applied at startup as
    the `channelPassword` of the built-in `routeputDebug` channel and is stripped from
    the settings before they are merged into that channel's public properties.
- JS clients: `new RouteputConnection(channelName, password)` or
    `conn.setChannelPassword(name, pw)`. `conn.subscribe(name, pw)` takes an optional
    password. `conn.onauthrequired = (channel, msg) => ...` fires when the server
    rejects with `authRequired`.
- Java `RoutePutClient`: `new RoutePutClient(chan, uri, password)`,
    `client.setChannelPassword(name, pw)`, or `client.subscribe(chan, pw)`. The
    password is attached to the outgoing `connectionId` handshake and to any
    `request:"subscribe"` message.
- `RoutePutClient.subscribe(chan[, pw])` **blocks** until the server's correlated
    `response:"subscribe"` (success) or `authRequired` error (failure) arrives, or it
    times out (`subscribeTimeoutMs`, default 15s) / the link drops; it returns `true`
    only on success. It sends a `type:request, request:"subscribe"` (not the old
    `TYPE_CONNECTION_STATUS` join) so the ack can be correlated by `msgId`. Use
    `subscribeAsync(chan, pw)` for a non-blocking `CompletableFuture`; the reconnect
    replay uses it so it never blocks the websocket thread. In-flight subscribes are
    failed on disconnect so a blocking caller unblocks promptly.
- `RoutePutClient.unsubscribe(chan)` mirrors `subscribe`: it sends a
    `type:request, request:"unsubscribe"` and **blocks** until the server's correlated
    `response:"unsubscribe"` arrives, timing out (`subscribeTimeoutMs`) or failing on a
    link drop; it returns `true` only on ack. `unsubscribeAsync(chan)` is the
    non-blocking `CompletableFuture` variant. Both subscribe and unsubscribe futures
    share `resolvePendingRequest`/`failPendingRequests`.
- The `TYPE_CONNECTION_STATUS`-based subscribe path (still used by the JS/Python
    clients) and the `request:"subscribe"` path (used by `RoutePutClient`) are both
    password-gated (`RoutePutChannel.onMessage` and `RoutePutServerWebsocket.handleRequest`
    respectively); don't add an alternate join path without repeating the check.

## Blob transmission model

- The server is the **sole storage and distributor** of blobs. Clients never send blobs
    directly to other clients.
- Have/need negotiation uses `type: request, request: "blobCheck"` and
    `type: response, response: "blobCheck"`. The `blob` type is reserved for chunk data
    only.
- Chunks are `type: blob` with `name`, `i`, `of`, `data`, and optional `context`.
    `context` describes ownership/storage only ("channel.X", a user id, or unset for the
    root of `blobStorage`) — it never controls routing. Routing is decided by the
    standard envelope fields: chunks with a `channel` and no `dstId` are relayed to the
    other channel members in flight, chunks with a `dstId` go to that target only. The
    server accumulates the same stream into the owner's folder for later
    `getBlob`/`fetchBlob` requests. No per-recipient `blobCheck` handshake is performed
    for the broadcast path.
- `BLOBManager` is **opt-in**. Only a caller that invokes `BLOBManager.init(settings)`
    with a non-null `settings` receives blobs and stores them. Uninitialized processes
    (typical `RoutePutClient` library users) silently drop chunk data and answer any
    `blobCheck` request with `state: "have"` so senders never waste bandwidth.
- On init, `BLOBManager` sweeps `blobStorageRoot` and deletes any file older than
    `blobStorageTimeout` seconds (default `30 * 24 * 60 * 60` = 30 days). Set the
    timeout to `0` to disable the sweep.
- MD5 (hex) + byte size uniquely identify a blob for the have/need check. Java uses
    upper-case hex, JS lower-case; comparisons are case-insensitive.
- Java `BLOBManager` reassembles incoming chunks in a buffer keyed by
    `channel + ":" + name` (matching the JS `chunkBuffer`), so concurrent transfers of
    the same name never clobber each other.
- Java in-flight transfers self-heal: `pendingFetches` (`requestBlob`) and
    `pendingSends` (`blobCheck`) each carry a scheduled `blobTransferTimeout` (seconds,
    default `60`, `0` disables) and are failed en masse when their session disconnects
    via `BLOBManager.failPendingTransfersForSession(...)`. This keeps a
    `getBlob`/`requestBlob` future from hanging when a stream stalls or the socket drops.
- JS `blobCache` (`context:name → {md5, size, blob}`) satisfies `requestBlob(...)`
    from the local cache without a server round-trip.
- A member can opt out of blobs entirely by setting the `_noBlobs` session property to
    `true`. `RoutePutChannel.broadcast` skips any member with `_noBlobs` for `type:blob`
    messages, so the server never relays channel blob chunks to it. Convenience setters:
    `RoutePutClient.setNoBlobs(boolean)` (Java) and `conn.setNoBlobs(bool)` (`routeput.js`),
    each a thin wrapper over `setProperty("_noBlobs", ...)`; the filter honors the property
    regardless of how it was set, so any client that sets it opts out.

## Concurrency and liveness

- Shared registries are touched from Jetty, ping-sweep, channel-tracker and client threads,
    so they must be concurrent collections: `RoutePutServer.sessions`, `RoutePutChannel.channels`
    / `members` / `upstreams` (`ConcurrentHashMap`), channel listener lists
    (`CopyOnWriteArrayList`), `BLOBManager.blobStorage`, `ApiServlet.pendingOutbound`.
    Never use a plain `HashMap`/`LinkedHashMap` for these; a racy double-remove on a
    `LinkedHashMap` once emptied its iteration list and evicted every websocket at once.
    `ConcurrentHashMap` rejects null keys/values, so guard nullable ids before lookups.
- The channel tracker evicts any `RoutePutServerWebsocket` found in a channel but not in
    `sessions` via `disconnect()` (closes the socket), never just `removeFromAllChannels`:
    clients only reconnect when their socket actually closes.
- Session properties (`getProperties()`) are a live org.json `JSONObject` (plain `HashMap`)
    shared across threads. Every write must hold `synchronized (props)` on that object (as
    `RoutePutPropertyChangeMessage` does); anything that iterates it or embeds it in a message
    must use `session.getPropertiesSnapshot()` / `JSONTools.snapshot(props)` instead. org.json's
    `toString()` swallows a `ConcurrentModificationException` and returns `null`, so an unguarded
    embed silently drops the message in the writer thread. `RoutePutRemoteSession` and
    `RoutePutClient` replace their properties object wholesale, so read the field once into a
    local before locking on it.
- Channel properties follow the same rule on the `final` `RoutePutChannel.properties`: writes
    (`firePropertyChange`, `setPermanent`) hold `synchronized (properties)`, single-key reads use
    `optProperty` / `optBooleanProperty`, and anything that iterates, embeds or persists them uses
    `channel.getPropertiesSnapshot()`. `finishHandshake` registers the session before joining its
    channel, so anything that can throw in between (like serializing live properties) strands the client.
- Lock discipline (a 2026-12-06 production hang came from breaking this):
    - Never use `parallelStream()` in routing or server code. Fan-outs (broadcast,
        `transmitMembers`, listeners, the ping sweep) run on the calling thread. Callers often
        hold a channel or registry lock, and a parallel stream waits on the shared 3-worker
        `ForkJoinPool` whose workers may need that same lock. That deadlock is invisible to the
        JVM's deadlock detector and freezes the main loop (stats + pings) and every join/leave.
    - Never log, broadcast, `send()` or call listeners while holding `RoutePutChannel.class`
        (`getChannel` logs "Channel created" only after releasing it). Logging routes through
        `routeputDebug`, and member `send()`s such as `ApiServlet.send` call `getChannel()`.
    - Session and channel properties locks are leaf locks: acquire nothing else while holding
        them (read `listeners.size()`, `isConnected()` etc. first; `processUpdates` looks up
        `channelsWithMember` after releasing). Iterate listener `Vector`s over a copy.
    - Listeners run on the caller's thread, each wrapped so one that throws can't skip the rest
        or abort a join (`RoutePutServer.logListenerFailure`). A listener doing slow work (I/O,
        network) must hand it off to its own thread; `send()` never blocks (per-connection write queue).
    - The native Linux build has `--enable-monitoring=threaddump`: `kill -3 <pid>` writes every
        thread's stack to `/var/log/routeput.log` without stopping the server. Use it on any hang.
- `RoutePutServer.saveJSONObject` serializes first, writes a sibling temp file, then atomically
    replaces the target (keeping its permissions) and returns `false` on failure, so a failed or
    interrupted save never truncates the last good copy. Files are UTF-8 on both save and load.
    The channel tracker clears `unsavedProperties` before snapshotting and re-arms it on failure.
- `routeput.js` runs a watchdog: if nothing (not even a server `ping`, every `pingPongSecs`,
    default 20s) arrives within `conn.watchdogMs` (default 90000, `0` disables), it detaches the
    old socket and reconnects, since a half-open socket never fires `onclose`. Keep
    `watchdogMs` comfortably above the server's ping interval.

## Coding conventions

- Prefer minimal, targeted edits. Don't refactor code you weren't asked to change.
- Do not add doc comments, type annotations, or logging that weren't there before
    unless the surrounding style already has them.
- Comments should state what the code cannot show on its own — keep them to one line
    when possible. Don't restate what the next line does.
- Match existing brace style, spacing, and naming in each file.
- When adding fields to `RouteputConnection` in `routeput.js`, also declare the field
    at the top of the class alongside the existing declarations.
- When changing message flows, update both Java and JS ends together; the two
    protocols must stay in lockstep.
- The HTTP API (`ApiServlet`) is UTF-8 both ways: responses declare `charset=utf-8`, and request
    bodies with no declared charset are decoded as UTF-8 via `defaultRequestToUTF8`, which must run
    before any `getReader()`/`getParameter()` call. Never reintroduce `iso-8859-1`: org.json leaves
    non-ASCII unescaped, so anything outside Latin-1 is lost as `?`. Blob downloads and the bundled
    UI (`InterfaceServlet`) label `text/*` as UTF-8 and send binary types with no charset.

## Rules and goals

- Goal: long-running stability is a top priority. The server runs unattended for weeks, so
    prefer fixes that cannot fail silently, leak, or strand clients over minimal ones.

<!-- Fill in project-specific rules and current goals here. Examples:
- Rule: chunk size stays at 4096 bytes for base64 blob transfer.
- Rule: no direct client-to-client blob traffic; the server always mediates.
- Goal: keep native-image reachability metadata current with new reflective code paths.
- Goal: add a timeout/cleanup for stale `pendingSends` entries in `BLOBManager`.
- Goal: wire `blobCheck` into the PHP and Python client libraries.
-->

## Known gaps / follow-ups

- The PHP and Python clients have not yet been updated for the request/response
    `blobCheck` protocol.
- No unit test coverage for the blob handshake; verification is currently manual.


# Definitions and important notes from the human designer

RoutePutChannel is basically what this project is built around, in a local java environment
there can be multiple Clients and Servers, but ultimately everything except for 
request/response messages should eventually pass through a RoutePutChannel. Using the OnMessage method.

RoutePutSession is the base interface for all connections to a RoutePutChannel, in order
for an srcId to be valid in a channel the session must belong to the channel.

RoutePutRemoteSession is meant to be a placeholder class representing a session
that exists on another server downstream or upstream, every server should see all the members of a channel even if its distributed across multiple servers.

RoutePutChannel.getMasterConnectionId() is a very important function this should represent
this local environments connectionId (which becomes the srcId and dstId) this should be
unique to each routeput environment.