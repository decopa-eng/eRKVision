package dev.jdtech.jellyfin.application.profiles.service

import dev.jdtech.jellyfin.application.profiles.port.HouseholdPairingControls
import dev.jdtech.jellyfin.domain.profiles.model.*
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Transfer ownership only when the dispatch back to the caller succeeds.
 * withContext may discard an acquired resource on prompt cancellation. */
private suspend fun <T : Any> transferPairingValue(
    io: CoroutineDispatcher,
    discard: (T) -> Unit,
    acquire: suspend () -> T,
): T {
    var acquired: T? = null
    try {
        return withContext(io) { acquire().also { acquired = it } }
    } catch (failure: Throwable) {
        try { acquired?.let(discard) } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}

internal suspend fun <T : Closeable> acquirePairingResource(
    io: CoroutineDispatcher,
    acquire: suspend () -> T,
): T = transferPairingValue(io, { it.close() }, acquire)

/** A derived wire key discarded by prompt cancellation still needs wiping. */
internal suspend fun acquirePairingSecret(
    io: CoroutineDispatcher,
    acquire: suspend () -> ByteArray,
): ByteArray = transferPairingValue(io, { it.fill(0) }, acquire)

/** Foreground explicit single-record pairing candidate. No unattended listener.
 * Invitation is a bearer secret: show only to the physically trusted peer.
 * Activation is local, not a distributed atomic commit. */
class HouseholdPairingController(
    private val store:HouseholdMigratingStore,
    private val io:CoroutineDispatcher=Dispatchers.IO,
    private val clocks:HouseholdClocks=HouseholdClocks(),
):HouseholdPairingControls {
    override val localChangeGeneration get()=store.localChangeGeneration
    private val operations=Mutex()
    private var outstanding:LocalOffer?=null
    private fun id()=Uuid.random().toString()
    private fun address(host:String,port:Int):InetAddress {
        HouseholdTcpDelivery.Endpoint.privateIpv4(host,port)
        return InetAddress.getByAddress(host.split('.').map{it.toInt().toByte()}.toByteArray())
    }
    private suspend fun binding(profile:String,media:HouseholdMediaKey,key:HouseholdSyncKey):HouseholdLocalBinding {
        val snapshot=store.read()
        require(snapshot.activeId==profile && snapshot.profiles.any{it.id==profile && it.pin==null})
        require(snapshot.viewing.any{it.profileId==profile&&it.media==media})
        return HouseholdLocalBinding(key,profile,media)
    }
    private fun listener(host:String,port:Int):ServerSocket=ServerSocket().apply{
        try{bind(InetSocketAddress(address(host,port),port),1);soTimeout=500}
        catch(e:Throwable){close();throw e}
    }
    private suspend fun accept(server:ServerSocket,deadline:Long):java.net.Socket=acquirePairingResource(io){
        while(true){
            currentCoroutineContext().ensureActive()
            if(clocks.nanoTime()>=deadline)throw SocketTimeoutException("Pairing listener expired")
            try{return@acquirePairingResource server.accept()}catch(_:SocketTimeoutException){}
        }
        error("unreachable")
    }
    private class Invite(val pair:String,val issuer:String,val joiner:String,val key:HouseholdSyncKey,
        val host:String,val port:Int,val expiry:Long,val secret:ByteArray):AutoCloseable {
        override fun close(){secret.fill(0)}
        fun ledger(local:String,peer:String)=HouseholdPeerState(pair,local,peer,setOf(key),setOf(key.profileId))
        fun encode():String {
            val b=ByteBuffer.allocate(127)
            b.put(1)
            host.split('.').forEach{b.put(it.toInt().toByte())}
            b.putShort(port.toShort()).putLong(expiry)
            for(value in listOf(pair,issuer,joiner,key.profileId,key.mediaId)) {
                b.put(Uuid.parse(value).toByteArray())
            }
            b.put(secret)
            return try{Base64.getUrlEncoder().withoutPadding().encodeToString(b.array())}finally{b.array().fill(0)}
        }
        companion object {
            fun decode(code:String,now:Long):Invite {
                require(code.length==170 && code.matches(Regex("[A-Za-z0-9_-]+")))
                val bytes=Base64.getUrlDecoder().decode(code)
                try {
                    require(bytes.size==127 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)==code)
                    val b=ByteBuffer.wrap(bytes)
                    require(b.get()==1.toByte())
                    val host=(1..4).joinToString("."){(b.get().toInt() and 255).toString()}
                    val port=b.short.toInt() and 65535
                    HouseholdTcpDelivery.Endpoint.privateIpv4(host,port)
                    val expiry=b.long
                    require(expiry in (now+1)..(now+120000))
                    fun uuid()=Uuid.fromByteArray(ByteArray(16).also{b.get(it)}).toString()
                    val pair=uuid();val issuer=uuid();val joiner=uuid()
                    require(issuer!=joiner)
                    val key=HouseholdSyncKey(uuid(),uuid())
                    val secret=ByteArray(32).also{b.get(it)}
                    return Invite(pair,issuer,joiner,key,host,port,expiry,secret)
                }finally{bytes.fill(0)}
            }
        }
    }
    private inner class LocalOffer(private val invite:Invite,private val bound:HouseholdLocalBinding,
        private val server:ServerSocket):HouseholdPairingControls.Offer {
        private val deadline=clocks.nanoTime()+120_000_000_000L
        @Volatile private var closed=false
        override val code:String get(){check(!closed);return invite.encode()}
        override suspend fun awaitConfirmed():Unit=operations.withLock {
            check(!closed&&outstanding===this)
            try {
                val socket=accept(server,deadline)
                val wire=socket.use { connection -> acquirePairingSecret(io){
                    HouseholdEnrollmentTcp.issue(connection,HouseholdEnrollmentFlow.issuer(invite.secret,invite.pair,
                        invite.issuer,invite.joiner,setOf(invite.key),invite.expiry,clocks.wallMs,clocks.monotonicMs),true,clocks.nanoTime)
                } }
                try {
                    currentCoroutineContext().ensureActive()
                    check(!closed)
                    binding(bound.localProfile,bound.localMedia,invite.key)
                    currentCoroutineContext().ensureActive()
                    check(!closed)
                    store.activateConfirmed(invite.ledger(invite.issuer,invite.joiner),listOf(bound),wire,true)
                }finally{wire.fill(0)}
            }finally{close();outstanding=null}
        }
        override fun close(){closed=true;runCatching{server.close()};invite.close()}
    }
    override suspend fun automaticRole():HouseholdPairingControls.AutomaticRole? =
        when(store.automaticRole()) {
            HouseholdAutoSyncRole.Role.INITIATOR -> HouseholdPairingControls.AutomaticRole.INITIATOR
            HouseholdAutoSyncRole.Role.ACCEPTOR -> HouseholdPairingControls.AutomaticRole.ACCEPTOR
            null -> null
        }

    override suspend fun status():HouseholdPairingControls.Status {
        val s=store.syncStatus()
        return HouseholdPairingControls.Status(HouseholdPairingControls.State.valueOf(s.state.name),s.pendingCount)
    }
    override suspend fun offer(profileId:String,media:HouseholdMediaKey,bindIpv4:String,port:Int):HouseholdPairingControls.Offer=
        operations.withLock {
            require(status().state!=HouseholdPairingControls.State.ACTIVE)
            outstanding?.close();outstanding=null
            val key=HouseholdSyncKey(id(),id())
            val bound=binding(profileId,media,key)
            val server=acquirePairingResource(io){listener(bindIpv4,port)}
            try {
                val invite=Invite(id(),id(),id(),key,bindIpv4,port,clocks.wallMs()+120000,HouseholdEnrollment.newOutOfBandSecret())
                LocalOffer(invite,bound,server).also{outstanding=it}
            } catch (failure:Throwable) {
                runCatching{server.close()}
                throw failure
            }
        }
    override suspend fun join(profileId:String,media:HouseholdMediaKey,code:String):Unit=operations.withLock {
        require(status().state!=HouseholdPairingControls.State.ACTIVE)
        outstanding?.close();outstanding=null
        Invite.decode(code,clocks.wallMs()).use{invite->
            val bound=binding(profileId,media,invite.key)
            val wire=acquirePairingSecret(io){
                HouseholdEnrollmentTcp.join(HouseholdTcpDelivery.Endpoint.privateIpv4(invite.host,invite.port),
                    HouseholdEnrollmentFlow.joiner(invite.secret,invite.pair,invite.joiner,invite.issuer,setOf(invite.key),invite.expiry,clocks.wallMs,clocks.monotonicMs),true,clocks.nanoTime)
            }
            try {
                currentCoroutineContext().ensureActive()
                binding(profileId,media,invite.key)
                currentCoroutineContext().ensureActive()
                store.activateConfirmed(invite.ledger(invite.joiner,invite.issuer),listOf(bound),wire,true)
            }finally{wire.fill(0)}
        }
    }
    /** A sync click is one bounded foreground batch of duplex connections.
     * Stop after an authenticated empty/empty round; never keep a background listener.
     */
    override suspend fun sync(host:String,port:Int):HouseholdPairingControls.ExchangeResult=operations.withLock{
        require(status().state==HouseholdPairingControls.State.ACTIVE)
        val endpoint=HouseholdTcpDelivery.Endpoint.privateIpv4(host,port)
        val deadline=clocks.nanoTime()+30_000_000_000L
        var sent=0;var received=0
        var rounds=0
        while(rounds<32 && clocks.nanoTime()<deadline){
            currentCoroutineContext().ensureActive()
            val round=store.exchangeDuplex(endpoint)
            rounds++
            if(round.sent)sent++
            if(round.received)received++
            if(!round.sent&&!round.received)break
        }
        HouseholdPairingControls.ExchangeResult(sent,received)
    }
    override suspend fun sync(socket:Socket):HouseholdPairingControls.ExchangeResult =
        socket.use { connected ->
            operations.withLock {
                require(status().state==HouseholdPairingControls.State.ACTIVE)
                val round=store.exchangeDuplex(connected)
                HouseholdPairingControls.ExchangeResult(if(round.sent)1 else 0,if(round.received)1 else 0)
            }
        }
    override suspend fun acceptSync(bindIpv4:String,port:Int,onListening:suspend()->Unit):HouseholdPairingControls.ExchangeResult =
        acceptBatch(bindIpv4,port,false) { onListening() }

    override suspend fun acceptDiscoveredSync(bindIpv4:String,onListening:suspend(Int)->Unit):HouseholdPairingControls.ExchangeResult =
        acceptBatch(bindIpv4,0,true,onListening)

    private suspend fun acceptBatch(bindIpv4:String,port:Int,ephemeral:Boolean,
        onListening:suspend(Int)->Unit):HouseholdPairingControls.ExchangeResult=operations.withLock{
        require(status().state==HouseholdPairingControls.State.ACTIVE)
        // Own the server before switching dispatcher so cancellation cannot discard a live listener.
        ServerSocket().use { server ->
            withContext(io) {
                server.bind(InetSocketAddress(address(bindIpv4,if(ephemeral)1024 else port),port),1)
                server.soTimeout=500
            }
            require(HouseholdNsdContract.isValidPort(server.localPort))
            val deadline=clocks.nanoTime()+30_000_000_000L
            onListening(server.localPort)
            var sent=0;var received=0;var rounds=0
            while(rounds<32 && clocks.nanoTime()<deadline){
                currentCoroutineContext().ensureActive()
                val socket=try{accept(server,if(rounds==0)deadline else minOf(deadline,clocks.nanoTime()+3_000_000_000L))}
                    catch(_:SocketTimeoutException){break}
                val round=socket.use { store.respondDuplex(it) }
                rounds++
                if(round.sent)sent++
                if(round.received)received++
                if(!round.sent&&!round.received)break
            }
            HouseholdPairingControls.ExchangeResult(sent,received)
        }
    }
    override suspend fun send(host:String,port:Int):Boolean=operations.withLock {
        store.sendOne(HouseholdTcpDelivery.Endpoint.privateIpv4(host,port),true)
    }
    override suspend fun receive(bindIpv4:String,port:Int):Unit=operations.withLock {
        require(status().state==HouseholdPairingControls.State.ACTIVE)
        val server=acquirePairingResource(io){listener(bindIpv4,port)}
        server.use{store.receiveOne(accept(it,clocks.nanoTime()+30_000_000_000L),true)}
    }
    /** Explicit foreground batch, not an unattended listener. Each message
     * retains its durable ciphertext and authenticated ACK contract. */
    override suspend fun sendPending(host:String,port:Int):Int=operations.withLock {
        val endpoint=HouseholdTcpDelivery.Endpoint.privateIpv4(host,port)
        require(status().state==HouseholdPairingControls.State.ACTIVE)
        val deadline=clocks.nanoTime()+30_000_000_000L
        var count=0
        while(count<32 && clocks.nanoTime()<deadline){
            currentCoroutineContext().ensureActive()
            if(!store.sendOne(endpoint,true))break
            count++
        }
        count
    }
    override suspend fun receivePending(bindIpv4:String,port:Int):Int=operations.withLock {
        require(status().state==HouseholdPairingControls.State.ACTIVE)
        val server=acquirePairingResource(io){listener(bindIpv4,port)}
        server.use {
            val deadline=clocks.nanoTime()+30_000_000_000L
            var count=0
            while(count<32 && clocks.nanoTime()<deadline){
                currentCoroutineContext().ensureActive()
                // After the first successful delivery, close after a short idle interval.
                val until=if(count==0)deadline else minOf(deadline,clocks.nanoTime()+3_000_000_000L)
                val socket=try{accept(server,until)}catch(_:SocketTimeoutException){break}
                store.receiveOne(socket,true)
                count++
            }
            count
        }
    }
    override suspend fun revoke():Unit=operations.withLock {
        outstanding?.close();outstanding=null
        store.revokeNetwork(true)
    }
}
