package za.tomjuggler.smartpoiudpextras

/**
 * ZapEngine — pure, transport-free simulation for the 2-player Zap Game.
 *
 * World model (agreed rules, 2026-12-10):
 *  - Two players, A (owns poi 0 = "main") and B (owns poi 1 = "aux").
 *  - A colour-button tap spawns a traveller at position 0 — the TIP — of the
 *    tapper's OWN poi. Index 0 is the tip end of the strip; index size-1 is
 *    the handle end (poi firmware LED 0 = tip-facing end of the physical
 *    strip, as in every other screen of this app).
 *  - Each tick (20 ms, the original zap speed) every traveller advances one
 *    index. Travelling across the tapper's own poi it moves tip->handle;
 *    then it crosses to the opponent's poi, ENTERING AT ITS TIP (index 0)
 *    and again moving tip->handle. Total journey = 2*size steps.
 *  - Multiple travellers are alive simultaneously (own + opponent's).
 *  - Overlap on a poi: opponent's travellers and defender's travellers that
 *    share a cell with DIFFERENT colours both continue; the cell RENDERS the
 *    defender's colour (defender overrides). If two travellers on the same
 *    poi share a cell with the SAME colour they cancel (both removed).
 *    Note same-colour head-on meeting is impossible here because both kinds
 *    of traveller move in the same direction (tip->handle) on a given poi;
 *    same-colour cancellation happens when a traveller lands on a cell
 *    already occupied by a same-colour traveller (e.g. spawned at different
 *    times but converged via the cross-over offset) — the rule is applied
 *    pairwise per cell regardless.
 *  - A traveller reaching the far HANDLE end of the opponent's poi (last
 *    step of its journey) becomes a PERMANENT spot stacked inward from the
 *    handle end: first spot at index size-1, next at size-2, ... Spots are
 *    never cancelled and stay rendered under passing travellers (a passing
 *    traveller renders over a spot on its cell; the spot shows again once
 *    the cell is vacated). Spots can only be created by the opponent's
 *    travellers — your own travellers never spot on your own poi.
 *  - If EVERY pixel of a poi is stacked, that poi's owner LOSES: their poi
 *    flashes red, the opponent's poi flashes green. The engine latches the
 *    result; spawning and movement stop (rendering switches to the flash).
 *
 * This class knows nothing about sockets or Compose: the leader phone runs
 * one instance, advances it on a timer, renders [frameFor] to the poi pair
 * and serialises snapshots for the follower's phone preview.
 */
class ZapEngine(
    /** LED count of poi 0 (player A's poi). */
    var sizeA: Int = 60,
    /** LED count of poi 1 (player B's poi). */
    var sizeB: Int = 60,
    /** Steps per second — 50 = the original Zap's 20 ms/step. */
    val stepsPerSecond: Int = 50,
) {
    enum class Player { A, B;
        fun other(): Player = if (this == A) B else A
    }

    /** The 7 CYMRGBW colours, as ARGB ints (alpha FF). Index = wire code. */
    companion object {
        val COLOUR_ARGB = intArrayOf(
            0xFF00E5FF.toInt(), // 0 cyan
            0xFFFFEA00.toInt(), // 1 yellow
            0xFFFF2D95.toInt(), // 2 magenta
            0xFFFF0000.toInt(), // 3 red
            0xFF00FF00.toInt(), // 4 green
            0xFF0000FF.toInt(), // 5 blue
            0xFFFFFFFF.toInt(), // 6 white
        )
        const val BLACK = 0xFF000000.toInt()
        const val FLASH_RED = 0xFFFF0000.toInt()
        const val FLASH_GREEN = 0xFF00FF00.toInt()
        val COLOUR_NAMES = arrayOf("Cyan", "Yellow", "Magenta", "Red", "Green", "Blue", "White")
    }

    /** One moving LED. [pos] is a journey coordinate: 0 until ownSize is on
     *  the owner's poi tip->handle, ownSize until ownSize+oppSize is on the
     *  opponent's poi tip->handle. */
    data class Traveller(val owner: Player, val colour: Int, var pos: Int) {
        fun journeyLength(ownSize: Int, oppSize: Int) = ownSize + oppSize
    }

    private val travellers = mutableListOf<Traveller>()

    /** Permanent spots per poi index: colour code or -1. Index size-1 first. */
    private var spotsA = IntArray(0) { -1 }
    private var spotsB = IntArray(0) { -1 }

    /** Stacked-spot count per poi (next spot lands at size-1-count). */
    var spotsOnA = 0; private set
    var spotsOnB = 0; private set

    /** Set once a poi is fully stacked; the owner of that poi lost. */
    var loser: Player? = null; private set
    val gameOver: Boolean get() = loser != null

    /** Monotonic tick counter (also the flash phase source). */
    var tick = 0L; private set

    init { resetSizes() }

    fun resetSizes() {
        sizeA = sizeA.coerceIn(16, 120)
        sizeB = sizeB.coerceIn(16, 120)
        // reallocate spot arrays at the (possibly new) sizes, keeping counts sane
        val a = IntArray(sizeA) { -1 }
        val b = IntArray(sizeB) { -1 }
        spotsA.copyInto(a, 0, 0, minOf(spotsA.size, sizeA))
        spotsB.copyInto(b, 0, 0, minOf(spotsB.size, sizeB))
        spotsA = a; spotsB = b
        spotsOnA = spotsA.count { it >= 0 }
        spotsOnB = spotsB.count { it >= 0 }
    }

    fun sizeOf(p: Player) = if (p == Player.A) sizeA else sizeB
    fun spotsOf(p: Player) = if (p == Player.A) spotsOnA else spotsOnB
    fun spotsArray(p: Player): IntArray = if (p == Player.A) spotsA else spotsB

    fun reset() {
        travellers.clear()
        spotsA.fill(-1); spotsB.fill(-1)
        spotsOnA = 0; spotsOnB = 0
        loser = null; tick = 0L
    }

    /** Spawn a traveller of [colour] (0..6) at the tip of [owner]'s poi. */
    fun spawn(owner: Player, colour: Int) {
        if (gameOver) return
        if (colour !in 0..6) return
        travellers.add(Traveller(owner, colour, 0))
    }

    fun activeTravellers(): List<Traveller> = travellers.toList()

    /**
     * Advance the world one step: move every traveller one index, resolve
     * same-colour cancellations per poi cell, deposit arrivals as spots,
     * then latch the lose condition.
     */
    fun step() {
        if (gameOver) { tick++; return }
        tick++
        // 1) move
        for (t in travellers) t.pos++
        // 2) arrivals -> spots (journey complete)
        val arrived = travellers.filter { t ->
            val own = sizeOf(t.owner); val opp = sizeOf(t.owner.other())
            t.pos >= own + opp
        }
        for (t in arrived) {
            travellers.remove(t)
            depositSpot(t.owner.other(), t.colour)
        }
        // 3) same-colour cancellation, per poi, per cell
        cancelSameColour()
        // 4) lose latch
        if (spotsOnA >= sizeA) loser = Player.A
        else if (spotsOnB >= sizeB) loser = Player.B
    }

    private fun depositSpot(poiOwner: Player, colour: Int) {
        val arr = spotsArray(poiOwner)
        val n = if (poiOwner == Player.A) spotsOnA else spotsOnB
        if (n >= sizeOf(poiOwner)) return
        arr[n] = colour  // stacks outward from handle (index 0)
        if (poiOwner == Player.A) spotsOnA++ else spotsOnB++
    }

    /**
     * Where is traveller t right now? Returns (poiOwner, cellIndex).
     * Journey pos p: on own poi cell = p (LED1->LEDsize, idx0->size-1);
     * then on opponent poi cell = oppSize-1-(p-ownSize)
     * (LEDsize->LED1, idx size-1->0), stacking at idx0 (LED1/handle end).
     */
    fun locationOf(t: Traveller): Pair<Player, Int> {
        val own = sizeOf(t.owner); val opp = sizeOf(t.owner.other())
        return if (t.pos < own) t.owner to t.pos
        else t.owner.other() to (opp - 1 - (t.pos - own))
    }

    private fun cancelSameColour() {
        if (travellers.size < 2) return
        val dead = mutableSetOf<Traveller>()
        // group by (poi, cell)
        val byCell = HashMap<Pair<Player, Int>, MutableList<Traveller>>()
        for (t in travellers) byCell.getOrPut(locationOf(t)) { mutableListOf() }.add(t)
        for ((_, cell) in byCell) {
            if (cell.size < 2) continue
            // pairwise: a colour appearing >=2 times on this cell cancels ALL
            // travellers of that colour here (odd/even agnostic — the agreed
            // rule is "same colour overlap cancels"). Different colours stay.
            val counts = cell.groupBy { it.colour }
            for ((_, same) in counts) if (same.size >= 2) dead.addAll(same)
        }
        if (dead.isNotEmpty()) travellers.removeAll(dead)
    }

    /**
     * Render poi [poi] (its owner's poi) as ARGB pixels, tip first.
     * Layer order per cell: black < spot < invader (opponent traveller) <
     * defender (owner's own traveller — defender colour overrides).
     * After game over: loser poi flashes red, winner poi flashes green,
     * toggling every 10 ticks (200 ms at 50 steps/s).
     */
    fun frameFor(poi: Player): IntArray {
        val size = sizeOf(poi)
        val frame = IntArray(size) { BLACK }
        val l = loser
        if (l != null) {
            val on = (tick / 10) % 2L == 0L
            val c = if (poi == l) FLASH_RED else FLASH_GREEN
            val v = if (on) c else BLACK
            frame.fill(v)
            return frame
        }
        // spots first
        val spots = spotsArray(poi)
        for (i in 0 until size) if (spots[i] >= 0) frame[i] = COLOUR_ARGB[spots[i]]
        // invaders (opponent travellers on this poi), then defenders on top
        for (t in travellers) {
            val (where, cell) = locationOf(t)
            if (where != poi) continue
            if (t.owner != poi && cell in 0 until size) frame[cell] = COLOUR_ARGB[t.colour]
        }
        for (t in travellers) {
            val (where, cell) = locationOf(t)
            if (where != poi) continue
            if (t.owner == poi && cell in 0 until size) frame[cell] = COLOUR_ARGB[t.colour]
        }
        return frame
    }

    // ---- snapshot (wire format for follower preview) -----------------------
    // "tick|loser|spotsA|spotsB|travellers" where spots are comma-joined colour
    // codes in stack order (handle end first) and travellers are
    // "owner(A/B)colourCodepos" comma-joined. Empty field = "-".
    fun snapshot(): String {
        val l = loser?.name ?: "-"
        val sa = (0 until spotsOnA).joinToString(",") { spotsA[it].toString() }.ifEmpty { "-" }
        val sb = (0 until spotsOnB).joinToString(",") { spotsB[it].toString() }.ifEmpty { "-" }
        val tr = travellers.joinToString(",") { "${it.owner.name}${it.colour}:${it.pos}" }.ifEmpty { "-" }
        return "$tick|$l|$sa|$sb|$tr"
    }

    /** Rebuild state from a [snapshot] (follower preview). Returns false if malformed. */
    fun restore(snap: String): Boolean {
        val p = snap.split("|")
        if (p.size != 5) return false
        val newTick = p[0].toLongOrNull() ?: return false
        val newLoser = when (p[1]) { "-" -> null; "A" -> Player.A; "B" -> Player.B; else -> return false }
        spotsA.fill(-1); spotsB.fill(-1); spotsOnA = 0; spotsOnB = 0
        fun load(field: String, poi: Player) {
            if (field == "-") return
            var n = 0
            for (code in field.split(",")) {
                val c = code.toIntOrNull() ?: continue
                if (c !in 0..6) continue
                val idx = n
                if (idx >= sizeOf(poi)) break
                spotsArray(poi)[idx] = c; n++
            }
            if (poi == Player.A) spotsOnA = n else spotsOnB = n
        }
        load(p[2], Player.A); load(p[3], Player.B)
        travellers.clear()
        if (p[4] != "-") {
            for (tok in p[4].split(",")) {
                val owner = when (tok.getOrNull(0)) { 'A' -> Player.A; 'B' -> Player.B; else -> continue }
                val colon = tok.indexOf(':')
                if (colon < 2) continue
                val colour = tok.substring(1, colon).toIntOrNull() ?: continue
                val pos = tok.substring(colon + 1).toIntOrNull() ?: continue
                if (colour in 0..6) travellers.add(Traveller(owner, colour, pos))
            }
        }
        tick = newTick
        loser = newLoser
        return true
    }
}
