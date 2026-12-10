package za.tomjuggler.smartpoiudpextras

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Zap Game — upgraded.
 *
 * SOLO (unchanged from the original): two squares, tap fires one pixel sweep
 * down that poi at 20 ms/step.
 *
 * 2-PLAYER (shared poi pair, two phones): each player picks main or aux
 * (first to choose wins the tie-break in [ZapNet]). Seven colour buttons
 * CZ? CYMRGBW spawn travellers that advance 1 LED / 20 ms along the owner's
 * poi, then the opponent's poi entering at its tip. Same-colour overlaps
 * cancel; different colours pass through with the defender's colour shown;
 * arrivals stack permanently inward from the handle end; a fully stacked poi
 * loses (red flash vs green flash). The main-poi phone LEADS: it alone
 * renders/sends to the poi (firmware overwrites the whole strip per packet,
 * so two senders would tear). The aux phone sends taps only.
 */
@Composable
fun ZapGameScreen() {
    var mode by remember { mutableStateOf("lobby") } // lobby | solo | duel
    when (mode) {
        "solo" -> SoloZap(onExit = { mode = "lobby" })
        "duel" -> DuelZap(onExit = { mode = "lobby" })
        else -> ZapLobby(
            onSolo = { mode = "solo" },
            onDuel = { mode = "duel" },
        )
    }
}

@Composable
private fun ZapLobby(onSolo: () -> Unit, onDuel: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Zap Game", color = NeonCyan, fontSize = 22.sp)
        Text(
            "Solo: one phone, tap a poi to fire a pixel sweep.\n" +
            "2-Player: two phones share the poi pair. Each picks main or aux " +
            "(first to choose wins), then taps colours CYMRGBW to launch " +
            "travellers down your poi and across your opponent's. Same-colour " +
            "hits cancel; arrivals stack at the handle — fill the opponent's " +
            "poi handle-to-tip and they lose (red flash, you flash green).",
            color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp
        )
        Button(onClick = onSolo, modifier = Modifier.fillMaxWidth()) { Text("Solo Zap") }
        Button(onClick = onDuel, modifier = Modifier.fillMaxWidth()) { Text("2-Player Duel") }
    }
}

// ----------------------------------------------------------------- SOLO ----
// Original Zap Game, preserved behaviour-for-behaviour.

@Composable
private fun SoloZap(onExit: () -> Unit) {
    val scope = rememberCoroutineScope()
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var activePoi by remember { mutableStateOf(0) } // 0=none 1=poi1 2=poi2
    var zapPos by remember { mutableIntStateOf(0) }
    var cycles by remember { mutableIntStateOf(0) }

    val size = PoiState.pixelSize.coerceAtLeast(16)

    // Prime both POIs into UDP mode when the screen opens (LEDs OFF -> UDP mode),
    // otherwise the tap zaps are sent but the POIs aren't listening on 2390.
    LaunchedEffect(Unit) {
        PoiState.primeForStreaming { PoiState.statusText = it }
    }

    fun runZap(poi: Int) {
        activeJob?.cancel()
        activePoi = poi
        activeJob = scope.launch {
            val ip = PoiState.ipAt(poi - 1)
            val zapColor = (if (poi == 1) Color(255, 0, 255) else Color(0, 255, 255)).toArgbInt()
            for (pos in 0 until size) {
                zapPos = pos
                // incremental single-pixel zap: only the pixel at `pos` is lit
                val frame = IntArray(size) { i ->
                    if (i == pos) zapColor else 0xFF000000.toInt()
                }
                launch(Dispatchers.IO) { PoiState.sendFrameTo(listOf(ip), frame, size, 1) }
                delay(20) // matches the original's delay(20)
            }
            cycles++
            activePoi = 0
            zapPos = 0
            PoiState.statusText = "Zap cycle $cycles complete on POI $poi"
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            "Tap a square to zap one full LED cycle on that POI. " +
            "Tap the other square to switch mid-zap.",
            color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp
        )

        Text("Strip size", color = NeonCyan)
        SizeSelector(PoiState.pixelSize) { }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            ZapSquare(
                label = "POI 1\n${PoiState.ipAt(0)}",
                color = Color(255, 0, 255),
                active = activePoi == 1,
                progress = if (activePoi == 1) zapPos.toFloat() / size else 0f,
                modifier = Modifier.weight(1f)
            ) { runZap(1) }

            ZapSquare(
                label = "POI 2\n${PoiState.ipAt(1)}",
                color = Color(0, 255, 255),
                active = activePoi == 2,
                progress = if (activePoi == 2) zapPos.toFloat() / size else 0f,
                modifier = Modifier.weight(1f)
            ) { runZap(2) }
        }

        Button(
            onClick = {
                activeJob?.cancel()
                activePoi = 0
                PoiState.signalStop { PoiState.statusText = it }
            },
            enabled = activePoi != 0,
            colors = ButtonDefaults.buttonColors(containerColor = NeonMagenta)
        ) { Text("STOP") }

        if (cycles > 0) {
            Text("Cycles completed: $cycles", color = NeonYellow, fontSize = 13.sp)
        }
        TextButton(onExit, "← Back")
    }
}

@Composable
private fun ZapSquare(
    label: String,
    color: Color,
    active: Boolean,
    progress: Float,
    modifier: Modifier = Modifier,
    onTap: () -> Unit
) {
    Box(
        modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(18.dp))
            .background(if (active) color.copy(alpha = 0.25f) else Color(0xFF141824))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onTap() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawRoundRect(
                color = color,
                cornerRadius = CornerRadius(40f, 40f),
                style = Stroke(width = if (active) 12f else 5f)
            )
            if (active) {
                drawRect(
                    color = color,
                    topLeft = Offset(0f, size.height * 0.9f),
                    size = Size(size.width * progress, size.height * 0.1f)
                )
            }
        }
        Text(label, color = Color.White, fontSize = 16.sp, lineHeight = 20.sp)
    }
}

@Composable
private fun TextButton(onClick: () -> Unit, label: String) {
    Button(onClick = onClick) { Text(label) }
}

// ----------------------------------------------------------------- DUEL ----

@Composable
private fun DuelZap(onExit: () -> Unit) {
    val scope = rememberCoroutineScope()
    // Polled snapshot of ZapNet state (200 ms) — the net layer is volatile-based.
    var netTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(200); netTick++ } }
    @Suppress("UNUSED_EXPRESSION") netTick
    val role = ZapNet.role
    val myPoi = ZapNet.myPoi
    val peerAlive = ZapNet.peerAlive
    val inSession = ZapNet.active && (role != ZapNet.Role.SEEKING)

    var wantChoice by remember { mutableStateOf(-1) } // -1 none, 0 main, 1 aux
    var searching by remember { mutableStateOf(false) }

    // Leader engine + published frames. Also used (restore-only) on follower.
    val engine = remember { ZapEngine(PoiState.sizeAt(0), PoiState.sizeAt(1)) }
    var frameA by remember { mutableStateOf(IntArray(0)) }
    var frameB by remember { mutableStateOf(IntArray(0)) }
    var tickUi by remember { mutableLongStateOf(0L) }

    // Wire callbacks once per duel screen.
    DisposableEffect(Unit) {
        ZapNet.onSpawn = { code ->
            // main thread (posted by ZapNet). NOTE: read ZapNet.role LIVE here —
            // capturing the composed `role` val froze it at SEEKING and silently
            // dropped every follower spawn (v1 "aux taps do nothing" bug).
            if (ZapNet.role == ZapNet.Role.LEADER) {
                if (code == -1) engine.reset()
                else engine.spawn(ZapEngine.Player.B, code)
            }
        }
        ZapNet.onState = { snap ->
            if (engine.restore(snap)) {
                frameA = engine.frameFor(ZapEngine.Player.A)
                frameB = engine.frameFor(ZapEngine.Player.B)
                tickUi = engine.tick
            }
        }
        ZapNet.onPeerGone = {
            // Do NOT bounce to the lobby: on flaky 2.4 GHz a few lost heartbeats
            // must not destroy a live game. ZapNet re-enters SEEKING internally
            // and re-pairs automatically when the peer reappears.
            PoiState.statusText = "Opponent link lost — waiting for them to return…"
        }
        onDispose {
            ZapNet.onSpawn = null; ZapNet.onState = null
            ZapNet.onPeerGone = null; ZapNet.onPeerFound = null
            val wasLeader = ZapNet.role == ZapNet.Role.LEADER
            ZapNet.stop()
            if (wasLeader) PoiState.signalStop { }
            searching = false
        }
    }

    // Leader simulation loop: sole renderer to both poi. Started ONCE per duel
    // session (keyed on session start, not on polled role flips) so a transient
    // role/status blip never resets the engine or re-primes the poi (v1 bug:
    // "stacks once then everything resets to disconnected").
    val leaderSessionKey: Any? = if (role == ZapNet.Role.LEADER) "leader-${ZapNet.startedAtMs}" else null
    LaunchedEffect(leaderSessionKey) {
        if (leaderSessionKey == null) return@LaunchedEffect
        engine.sizeA = PoiState.sizeAt(0)
        engine.sizeB = PoiState.sizeAt(1)
        engine.resetSizes()
        engine.reset()
        // Duel frames are small and bursty over flaky 2.4 GHz: never let the TCP
        // presence probe veto aux frames — send unconditionally.
        PoiState.presenceSkipDisabled = true
        frameA = engine.frameFor(ZapEngine.Player.A)
        frameB = engine.frameFor(ZapEngine.Player.B)
        PoiState.primeForStreaming { PoiState.statusText = it }
        var lastSentA: IntArray? = null
        var lastSentB: IntArray? = null
        var sinceState = 0L
        try {
            while (true) {
                engine.step()
                val fa = engine.frameFor(ZapEngine.Player.A)
                val fb = engine.frameFor(ZapEngine.Player.B)
                frameA = fa; frameB = fb; tickUi = engine.tick
                val ipA = PoiState.ipAt(0); val ipB = PoiState.ipAt(1)
                // Send only when changed: idle/searching poi stay silent on the
                // congested 2.4 GHz cell instead of 100 pkt/s of black frames.
                if (lastSentA == null || !fa.contentEquals(lastSentA)) {
                    lastSentA = fa
                    launch(Dispatchers.IO) { if (ipA.isNotBlank()) PoiState.sendFrameTo(listOf(ipA), fa, fa.size, 1) }
                }
                if (lastSentB == null || !fb.contentEquals(lastSentB)) {
                    lastSentB = fb
                    launch(Dispatchers.IO) { if (ipB.isNotBlank()) PoiState.sendFrameTo(listOf(ipB), fb, fb.size, 1) }
                }
                sinceState++
                if (sinceState >= 5) { sinceState = 0; ZapNet.sendState(engine.snapshot()) }
                delay(20) // original zap speed: 1 LED per 20 ms
            }
        } finally {
            PoiState.presenceSkipDisabled = false
        }
    }

    fun tapColour(colour: Int) {
        when (ZapNet.role) {
            ZapNet.Role.LEADER -> engine.spawn(ZapEngine.Player.A, colour)
            ZapNet.Role.FOLLOWER -> ZapNet.sendSpawn(colour)
            ZapNet.Role.SEEKING -> { /* not in a game yet */ }
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Zap Duel — 2 Player", color = NeonCyan, fontSize = 20.sp)

        if (!inSession) {
            Text(
                if (searching) "Searching for the other phone on the poi WiFi…" else
                "Both phones must be on the poi network (main poi's WiFi). " +
                "Pick your poi — first to choose wins it; the other player " +
                "gets the remaining poi. Main owner leads (sends to both poi).",
                color = Color.White.copy(alpha = 0.75f), fontSize = 14.sp
            )
            var want by remember { mutableStateOf(0) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { want = 0 }) { Text(if (want == 0) "● Main poi" else "Main poi") }
                Button(onClick = { want = 1 }) { Text(if (want == 1) "● Aux poi" else "Aux poi") }
            }
            Text("Main: ${PoiState.ipAt(0)}    Aux: ${PoiState.ipAt(1)}",
                color = Color.White.copy(alpha = 0.5f), fontSize = 12.sp)
            Button(
                onClick = {
                    wantChoice = want
                    searching = true
                    ZapNet.start(want)
                    PoiState.statusText = "Duel: looking for opponent…"
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (searching) "Searching… (tap to re-choose)" else "Find opponent with ${if (want == 0) "Main" else "Aux"}") }
            if (searching) {
                Button(onClick = { searching = false; ZapNet.stop() }) { Text("Cancel search") }
            }
            TextButton(onExit, "← Back")
        } else {
            val myName = if (myPoi == 0) "Main (Player A)" else "Aux (Player B)"
            Text(
                "You: $myName · ${if (role == ZapNet.Role.LEADER) "LEADER — you drive both poi" else "FOLLOWER — taps go to leader"}",
                color = Color.White, fontSize = 14.sp
            )

            // Live strip previews (tip at left). frameA = main poi, frameB = aux.
            StripPreview("Main poi (LED1→60 own leg / 60→1 invader leg)  ·  stacked ${engine.spotsOf(ZapEngine.Player.A)}/${engine.sizeOf(ZapEngine.Player.A)}", frameA)
            StripPreview("Aux poi (LED1→60 own leg / 60→1 invader leg)  ·  stacked ${engine.spotsOf(ZapEngine.Player.B)}/${engine.sizeOf(ZapEngine.Player.B)}", frameB)

            val loser = engine.loser
            if (loser != null) {
                val youWon = (loser == ZapEngine.Player.A) != (myPoi == 0)
                Text(
                    if (youWon) "YOU WIN — opponent's poi filled!" else "YOU LOSE — your poi filled!",
                    color = if (youWon) Color(0xFF00FF00) else Color(0xFFFF2222), fontSize = 18.sp
                )
            }
            @Suppress("UNUSED_EXPRESSION") tickUi

            Text("Tap a colour to launch a traveller from your tip", color = NeonCyan, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (c in 0..6) {
                    ColourButton(ZapEngine.COLOUR_ARGB[c], ZapEngine.COLOUR_NAMES[c][0].toString()) { tapColour(c) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = {
                    if (ZapNet.role == ZapNet.Role.LEADER) {
                        engine.reset()
                        ZapNet.sendState(engine.snapshot())
                    } else ZapNet.sendReset()
                }) { Text("Reset game") }
                Button(
                    onClick = {
                        val wasLeader = ZapNet.role == ZapNet.Role.LEADER
                        ZapNet.stop()
                        if (wasLeader) PoiState.signalStop { }
                        searching = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = NeonMagenta)
                ) { Text("Leave duel") }
            }
            TextButton(onExit, "← Back (leaves duel)")
        }
    }
}

@Composable
private fun ColourButton(argb: Int, label: String, onTap: () -> Unit) {
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(argb))
            .border(2.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onTap() },
        contentAlignment = Alignment.Center
    ) {
        // dark letter on light colours, white on dark ones
        val lum = (0.299 * ((argb shr 16) and 0xFF) + 0.587 * ((argb shr 8) and 0xFF) + 0.114 * (argb and 0xFF))
        Text(label, color = if (lum > 140) Color.Black else Color.White, fontSize = 18.sp)
    }
}

@Composable
private fun StripPreview(label: String, frame: IntArray) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(18.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF0A0A0A))
        ) {
            if (frame.isNotEmpty()) {
                val w = size.width / frame.size
                for (i in frame.indices) {
                    drawRect(Color(frame[i]), topLeft = Offset(i * w, 0f), size = Size(w.toFloat(), size.height))
                }
            }
        }
    }
}
