package za.tomjuggler.smartpoiudpextras

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * ZapNet — phone-to-phone link for the 2-player Zap Game.
 *
 * Both phones are stations on the main poi's AP (192.168.1.x). Broadcast
 * heartbeats on [PORT] discover the peer; unicast then carries the session.
 *
 * Wire protocol (UTF-8 text):
 *   ZAP_HELLO <id> <wantPoi 0|1>        heartbeat while seeking (700 ms)
 *   ZAP_TAKE  <id> <yourPoi> <leader 0|1>  assignment from the tie-break winner
 *   ZAP_SPAWN <seq> <colour 0..6>       follower -> leader tap (reliable)
 *   ZAP_ACK   <seq>                     leader -> follower spawn received
 *   ZAP_HB    <id>                      heartbeat both ways while in session
 *   ZAP_STATE <snapshot>                leader -> follower preview (10/s)
 *   ZAP_RESET <id>                      follower asks leader for a fresh game
 *   ZAP_BYE   <id>                      graceful leave
 *
 * Assignment ("first to choose gets what they want"): both phones send
 * HELLOs with their wanted poi. The first HELLO either phone sees from a
 * peer starts resolution; a deterministic id tie-break keeps both sides in
 * agreement (lower id keeps its want). Whoever took main poi 0 LEADS — it is
 * the only phone allowed to render/send to the poi pair.
 *
 * Leader (main owner, player A) is the sole poi sender. Follower (aux,
 * player B) sends spawns only and MUST NOT prime/stop the poi.
 */
object ZapNet {
    const val PORT = 2397
    private const val HELLO_MS = 700L
    private const val STALE_MS = 15000L
    private const val HB_MS = 1000L
    private const val RETRY_MS = 400L
    private const val SPAWN_TTL_MS = 6000L

    enum class Role { SEEKING, LEADER, FOLLOWER }

    @Volatile var role: Role = Role.SEEKING; private set
    /** My poi: 0 main (A), 1 aux (B); -1 until assigned. */
    @Volatile var myPoi: Int = -1; private set
    @Volatile var peerPoi: Int = -1; private set
    @Volatile var peerAlive: Boolean = false; private set
    @Volatile var active: Boolean = false; private set
    @Volatile var startedAtMs: Long = 0L; private set

    private val myId: String = java.util.UUID.randomUUID().toString().take(8)
    @Volatile private var wantPoi: Int = 0
    @Volatile private var peerId: String? = null
    @Volatile private var peerAddr: InetAddress? = null
    @Volatile private var lastPeerSeenMs: Long = 0L
    // reliable spawn channel (follower side)
    @Volatile private var spawnSeq: Long = 0L
    private data class PendingSpawn(val seq: Long, val colour: Int, val sentAt: Long)
    private val pendingSpawns = java.util.concurrent.ConcurrentHashMap<Long, PendingSpawn>()
    // leader side dedupe
    private val seenSpawns = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var socket: DatagramSocket? = null
    private var job: Job? = null
    private var wifiLock: WifiManager.MulticastLock? = null
    private var appCtx: Context? = null

    @Volatile var onSpawn: ((Int) -> Unit)? = null       // colour, or -1 = reset
    @Volatile var onState: ((String) -> Unit)? = null
    @Volatile var onPeerGone: (() -> Unit)? = null
    @Volatile var onPeerFound: (() -> Unit)? = null

    fun load(ctx: Context) { appCtx = ctx.applicationContext }

    fun start(want: Int) {
        wantPoi = want.coerceIn(0, 1)
        stopInternal(sendBye = false)
        role = Role.SEEKING; myPoi = -1; peerPoi = -1; peerAlive = false
        peerId = null; peerAddr = null; lastPeerSeenMs = 0L
        pendingSpawns.clear(); seenSpawns.clear()
        active = true; startedAtMs = System.currentTimeMillis()
        try {
            wifiLock = (appCtx?.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createMulticastLock("smartpoi-zap")
                ?.also { it.setReferenceCounted(false); it.acquire() }
        } catch (_: Exception) {}
        job = CoroutineScope(Dispatchers.IO).launch { loop() }
    }

    fun stop() = stopInternal(sendBye = true)

    private fun stopInternal(sendBye: Boolean) {
        if (sendBye && active) { try { send("ZAP_BYE $myId") } catch (_: Exception) {} }
        active = false
        job?.cancel(); job = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
        role = Role.SEEKING; peerAlive = false
    }

    /** Follower -> leader tap event, reliable: sequenced, ACKed, retried
     *  every [RETRY_MS] until ACK or [SPAWN_TTL_MS] expiry. The 2.4 GHz hop
     *  drops packets; a lost spawn must not silently eat a traveller. */
    fun sendSpawn(colour: Int): Boolean {
        if (role != Role.FOLLOWER) return false
        val seq = ++spawnSeq
        pendingSpawns[seq] = PendingSpawn(seq, colour, System.currentTimeMillis())
        send("ZAP_SPAWN $seq $colour")
        return true
    }

    private fun retryPendingSpawns(now: Long) {
        for ((seq, p) in pendingSpawns) {
            if (now - p.sentAt > SPAWN_TTL_MS) { pendingSpawns.remove(seq); continue }
            if (now - p.sentAt >= RETRY_MS) {
                pendingSpawns[seq] = p.copy(sentAt = now)
                send("ZAP_SPAWN $seq ${p.colour}")
            }
        }
    }

    /** Leader side: record a spawn exactly once (dedupe), always ACK. */
    private fun onSpawnPacket(seq: Long, colour: Int) {
        send("ZAP_ACK $seq")
        if (seenSpawns.add(seq)) {
            onSpawn?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb(colour) } }
        }
    }

    fun sendState(snapshot: String) { if (role == Role.LEADER) send("ZAP_STATE $snapshot") }
    fun sendReset() { send("ZAP_RESET $myId") }

    @Synchronized
    private fun send(text: String) {
        val s = socket ?: return
        val addr = peerAddr ?: broadcastAddr() ?: return
        try {
            val b = text.toByteArray(Charsets.UTF_8)
            s.send(DatagramPacket(b, b.size, addr, PORT))
        } catch (_: Exception) {}
    }

    private fun broadcastAddr(): InetAddress? = try {
        val local = localIpv4() ?: return null
        val p = local.split(".")
        if (p.size != 4) null else InetAddress.getByName(p.take(3).joinToString(".") + ".255")
    } catch (_: Exception) { null }

    private fun localIpv4(): String? {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (pass in 0..1) {
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name.lowercase()
                    val wanted = if (pass == 0) name.startsWith("wlan") || name.contains("ap") || name.contains("swlan")
                                 else true
                    if (!wanted) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private suspend fun loop() {
        val s = try { DatagramSocket(PORT).also { it.broadcast = true; it.soTimeout = 500 } }
                catch (_: Exception) { return }
        socket = s
        var lastHello = 0L
        while (active) {
            val now = System.currentTimeMillis()
            if (role == Role.SEEKING && now - lastHello >= HELLO_MS) {
                lastHello = now
                send("ZAP_HELLO $myId $wantPoi")
            }
            if (role != Role.SEEKING && now - lastHello >= HB_MS) {
                lastHello = now
                send("ZAP_HB $myId")
            }
            if (role == Role.FOLLOWER) retryPendingSpawns(now)
            if (role != Role.SEEKING && peerId != null && now - lastPeerSeenMs > STALE_MS) {
                peerAlive = false; role = Role.SEEKING
                peerId = null; peerAddr = null; peerPoi = -1; myPoi = -1
                onPeerGone?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb() } }
            }
            try {
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                handle(String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim(), pkt.address)
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
                if (s.isClosed) break
            }
        }
    }

    @Synchronized
    private fun handle(text: String, from: InetAddress) {
        if (text.isEmpty()) return
        val sp = text.indexOf(' ')
        val verb = if (sp < 0) text else text.substring(0, sp)
        val rest = if (sp < 0) "" else text.substring(sp + 1)
        when (verb) {
            "ZAP_SPAWN" -> {
                if (role != Role.LEADER) return
                val t = rest.trim().split(" ")
                val seq = t.getOrNull(0)?.toLongOrNull() ?: return
                val c = t.getOrNull(1)?.toIntOrNull() ?: return
                if (c !in 0..6) return
                lastPeerSeenMs = System.currentTimeMillis()
                onSpawnPacket(seq, c)
            }
            "ZAP_ACK" -> {
                val seq = rest.trim().split(" ").getOrNull(0)?.toLongOrNull() ?: return
                pendingSpawns.remove(seq)
            }
            "ZAP_HB" -> {
                val id = rest.trim().split(" ").getOrNull(0) ?: return
                if (id == myId) return
                peerAddr = from; peerId = id; peerAlive = true
                lastPeerSeenMs = System.currentTimeMillis()
            }
            "ZAP_STATE" -> {
                if (role != Role.FOLLOWER) return
                lastPeerSeenMs = System.currentTimeMillis()
                onState?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb(rest) } }
            }
            "ZAP_HELLO" -> {
                val t = rest.split(" ")
                val id = t.getOrNull(0) ?: return
                val want = t.getOrNull(1)?.toIntOrNull() ?: return
                if (id == myId) return // own broadcast echo
                lastPeerSeenMs = System.currentTimeMillis()
                peerAddr = from
                val fresh = peerId == null
                peerId = id; peerPoi = want; peerAlive = true
                if (fresh) onPeerFound?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb() } }
                if (role == Role.SEEKING) resolveClaim(id, want)
                else if (want == myPoi && peerPoi == myPoi) {
                    // peer wants my poi but I am already assigned: I arrived
                    // first (my assignment stands) -> peer takes the other.
                    val other = 1 - myPoi
                    peerPoi = other
                    send("ZAP_TAKE $myId $other ${if (other == 0) 1 else 0}")
                }
            }
            "ZAP_TAKE" -> {
                val t = rest.split(" ")
                val id = t.getOrNull(0) ?: return
                if (id == myId) return
                val poi = t.getOrNull(1)?.toIntOrNull() ?: return
                lastPeerSeenMs = System.currentTimeMillis()
                peerAddr = from; peerId = id; peerPoi = 1 - poi; peerAlive = true
                assign(poi)
            }
            "ZAP_RESET" -> {
                val id = rest.trim().split(" ").getOrNull(0) ?: return
                if (id == myId || role != Role.LEADER) return
                lastPeerSeenMs = System.currentTimeMillis()
                onSpawn?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb(-1) } }
            }
            "ZAP_BYE" -> {
                val id = rest.trim().split(" ").getOrNull(0) ?: return
                if (id != peerId) return
                peerAlive = false; peerId = null; peerAddr = null; peerPoi = -1
                if (role != Role.SEEKING) { role = Role.SEEKING; myPoi = -1 }
                onPeerGone?.let { cb -> CoroutineScope(Dispatchers.Main).launch { cb() } }
            }
        }
    }

    private fun assign(poi: Int) {
        myPoi = poi.coerceIn(0, 1)
        role = if (myPoi == 0) Role.LEADER else Role.FOLLOWER
    }

    /**
     * Deterministic claim resolution so both phones agree: the lower id
     * keeps its wanted poi, the other takes the remaining poi. The winner
     * announces the assignment by unicast TAKE (and keeps leading/following
     * accordingly); the loser also self-assigns immediately so no round
     * trip is needed if the TAKE is lost, then announces its own claim by
     * re-sending HELLO with the taken poi in later windows is unnecessary —
     * the winner's TAKE carries it.
     */
    private fun resolveClaim(theirId: String, theirWant: Int) {
        if (myId < theirId) {
            assign(wantPoi)
            peerPoi = 1 - wantPoi
            val other = 1 - wantPoi
            send("ZAP_TAKE $myId $other ${if (other == 0) 1 else 0}")
        } else {
            assign(1 - theirWant)
            peerPoi = theirWant
            val mine = myPoi
            send("ZAP_TAKE $myId $theirWant ${if (theirWant == 0) 1 else 0}")
            // NOTE: the field above tells the peer ITS poi if peer reads TAKE
            // as "your poi"; reply-style TAKEs are idempotent because both
            // sides compute the same assignment from the id tie-break.
        }
    }
}
