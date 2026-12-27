package dev.jdtech.jellyfin.application.profiles.service

import kotlinx.coroutines.CoroutineDispatcher
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import dev.jdtech.jellyfin.application.profiles.port.HouseholdKeyVault
import dev.jdtech.jellyfin.application.profiles.port.HouseholdProfileStore
import java.net.Socket
import dev.jdtech.jellyfin.domain.profiles.model.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single composition-root adapter, not a background listener. Legacy profile writes
 * and explicit migration/re-pairing use the same mutex. No automatic re-pairing.
 * Until a durable marker commits, legacy remains authoritative. After the marker,
 * never fall back to a stale legacy snapshot. Existing legacy bytes are preserved
 * for explicit recovery; removing those bytes requires a separate reviewed policy.
 */
class HouseholdMigratingStore(
    private val legacy:HouseholdProfileStore,
    vaultFactory:()->HouseholdKeyVault,
    private val root:File,
    private val io:CoroutineDispatcher=Dispatchers.IO,
) : HouseholdProfileStore {
    private val lock=Mutex()
    private val _localChangeGeneration=MutableStateFlow(0L)
    /** Process-local, content-free signal emitted only after a local profile write commits. */
    val localChangeGeneration:StateFlow<Long> = _localChangeGeneration
    private val vault by lazy(vaultFactory)
    private val marker=File(root,"paired-active-v1")
    private var opened:HouseholdPairedStore?=null
    private var openedIdentity:Identity?=null

    private data class Identity(val pair:String,val local:String,val peer:String) {
        init {
            HouseholdRevision(1,pair);HouseholdRevision(1,local);HouseholdRevision(1,peer)
            require(local!=peer)
        }
        fun bytes()="$pair\n$local\n$peer\n".encodeToByteArray()
    }
    private fun identity():Identity? {
        val path=marker.toPath()
        val attrs=try {
            Files.readAttributes(path,BasicFileAttributes::class.java,NOFOLLOW_LINKS)
        } catch (_:NoSuchFileException) {
            return null
        }
        require(attrs.isRegularFile && attrs.size()==111L){"Invalid active pairing marker"}
        val bytes=Files.newInputStream(path,NOFOLLOW_LINKS).use{input->
            val data=ByteArray(111)
            java.io.DataInputStream(input).readFully(data)
            require(input.read()==-1)
            data
        }
        val lines=bytes.decodeToString(throwOnInvalidSequence=true).split('\n')
        require(lines.size==4 && lines.last().isEmpty())
        return Identity(lines[0],lines[1],lines[2])
    }
    private fun file(id:Identity)=File(root,"paired-"+id.pair+".enc")
    private fun paired(id:Identity):HouseholdPairedStore {
        opened?.let{check(openedIdentity==id){"Active pairing identity changed"};return it}
        val disk=vault.openDisk(id.pair,id.local,id.peer)
        try{return HouseholdPairedStore(file(id),disk,id.pair).also{opened=it;openedIdentity=id}}
        finally{disk.fill(0)}
    }
    private suspend fun current():HouseholdProfileStore {
        val id=withContext(io){identity()}
        return if(id==null) {
            check(opened==null){"Active marker missing"}
            // An orphaned staged or previously activated encrypted archive must
            // not silently fall back to potentially stale legacy data.
            check(withContext(io){!root.exists() || (root.listFiles()?.none{it.name.startsWith("paired-") && it.name.endsWith(".enc")} == true)}){"Explicit profile recovery required"}
            legacy
        } else withContext(io){paired(id)}
    }
    override suspend fun read():HouseholdProfiles=lock.withLock{current().read()}
    override suspend fun update(transform:(HouseholdProfiles)->HouseholdProfiles):HouseholdProfiles {
        val committed=lock.withLock { current().update(transform) }
        // Publish only after the durable write and after releasing the store
        // mutex. A future collector may safely call back into this adapter.
        // The conflated generation carries no profile values or identifiers.
        _localChangeGeneration.update { if(it==Long.MAX_VALUE) 0L else it+1L }
        return committed
    }

    /** Caller is the confirmed enrollment controller, not untrusted wire data.
     * No implicit association by title, filename or URI. Existing local profiles
     * are read under the migration mutex, and explicit bindings are validated by
     * the paired store. The wire secret is already mutually confirmed.
     */
    suspend fun activateConfirmed(peer:HouseholdPeerState,bindings:List<HouseholdLocalBinding>,
        wire:ByteArray,approved:Boolean):Unit=lock.withLock {
        require(approved && wire.size==32 && !peer.revoked && peer.sequence==0L)
        val id=Identity(peer.pairingId,peer.localDevice,peer.peerDevice)
        val previous=withContext(io){identity()}
        val source=current()
        if(previous==null) check(source===legacy && opened==null)
        else {
            check(source is HouseholdPairedStore && source.syncStatus().revoked){"Revoke current pairing before re-pairing"}
            require(previous.pair!=id.pair){"Fresh pairing identity required"}
        }
        val before=source.read()
        // Validate the entire current snapshot before touching the vault or filesystem.
        HouseholdPairedSnapshot.seed(before,peer,bindings)
        withContext(io){
            require(root.isDirectory||root.mkdirs())
            require(Files.notExists(file(id).toPath(),NOFOLLOW_LINKS))
            // Also finish key destruction if the prior scope was revoked by a PIN change
            // or the device stopped between committing revocation and deleting the wire key.
            if(previous!=null) vault.destroyRevoked(previous.pair)
            vault.create(id.pair,id.local,id.peer,wire)
        }
        // The candidate owns its own storage-key copy; close it if dispatch drops the result.
        val candidate=acquirePairingResource(io){
            val disk=vault.openDisk(id.pair,id.local,id.peer)
            try{HouseholdPairedStore(file(id),disk,id.pair)}finally{disk.fill(0)}
        }
        try {
            candidate.initialize(before,peer,bindings)
            check(candidate.read()==before)
            // Atomic final commit; a failed/ambiguous directory fsync does not
            // cause fallback, because next operation rereads the marker.
            // Drop the cached old identity before the atomic marker replacement.
            // If the move or directory fsync has an ambiguous result, reopen only
            // the identity recorded by the marker; never fall back to legacy.
            opened?.close()
            opened=null
            openedIdentity=null
            withContext(io){commitMarker(id,previous)}
            opened=candidate
            openedIdentity=id
        }catch(e:Throwable){candidate.close();throw e}
    }

    private fun commitMarker(id:Identity,previous:Identity?) {
        check(identity()==previous){"Active pairing marker changed"}
        val pending=Files.createTempFile(root.toPath(),".activation-",".pending")
        try {
            FileOutputStream(pending.toFile()).use{it.write(id.bytes());it.fd.sync()}
            check(identity()==previous){"Active pairing marker changed before publication"}
            if(previous==null) Files.move(pending,marker.toPath(),StandardCopyOption.ATOMIC_MOVE)
            else Files.move(pending,marker.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            // Same directory force operation already exercised by paired snapshot commits.
            require(Files.isDirectory(root.toPath()))
            FileChannel.open(root.toPath(),StandardOpenOption.READ).use{it.force(true)}
        }finally{Files.deleteIfExists(pending)}
    }

    /** Device-ID-based foreground auto-sync role; null for local-only stores. */
    suspend fun automaticRole():HouseholdAutoSyncRole.Role? = lock.withLock {
        val active=withContext(io){identity()} ?: return@withLock null
        if(withContext(io){paired(active)}.syncStatus().revoked) return@withLock null
        HouseholdAutoSyncRole.forPeers(active.local,active.peer)
    }

    enum class PairingState { LOCAL_ONLY, ACTIVE, REVOKED }
    data class Status(val state:PairingState,val pendingCount:Int)
    suspend fun syncStatus():Status=lock.withLock {
        val store=current()
        if(store===legacy) Status(PairingState.LOCAL_ONLY,0)
        else {
            val status=(store as HouseholdPairedStore).syncStatus()
            Status(if(status.revoked) PairingState.REVOKED else PairingState.ACTIVE,status.pendingCount)
        }
    }

    /** No key, store or envelope escapes this adapter. One bounded network
     * operation at a time, serialized with local profile writes and revocation.
     * A caller may accept a socket off the UI thread, but must explicitly approve
     * each operation and close its listener when no longer approved. */
    private suspend fun <T> network(block:suspend(HouseholdTcpDelivery)->T):T=lock.withLock {
        val id=requireNotNull(withContext(io){identity()}){"Not paired"}
        val store=withContext(io){paired(id)}
        require(!store.syncStatus().revoked){"Pairing revoked"}
        val wire=acquirePairingSecret(io){vault.openWire(id.pair,id.local,id.peer)}
        try {
            HouseholdPeerEnvelope(wire,id.pair,id.local,id.peer).use { envelope ->
                block(HouseholdTcpDelivery(store,envelope))
            }
        } finally {wire.fill(0)}
    }

    suspend fun exchangeDuplex(endpoint:HouseholdTcpDelivery.Endpoint):HouseholdDuplexDelivery.Result=networkDuplex{
        it.initiate(endpoint)
    }
    suspend fun exchangeDuplex(socket:Socket):HouseholdDuplexDelivery.Result=networkDuplex{
        it.initiate(socket)
    }
    suspend fun respondDuplex(socket:Socket):HouseholdDuplexDelivery.Result=networkDuplex{
        it.respond(socket)
    }
    private suspend fun <T> networkDuplex(block:suspend(HouseholdDuplexDelivery)->T):T=lock.withLock{
        val id=requireNotNull(withContext(io){identity()}){"Not paired"}
        val store=withContext(io){paired(id)}
        require(!store.syncStatus().revoked){"Pairing revoked"}
        val wire=acquirePairingSecret(io){vault.openWire(id.pair,id.local,id.peer)}
        try{HouseholdDuplexDelivery(store,wire,id.pair,id.local,id.peer,io).use{block(it)}}
        finally{wire.fill(0)}
    }

    suspend fun sendOne(endpoint:HouseholdTcpDelivery.Endpoint,approved:Boolean):Boolean {
        require(approved)
        return network{it.deliverOne(endpoint)}
    }

    suspend fun receiveOne(socket:Socket,approved:Boolean):Unit=socket.use {
        require(approved)
        network{it.receiveOne(socket)}
    }

    /** Explicit local revocation only; network lifecycle must already be stopped
     * and all caller-owned envelopes closed. Disk data remains authoritative. */
    suspend fun revokeNetwork(transportStopped:Boolean):Unit=lock.withLock {
        require(transportStopped)
        val id=requireNotNull(withContext(io){identity()})
        val store=withContext(io){paired(id)}
        store.revoke()
        withContext(io){vault.destroyRevoked(id.pair)}
    }
}
