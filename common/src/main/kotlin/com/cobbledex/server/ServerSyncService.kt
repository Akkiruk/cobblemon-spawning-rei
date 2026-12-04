package com.cobbledex.server

import com.cobbledex.sync.BuiltPayload
import com.cobbledex.sync.PayloadWriter
import com.cobbledex.sync.SourceFile
import com.cobbledex.sync.SyncChunkPayload
import com.cobbledex.sync.SyncHeaderPayload
import com.cobbledex.sync.SyncProtocol
import com.cobbledex.sync.SyncRequestBody
import com.cobbledex.sync.SyncRequestPayload
import com.cobbledex.sync.SyncServerTransport
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * The server half of the sync. Answers a request from a client that asked for it, with the server's
 * data files, and never sends anything unasked (docs/SERVER_COMPANION.md, "Hard rules"). After a reload
 * the new data goes again to whoever asked this session, since their copy is out of date.
 *
 * All methods except the build job run on the server thread. The transport and the executor are
 * injected so the whole behaviour is testable without a Minecraft server.
 *
 * @param serverMods installed mods on this server, `id` to `version`, used to skip data the client already has.
 */
class ServerSyncService(
    private val transport: SyncServerTransport,
    private val config: ServerSyncConfig,
    private val serverMods: Map<String, String>,
    private val buildExecutor: Executor,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: Logger = LoggerFactory.getLogger("cobbledex-sync"),
) {
    private class Transfer(val payload: BuiltPayload, val chunkBytes: Int, val chunkCount: Int) {
        var next = 0
    }

    /** [resend]: nobody asked just now, it's new data after a reload for someone who asked before. */
    private class Waiting(val player: UUID, val name: String, val cachedHash: Long, val resend: Boolean = false)

    private class Finished(val key: String, val generation: Int, val payload: BuiltPayload?)

    @Volatile
    private var snapshot: List<SourceFile> = emptyList()

    private var namespaces: Set<String> = emptySet()
    private var world: JsonObject? = null

    /** Bumped with every new snapshot, so a payload built from an older one is never cached. */
    private var generation = 0

    /** A snapshot collected on another thread, applied on the next tick so server state stays single-threaded. */
    private val pendingSnapshot = AtomicReference<Triple<List<SourceFile>, Set<String>, JsonObject?>?>(null)

    private val cache = object : LinkedHashMap<String, BuiltPayload>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BuiltPayload>) = size > MAX_CACHED_VARIANTS
    }
    // by generation too, so a resend never waits on a build of the old data
    private val building = HashMap<Pair<Int, String>, MutableList<Waiting>>()
    private val finished = ConcurrentLinkedQueue<Finished>()
    private val transfers = LinkedHashMap<UUID, Transfer>()
    private val lastRequest = HashMap<UUID, Long>()
    private val lastTransfer = HashMap<UUID, Long>()
    /** Who asked this session, with their skip key, and the hash we last gave or vouched for. */
    private val asked = HashMap<UUID, Pair<String, String>>()
    private val held = HashMap<UUID, Long>()
    private var ticks = 0

    /** Counters for the log line and for tests. */
    var requestsServed = 0
        private set
    var requestsIgnored = 0
        private set
    var chunksSent = 0
        private set

    /** Replaces the data the server offers. Running transfers finish with the data they started with. */
    fun setSnapshot(files: List<SourceFile>, namespaces: Set<String> = emptySet(), world: JsonObject? = null) {
        val again = generation > 0
        snapshot = files
        this.namespaces = namespaces
        this.world = world
        generation++
        cache.clear()
        if (again && config.enabled && files.isNotEmpty()) {
            for ((player, who) in asked) {
                if (!transport.canSend(player, SyncChunkPayload.TYPE) || !transport.canSend(player, SyncHeaderPayload.TYPE)) continue
                serve(who.second, Waiting(player, who.first, held[player] ?: 0L, resend = true))
            }
        }
        log.info("CobbleDex sync: {} data files ready to offer", files.size)
        val byPack = files.groupingBy { it.packId }.eachCount().entries.sortedByDescending { it.value }
        log.info("CobbleDex sync: files per source pack: {}", byPack.take(10).joinToString { "${it.key.takeLast(40)}=${it.value}" })
    }

    /** Safe from any thread. */
    fun submitSnapshot(files: List<SourceFile>, namespaces: Set<String> = emptySet(), world: JsonObject? = null) {
        pendingSnapshot.set(Triple(files, namespaces, world))
    }

    fun handleRequest(player: UUID, name: String, request: SyncRequestPayload) {
        // A client that cannot receive our packets must never be sent one - sending a big packet to a client that
        // does not know the channel is what kicked players before. canSend is that client's own registration.
        if (!transport.canSend(player, SyncChunkPayload.TYPE) || !transport.canSend(player, SyncHeaderPayload.TYPE)) {
            requestsIgnored++
            return
        }

        // Data is still being collected after a start or reload: say so without using up the player's cooldown.
        if (generation == 0) {
            transport.send(player, SyncHeaderPayload.refused())
            requestsIgnored++
            return
        }

        // Two limits. Any request, including one answered "unchanged" with a 21-byte packet, is spaced out so a
        // flood costs next to nothing; only a request that would start a transfer waits out the full cooldown
        // (checked in respond), so a quick rejoin with current data is still answered.
        val now = clock()
        val last = lastRequest[player]
        if (last != null && now - last < MIN_REQUEST_SPACING_MS) {
            requestsIgnored++
            return
        }
        lastRequest[player] = now

        if (request.protocol != SyncProtocol.VERSION || !config.enabled || (config.opsOnly && !transport.isOperator(player)) || snapshot.isEmpty()) {
            transport.send(player, SyncHeaderPayload.refused())
            requestsIgnored++
            return
        }

        val clientMods = SyncRequestBody.parse(request.body).orEmpty()
        val skipMods = serverMods.filter { (id, version) -> "$id@$version" in clientMods }.keys
        val key = skipMods.sorted().joinToString(",")
        asked[player] = name to key
        serve(key, Waiting(player, name, request.cachedHash))
    }

    private fun serve(key: String, waiting: Waiting) {
        val ready = cache[key]
        if (ready != null) {
            respond(waiting, ready)
            return
        }
        val pending = building[generation to key]
        if (pending != null) {
            pending.add(waiting)
            return
        }
        building[generation to key] = mutableListOf(waiting)
        val skipMods = key.split(',').filter { it.isNotEmpty() }.toSet()
        val files = snapshot
        val knownNamespaces = namespaces
        val facts = world
        val builtFrom = generation
        buildExecutor.execute {
            val built = try {
                PayloadWriter.write(
                    files,
                    skip = { f -> packMod(f.packId) in skipMods },
                    exclude = { f, json ->
                        config.excludesFile(f.id) || config.excludesSpecies(speciesNameOf(json)) || !poolApplies(json)
                    },
                    skippedMods = skipMods,
                    origin = { f -> PackNames.display(f.packId, serverMods.keys) },
                    namespaces = knownNamespaces,
                    world = facts,
                )
            } catch (e: Throwable) {
                log.warn("CobbleDex sync: building the payload failed: {}", e.toString())
                null
            }
            finished.add(Finished(key, builtFrom, built))
        }
    }

    /** Called every server tick. */
    fun tick() {
        if (++ticks % PRUNE_EVERY_TICKS == 0) {
            val cutoff = clock() - REMEMBER_TRANSFERS_MS
            lastTransfer.values.removeIf { it < cutoff }
        }
        pendingSnapshot.getAndSet(null)?.let { (files, namespaces, world) -> setSnapshot(files, namespaces, world) }
        while (true) {
            val done = finished.poll() ?: break
            val waiters = building.remove(done.generation to done.key).orEmpty()
            val payload = done.payload
            if (payload == null) {
                waiters.forEach { transport.send(it.player, SyncHeaderPayload.refused()) }
                continue
            }
            if (done.generation == generation) cache[done.key] = payload
            log.info(
                "CobbleDex sync: built payload '{}' - {} files, {} skipped, {} invalid, {} KB compressed ({} KB raw)",
                done.key.ifEmpty { "<nothing skipped>" }, payload.files, payload.skipped, payload.invalid,
                payload.compressed.size / 1024, payload.rawBytes / 1024,
            )
            waiters.forEach { respond(it, payload) }
        }

        var budget = MAX_CHUNKS_PER_TICK
        val it = transfers.entries.iterator()
        while (it.hasNext() && budget > 0) {
            val (player, transfer) = it.next()
            var perTransfer = MAX_CHUNKS_PER_TRANSFER_TICK
            while (perTransfer > 0 && budget > 0 && transfer.next < transfer.chunkCount) {
                if (!sendChunk(player, transfer)) {
                    transfer.next = transfer.chunkCount
                    break
                }
                perTransfer--
                budget--
            }
            if (transfer.next >= transfer.chunkCount) it.remove()
        }
    }

    fun onDisconnect(player: UUID) {
        transfers.remove(player)
        lastRequest.remove(player)
        asked.remove(player)
        held.remove(player)
        // lastTransfer stays: a player who reconnects in a loop must not get a fresh transfer every time.
    }

    fun activeTransfers(): Int = transfers.size

    private fun respond(w: Waiting, payload: BuiltPayload) {
        if (payload.hash == w.cachedHash) {
            // a reload that changed nothing for them needs no word at all
            if (!w.resend) {
                transport.send(w.player, SyncHeaderPayload.unchanged(payload.hash))
                held[w.player] = payload.hash
                requestsServed++
            }
            return
        }
        val lastSent = lastTransfer[w.player]
        if (!w.resend && lastSent != null && clock() - lastSent < config.cooldownMs) {
            transport.send(w.player, SyncHeaderPayload.refused())
            requestsIgnored++
            return
        }
        if (payload.compressed.size > config.maxPayloadBytes || payload.compressed.isEmpty()) {
            log.warn("CobbleDex sync: payload of {} KB is over the configured limit; refusing {}", payload.compressed.size / 1024, w.name)
            transport.send(w.player, SyncHeaderPayload.refused())
            requestsIgnored++
            return
        }
        val chunkBytes = config.chunkBytes
        val chunks = payload.chunkCountFor(chunkBytes)
        if (!transport.send(w.player, SyncHeaderPayload(SyncProtocol.STATUS_INCOMING, payload.hash, chunks, payload.compressed.size, payload.rawBytes))) {
            return
        }
        transfers[w.player] = Transfer(payload, chunkBytes, chunks)
        lastTransfer[w.player] = clock()
        held[w.player] = payload.hash
        requestsServed++
        log.info("CobbleDex sync: sending {} KB in {} chunks to {}", payload.compressed.size / 1024, chunks, w.name)
    }

    /** False when the chunk could not be sent and the transfer should stop. */
    private fun sendChunk(player: UUID, t: Transfer): Boolean {
        if (!transport.canSend(player, SyncChunkPayload.TYPE)) return false
        val data = t.payload.chunk(t.next, t.chunkBytes)
        // The constructor refuses anything the wire could not carry, so an oversized chunk throws here, on the
        // server thread before anything is sent, instead of in the network encoder where it would kick the player.
        val packet = try {
            SyncChunkPayload(t.next, data)
        } catch (e: IllegalArgumentException) {
            log.warn("CobbleDex sync: refusing to send an oversized chunk: {}", e.message)
            return false
        }
        if (!transport.send(player, packet)) return false
        t.next++
        chunksSent++
        return true
    }

    /**
     * Cobblemon's mod gate on a spawn pool file. Decided here because only the server knows its mods,
     * and a file that doesn't apply is one the client shouldn't list.
     */
    private fun poolApplies(json: JsonObject): Boolean {
        fun ids(key: String) = (json.get(key) as? JsonArray)?.mapNotNull { if (it.isJsonPrimitive) it.asString else null }.orEmpty()
        return ids("neededInstalledMods").all { it in serverMods } && ids("neededUninstalledMods").none { it in serverMods }
    }

    /**
     * The installed mod a resource pack stands for, or null for a datapack. Fabric names a mod's pack with its bare
     * mod id (`cobblemon`) and NeoForge as `mod/<id>`; datapacks always carry a prefix (`file/...`, `openloader/...`),
     * so an id that is exactly an installed mod's cannot be a datapack.
     */
    private fun packMod(packId: String): String? {
        val id = packId.removePrefix("mod/")
        return if (id in serverMods) id else null
    }

    private fun speciesNameOf(json: JsonObject): String? {
        val e = json.get("name") ?: json.get("target") ?: return null
        return if (e.isJsonPrimitive) e.asString else null
    }

    private companion object {
        const val MIN_REQUEST_SPACING_MS = 2_000L
        const val PRUNE_EVERY_TICKS = 6_000
        const val REMEMBER_TRANSFERS_MS = 60L * 60 * 1000
        const val MAX_CACHED_VARIANTS = 8
        const val MAX_CHUNKS_PER_TICK = 6
        const val MAX_CHUNKS_PER_TRANSFER_TICK = 2
    }
}
