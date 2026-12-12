package com.tkdpulse.host

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class TkdScoringServer(
    private val context: Context,
    val port: Int = 8080,
    val discoveryPort: Int = 45454
) {
    private var serverSocket: ServerSocket? = null
    private var running = false
    private val executor = Executors.newCachedThreadPool()
    private var ticker: ScheduledExecutorService? = null
    private var udpBroadcaster: ScheduledExecutorService? = null

    private val wsClients = CopyOnWriteArrayList<WsClient>()
    private val mats = ConcurrentHashMap<String, MatState>()

    data class WsClient(
        val socket: Socket,
        val output: OutputStream,
        @Volatile var matId: String = "mat1",
        @Volatile var role: String = "display",
        @Volatile var judgeId: String? = null
    ) {
        val writeLock = Any()
    }

    data class PendingVote(
        val judgeId: String,
        val side: String,
        val points: Int,
        val label: String,
        val ts: Long
    )

    data class AthleteState(
        var name: String,
        var club: String,
        var score: Int = 0,
        var gamJeom: Int = 0,
        var roundsWon: Int = 0,
        var ivrQuota: Int = 1,
        val strikes: MutableMap<Int, Int> = mutableMapOf(1 to 0, 2 to 0, 3 to 0, 4 to 0, 5 to 0, 6 to 0)
    ) {
        fun turningPoints(): Int =
            (strikes[4] ?: 0) * 4 + (strikes[5] ?: 0) * 5 + (strikes[6] ?: 0) * 6

        fun resetForNewRound() {
            score = 0
            gamJeom = 0
            strikes.keys.forEach { strikes[it] = 0 }
        }

        fun resetFull() {
            resetForNewRound()
            roundsWon = 0
            ivrQuota = 1
        }

        fun toJson(): JSONObject {
            val sObj = JSONObject()
            strikes.forEach { (k, v) -> sObj.put(k.toString(), v) }
            return JSONObject()
                .put("name", name)
                .put("club", club)
                .put("score", score)
                .put("gamJeom", gamJeom)
                .put("roundsWon", roundsWon)
                .put("ivrQuota", ivrQuota)
                .put("turningPoints", turningPoints())
                .put("strikes", sObj)
        }
    }

    data class PoomsaeJudgeScore(
        val judgeId: String,
        val accuracyTenths: Int,
        val presentationTenths: Int,
        val submittedAt: String
    )

    data class MatState(
        val matId: String,
        var discipline: String = "kyorugi",
        var matchNumber: String = "M-101",
        var division: String = "Senior -68kg",
        var bestOf3: Boolean = true,
        var roundDuration: Int = 120,
        var restDuration: Int = 60,
        var kyeshiDuration: Int = 60,
        var consensusRequired: Int = 2,
        var consensusWindowMs: Int = 1000,
        var maxGamJeom: Int = 5,
        var pointGap: Int = 12,
        var advanceHeadPoints: Int = 6,
        var overlayTheme: String = "olympic",
        var chromaKey: Boolean = false,
        var blue: AthleteState = AthleteState("CHUNG (BLUE)", "DOJANG A"),
        var red: AthleteState = AthleteState("HONG (RED)", "DOJANG B"),
        var round: Int = 1,
        var maxRounds: Int = 3,
        var phase: String = "ready",
        var timeLeft: Int = 120,
        var kyeshiTimeLeft: Int = 60,
        var winner: String? = null,
        var winMethod: String = "",
        var ivrActive: Boolean = false,
        var ivrSide: String = "",
        var poomsaeAthlete: String = "ATHLETE 1",
        var poomsaeClub: String = "DOJANG A",
        var poomsaeForm: String = "Taegeuk 8 Jang",
        var poomsaeReveal: Boolean = false,
        val poomsaeScores: MutableMap<String, PoomsaeJudgeScore> = mutableMapOf(),
        val poomsaeLeaderboard: MutableList<JSONObject> = mutableListOf(),
        val queue: MutableList<JSONObject> = mutableListOf(),
        val eventLog: MutableList<JSONObject> = mutableListOf(),
        val completedMatches: MutableList<JSONObject> = mutableListOf(),
        val pendingVotes: MutableList<PendingVote> = mutableListOf(),
        val connectedReferees: MutableMap<String, JSONObject> = mutableMapOf(),
        val recentJudgePings: MutableMap<String, JSONObject> = mutableMapOf(),
        val undoStack: MutableList<JSONObject> = mutableListOf()
    ) {
        init {
            queue.add(
                JSONObject()
                    .put("id", "q1")
                    .put("matchNumber", "M-102")
                    .put("division", "Junior -55kg")
                    .put("blueName", "Arjun K.")
                    .put("blueClub", "Trichy TKD")
                    .put("redName", "Vikram S.")
                    .put("redClub", "Chennai Tigers")
            )
            queue.add(
                JSONObject()
                    .put("id", "q2")
                    .put("matchNumber", "M-103")
                    .put("division", "Cadet -49kg")
                    .put("blueName", "Priya R.")
                    .put("blueClub", "Madurai Hawks")
                    .put("redName", "Ananya M.")
                    .put("redClub", "Coimbatore Lions")
            )
        }
    }

    init {
        listOf("mat1", "mat2", "mat3", "mat4").forEach { mats[it] = MatState(it) }
    }

    fun getPrimaryLocalIp(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            var fallback: String? = null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (iface.name.startsWith("wlan") || iface.name.startsWith("ap") || iface.name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            if (fallback != null) return fallback
        } catch (_: Exception) {
        }
        return "127.0.0.1"
    }

    fun start() {
        if (running) return
        running = true
        serverSocket = ServerSocket(port)

        // Accept HTTP + WebSocket connections
        executor.execute {
            while (running) {
                try {
                    val clientSocket = serverSocket?.accept() ?: break
                    clientSocket.tcpNoDelay = true
                    executor.execute { handleConnection(clientSocket) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }

        // Master 1-second match clock
        ticker = Executors.newSingleThreadScheduledExecutor()
        ticker?.scheduleAtFixedRate({ tickAllMats() }, 1, 1, TimeUnit.SECONDS)

        // UDP LAN Auto-Discovery Beacon for Referee APKs (port 45454)
        udpBroadcaster = Executors.newSingleThreadScheduledExecutor()
        udpBroadcaster?.scheduleAtFixedRate({ broadcastDiscoveryBeacon() }, 0, 1500, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        ticker?.shutdownNow()
        udpBroadcaster?.shutdownNow()
        wsClients.forEach { try { it.socket.close() } catch (_: Exception) {} }
        wsClients.clear()
    }

    private fun broadcastDiscoveryBeacon() {
        try {
            val ip = getPrimaryLocalIp()
            if (ip == "127.0.0.1") return
            val payload = JSONObject()
                .put("app", "TKD_PULSE_PRO")
                .put("hostName", android.os.Build.MODEL ?: "TKD Scoring Host")
                .put("ip", ip)
                .put("port", port)
                .put("mats", 4)
                .toString()
                .toByteArray(Charsets.UTF_8)
            DatagramSocket().use { ds ->
                ds.broadcast = true
                val packet = DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), discoveryPort)
                ds.send(packet)
            }
        } catch (_: Exception) {
        }
    }

    private fun getMat(matId: String?): MatState {
        val key = (matId ?: "mat1").lowercase(Locale.US)
        return mats.getOrPut(key) { MatState(key) }
    }

    private fun formatClock(sec: Int): String {
        val s = max(0, sec)
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    private fun wallTime(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun logEvent(mat: MatState, type: String, text: String) {
        val entry = JSONObject()
            .put("wallTime", wallTime())
            .put("round", mat.round)
            .put("matchClock", formatClock(mat.timeLeft))
            .put("type", type)
            .put("text", text)
        mat.eventLog.add(0, entry)
        if (mat.eventLog.size > 200) mat.eventLog.removeAt(mat.eventLog.lastIndex)
    }

    private fun pushUndo(mat: MatState) {
        val snap = JSONObject()
            .put("blue", mat.blue.toJson())
            .put("red", mat.red.toJson())
            .put("round", mat.round)
            .put("phase", mat.phase)
            .put("winner", mat.winner ?: JSONObject.NULL)
            .put("winMethod", mat.winMethod)
        mat.undoStack.add(snap)
        if (mat.undoStack.size > 30) mat.undoStack.removeAt(0)
    }

    private fun restoreAthlete(target: AthleteState, src: JSONObject) {
        target.name = src.optString("name", target.name)
        target.club = src.optString("club", target.club)
        target.score = src.optInt("score", 0)
        target.gamJeom = src.optInt("gamJeom", 0)
        target.roundsWon = src.optInt("roundsWon", 0)
        target.ivrQuota = src.optInt("ivrQuota", 1)
        val st = src.optJSONObject("strikes")
        if (st != null) {
            listOf(1, 2, 3, 4, 5, 6).forEach { k -> target.strikes[k] = st.optInt(k.toString(), 0) }
        }
    }

    private fun serializeState(mat: MatState, signal: JSONObject? = null): String {
        val refsObj = JSONObject()
        mat.connectedReferees.forEach { (k, v) -> refsObj.put(k, v) }

        val pingsObj = JSONObject()
        mat.recentJudgePings.forEach { (k, v) -> pingsObj.put(k, v) }

        val pScoresObj = JSONObject()
        mat.poomsaeScores.forEach { (k, v) ->
            pScoresObj.put(
                k,
                JSONObject()
                    .put("judgeId", v.judgeId)
                    .put("accuracy", v.accuracyTenths / 10.0)
                    .put("presentation", v.presentationTenths / 10.0)
                    .put("total", (v.accuracyTenths + v.presentationTenths) / 10.0)
                    .put("submittedAt", v.submittedAt)
            )
        }

        val matJson = JSONObject()
            .put("matId", mat.matId)
            .put("discipline", mat.discipline)
            .put("matchNumber", mat.matchNumber)
            .put("division", mat.division)
            .put(
                "settings",
                JSONObject()
                    .put("bestOf3", mat.bestOf3)
                    .put("roundDuration", mat.roundDuration)
                    .put("restDuration", mat.restDuration)
                    .put("kyeshiDuration", mat.kyeshiDuration)
                    .put("consensusRequired", mat.consensusRequired)
                    .put("consensusWindowMs", mat.consensusWindowMs)
                    .put("maxGamJeom", mat.maxGamJeom)
                    .put("pointGap", mat.pointGap)
                    .put("advanceHeadPoints", mat.advanceHeadPoints)
                    .put("overlayTheme", mat.overlayTheme)
                    .put("chromaKey", mat.chromaKey)
            )
            .put("blue", mat.blue.toJson())
            .put("red", mat.red.toJson())
            .put("round", mat.round)
            .put("maxRounds", mat.maxRounds)
            .put("phase", mat.phase)
            .put("timeLeft", mat.timeLeft)
            .put("kyeshiTimeLeft", mat.kyeshiTimeLeft)
            .put("winner", mat.winner ?: JSONObject.NULL)
            .put("winMethod", mat.winMethod)
            .put("ivrActive", mat.ivrActive)
            .put("ivrSide", mat.ivrSide)
            .put(
                "poomsae",
                JSONObject()
                    .put("athleteName", mat.poomsaeAthlete)
                    .put("club", mat.poomsaeClub)
                    .put("poomsaeName", mat.poomsaeForm)
                    .put("revealScores", mat.poomsaeReveal)
                    .put("judgeScores", pScoresObj)
                    .put("leaderboard", JSONArray(mat.poomsaeLeaderboard))
            )
            .put("queue", JSONArray(mat.queue))
            .put("eventLog", JSONArray(mat.eventLog.take(60)))
            .put("completedMatches", JSONArray(mat.completedMatches.take(30)))
            .put("connectedReferees", refsObj)
            .put("recentJudgePings", pingsObj)

        val root = JSONObject()
            .put("type", "state")
            .put(
                "serverInfo",
                JSONObject()
                    .put("primaryIp", getPrimaryLocalIp())
                    .put("port", port)
            )
            .put("mat", matJson)
        if (signal != null) root.put("signal", signal)
        return root.toString()
    }

    private fun broadcastState(mat: MatState, signal: JSONObject? = null) {
        val text = serializeState(mat, signal)
        val frame = encodeWsTextFrame(text)
        for (c in wsClients) {
            if (c.matId == mat.matId) {
                try {
                    synchronized(c.writeLock) {
                        c.output.write(frame)
                        c.output.flush()
                    }
                } catch (_: Exception) {
                    cleanupClient(c)
                }
            }
        }
    }

    private fun sendToClient(client: WsClient, jsonStr: String) {
        try {
            val frame = encodeWsTextFrame(jsonStr)
            synchronized(client.writeLock) {
                client.output.write(frame)
                client.output.flush()
            }
        } catch (_: Exception) {
            cleanupClient(client)
        }
    }

    private fun tickAllMats() {
        val now = System.currentTimeMillis()
        for (mat in mats.values) {
            synchronized(mat) {
                var changed = false
                val staleKeys = mat.recentJudgePings.entries
                    .filter { now - it.value.optLong("ts", 0L) > 1800L }
                    .map { it.key }
                if (staleKeys.isNotEmpty()) {
                    staleKeys.forEach { mat.recentJudgePings.remove(it) }
                    changed = true
                }

                if (mat.discipline == "kyorugi") {
                    when (mat.phase) {
                        "fighting", "golden" -> {
                            if (mat.timeLeft > 0) {
                                mat.timeLeft -= 1
                                changed = true
                                var sig: JSONObject? = null
                                if (mat.timeLeft in 1..10) sig = JSONObject().put("sound", "tick")
                                if (mat.timeLeft == 0) {
                                    handleRoundClockZero(mat)
                                    return@synchronized
                                }
                                broadcastState(mat, sig)
                                return@synchronized
                            }
                        }
                        "rest" -> {
                            if (mat.timeLeft > 0) {
                                mat.timeLeft -= 1
                                changed = true
                                if (mat.timeLeft == 0) {
                                    advanceToNextRound(mat)
                                    return@synchronized
                                }
                                broadcastState(mat)
                                return@synchronized
                            }
                        }
                        "kyeshi" -> {
                            if (mat.kyeshiTimeLeft > 0) {
                                mat.kyeshiTimeLeft -= 1
                                changed = true
                                if (mat.kyeshiTimeLeft == 0) {
                                    mat.phase = "paused"
                                    logEvent(mat, "kyeshi", "Kyeshi medical timeout ended")
                                    broadcastState(mat, JSONObject().put("sound", "buzzer"))
                                    return@synchronized
                                }
                                broadcastState(mat)
                                return@synchronized
                            }
                        }
                    }
                }
                if (changed) broadcastState(mat)
            }
        }
    }

    private fun resolveWtTieBreaker(mat: MatState): Pair<String?, String> {
        // 1. Most points scored by turning/spinning techniques
        val bTurn = mat.blue.turningPoints()
        val rTurn = mat.red.turningPoints()
        if (bTurn != rTurn) {
            return if (bTurn > rTurn) "blue" to "PTF (Tie-Break: Turning Pts $bTurn-$rTurn)"
            else "red" to "PTF (Tie-Break: Turning Pts $rTurn-$bTurn)"
        }
        // 2. Higher value techniques in descending order (6 -> 5 -> 4 -> 3 -> 2 -> 1)
        for (pt in listOf(6, 5, 4, 3, 2, 1)) {
            val bc = mat.blue.strikes[pt] ?: 0
            val rc = mat.red.strikes[pt] ?: 0
            if (bc != rc) {
                return if (bc > rc) "blue" to "PTF (Tie-Break: More +${pt} Strikes)"
                else "red" to "PTF (Tie-Break: More +${pt} Strikes)"
            }
        }
        // 3. Fewer Gam-Jeoms
        if (mat.blue.gamJeom != mat.red.gamJeom) {
            return if (mat.blue.gamJeom < mat.red.gamJeom) "blue" to "PTF (Tie-Break: Fewer Gam-Jeom)"
            else "red" to "PTF (Tie-Break: Fewer Gam-Jeom)"
        }
        return null to "TIED"
    }

    private fun handleRoundClockZero(mat: MatState) {
        if (mat.phase == "golden") {
            mat.phase = "paused"
            logEvent(mat, "tie", "Golden Point ended tied — award Superiority (SUP)")
            broadcastState(mat, JSONObject().put("sound", "buzzer"))
            return
        }
        if (mat.bestOf3) {
            if (mat.blue.score > mat.red.score) {
                awardRoundWin(mat, "blue", "PTF")
            } else if (mat.red.score > mat.blue.score) {
                awardRoundWin(mat, "red", "PTF")
            } else {
                val (tbWinner, tbReason) = resolveWtTieBreaker(mat)
                if (tbWinner != null) {
                    awardRoundWin(mat, tbWinner, tbReason)
                } else {
                    mat.phase = "paused"
                    logEvent(mat, "tie", "Round ${mat.round} completely tied — select SUP winner")
                    broadcastState(mat, JSONObject().put("sound", "buzzer"))
                }
            }
        } else {
            if (mat.round >= mat.maxRounds) {
                if (mat.blue.score > mat.red.score) finishMatch(mat, "blue", "PTF")
                else if (mat.red.score > mat.blue.score) finishMatch(mat, "red", "PTF")
                else {
                    mat.phase = "paused"
                    logEvent(mat, "tie", "Cumulative match tied — start Golden Point")
                    broadcastState(mat, JSONObject().put("sound", "buzzer"))
                }
            } else {
                mat.phase = "rest"
                mat.timeLeft = mat.restDuration
                logEvent(mat, "round_end", "End of Round ${mat.round}")
                broadcastState(mat, JSONObject().put("sound", "round_end"))
            }
        }
    }

    private fun advanceToNextRound(mat: MatState) {
        mat.round += 1
        if (mat.bestOf3) {
            mat.blue.resetForNewRound()
            mat.red.resetForNewRound()
        }
        mat.timeLeft = mat.roundDuration
        mat.phase = "ready"
        logEvent(mat, "round_ready", "Round ${mat.round} Ready")
        broadcastState(mat, JSONObject().put("sound", "buzzer"))
    }

    private fun checkAutoWinRules(mat: MatState) {
        if (mat.phase == "finished") return
        if (mat.blue.gamJeom >= mat.maxGamJeom) {
            awardRoundWin(mat, "red", "PUN (${mat.maxGamJeom} Gam-Jeom)")
            return
        }
        if (mat.red.gamJeom >= mat.maxGamJeom) {
            awardRoundWin(mat, "blue", "PUN (${mat.maxGamJeom} Gam-Jeom)")
            return
        }
        if (mat.phase == "golden") {
            if (mat.blue.score > mat.red.score) { finishMatch(mat, "blue", "GDP (Golden Point)"); return }
            if (mat.red.score > mat.blue.score) { finishMatch(mat, "red", "GDP (Golden Point)"); return }
        }
        if (mat.pointGap > 0 && (mat.phase == "fighting" || mat.phase == "paused")) {
            val diff = mat.blue.score - mat.red.score
            if (diff >= mat.pointGap) { awardRoundWin(mat, "blue", "PTG (+${mat.pointGap} Gap)"); return }
            if (diff <= -mat.pointGap) { awardRoundWin(mat, "red", "PTG (+${mat.pointGap} Gap)"); return }
        }
    }

    private fun awardRoundWin(mat: MatState, side: String, method: String) {
        if (!mat.bestOf3 && (method.startsWith("PUN") || method.startsWith("PTG"))) {
            finishMatch(mat, side, method)
            return
        }
        if (side == "blue") mat.blue.roundsWon += 1 else mat.red.roundsWon += 1
        logEvent(mat, "round_win", "Round ${mat.round} won by ${side.uppercase(Locale.US)} ($method)")

        if (mat.bestOf3 && (mat.blue.roundsWon >= 2 || mat.red.roundsWon >= 2)) {
            val w = if (mat.blue.roundsWon >= 2) "blue" else "red"
            finishMatch(mat, w, "$method (${mat.blue.roundsWon}-${mat.red.roundsWon})")
            return
        }
        if (mat.round >= mat.maxRounds) {
            when {
                mat.blue.roundsWon > mat.red.roundsWon -> finishMatch(mat, "blue", "PTF (Rounds)")
                mat.red.roundsWon > mat.blue.roundsWon -> finishMatch(mat, "red", "PTF (Rounds)")
                else -> {
                    mat.phase = "paused"
                    logEvent(mat, "tie", "Match tied on rounds — start Golden Point or select SUP")
                    broadcastState(mat, JSONObject().put("sound", "buzzer"))
                }
            }
            return
        }
        mat.phase = "rest"
        mat.timeLeft = mat.restDuration
        broadcastState(mat, JSONObject().put("sound", "round_end"))
    }

    private fun finishMatch(mat: MatState, winnerSide: String, method: String) {
        mat.phase = "finished"
        mat.winner = winnerSide
        mat.winMethod = method
        val wObj = if (winnerSide == "blue") mat.blue else mat.red
        logEvent(mat, "match_end", "OFFICIAL WINNER: ${wObj.name} (${winnerSide.uppercase(Locale.US)}) via $method")
        val rec = JSONObject()
            .put("completedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            .put("matId", mat.matId)
            .put("matchNumber", mat.matchNumber)
            .put("division", mat.division)
            .put("blueName", mat.blue.name)
            .put("blueClub", mat.blue.club)
            .put("blueRounds", mat.blue.roundsWon)
            .put("blueScore", mat.blue.score)
            .put("blueGJ", mat.blue.gamJeom)
            .put("redName", mat.red.name)
            .put("redClub", mat.red.club)
            .put("redRounds", mat.red.roundsWon)
            .put("redScore", mat.red.score)
            .put("redGJ", mat.red.gamJeom)
            .put("winnerName", wObj.name)
            .put("winMethod", method)
        mat.completedMatches.add(0, rec)
        broadcastState(mat, JSONObject().put("sound", "match_end"))
    }

    private fun awardPoints(mat: MatState, side: String, points: Int, sourceLabel: String) {
        pushUndo(mat)
        val target = if (side == "blue") mat.blue else mat.red
        target.score = max(0, target.score + points)
        if (points in 1..6) {
            target.strikes[points] = (target.strikes[points] ?: 0) + 1
        }
        logEvent(mat, "score", "${side.uppercase(Locale.US)} ${if (points > 0) "+" else ""}$points ($sourceLabel)")
        checkAutoWinRules(mat)
        val sig = JSONObject()
            .put("sound", if (points > 0) "point" else JSONObject.NULL)
            .put("confirmedSide", side)
            .put("confirmedPoints", points)
        broadcastState(mat, sig)
    }

    private fun handleRefereeVote(mat: MatState, judgeId: String, side: String, points: Int, label: String, sender: WsClient) {
        val now = System.currentTimeMillis()
        mat.recentJudgePings[judgeId] = JSONObject()
            .put("side", side)
            .put("points", points)
            .put("label", label)
            .put("ts", now)

        if (mat.phase != "fighting" && mat.phase != "golden") {
            logEvent(mat, "judge_ignored", "J$judgeId tapped ${side.uppercase(Locale.US)} +$points (Clock stopped)")
            sendToClient(
                sender,
                JSONObject()
                    .put("type", "vote_feedback")
                    .put("status", "clock_stopped")
                    .put("message", "CLOCK STOPPED")
                    .toString()
            )
            broadcastState(mat)
            return
        }

        val winMs = mat.consensusWindowMs.toLong()
        val req = mat.consensusRequired
        mat.pendingVotes.removeAll { now - it.ts > winMs }
        val idx = mat.pendingVotes.indexOfFirst { it.judgeId == judgeId && it.side == side && it.points == points }
        if (idx >= 0) {
            mat.pendingVotes[idx] = PendingVote(judgeId, side, points, label, now)
        } else {
            mat.pendingVotes.add(PendingVote(judgeId, side, points, label, now))
        }

        val matchingJudges = mat.pendingVotes
            .filter { it.side == side && it.points == points }
            .map { it.judgeId }
            .distinct()

        if (matchingJudges.size >= req) {
            mat.pendingVotes.removeAll { it.side == side && it.points == points }
            val jList = matchingJudges.joinToString("+") { "J$it" }
            awardPoints(mat, side, points, "$label [$jList]")
            // Notify all referees on mat that point was confirmed!
            val fb = JSONObject()
                .put("type", "vote_feedback")
                .put("status", "confirmed")
                .put("side", side)
                .put("points", points)
                .put("message", "CONFIRMED ${side.uppercase(Locale.US)} +$points!")
                .toString()
            wsClients.filter { it.matId == mat.matId && it.role == "referee" }.forEach { sendToClient(it, fb) }
        } else {
            logEvent(mat, "judge_tap", "J$judgeId signaled ${side.uppercase(Locale.US)} +$points (${matchingJudges.size}/$req)")
            sendToClient(
                sender,
                JSONObject()
                    .put("type", "vote_feedback")
                    .put("status", "pending")
                    .put("message", "PENDING (${matchingJudges.size}/$req)")
                    .toString()
            )
            broadcastState(mat)
        }
    }

    private fun handleWsMessage(client: WsClient, raw: String) {
        try {
            val msg = JSONObject(raw)
            val mat = getMat(msg.optString("matId", client.matId))
            synchronized(mat) {
                when (msg.optString("action")) {
                    "register" -> {
                        val oldMat = getMat(client.matId)
                        if (client.role == "referee" && client.judgeId != null && oldMat.matId != mat.matId) {
                            oldMat.connectedReferees.remove(client.judgeId)
                            broadcastState(oldMat)
                        }
                        client.matId = mat.matId
                        client.role = msg.optString("role", "display")
                        client.judgeId = if (msg.has("judgeId") && !msg.isNull("judgeId")) msg.optString("judgeId") else null
                        if (client.role == "referee" && !client.judgeId.isNullOrBlank()) {
                            mat.connectedReferees[client.judgeId!!] = JSONObject()
                                .put("judgeId", client.judgeId)
                                .put("name", msg.optString("name", "Judge ${client.judgeId}"))
                                .put("latencyMs", 8)
                            logEvent(mat, "system", "Referee Phone J${client.judgeId} connected over Wi-Fi")
                            broadcastState(mat)
                        } else {
                            sendToClient(client, serializeState(mat))
                        }
                    }

                    "ping" -> {
                        val lat = msg.optInt("latencyMs", 8)
                        if (client.role == "referee" && client.judgeId != null) {
                            mat.connectedReferees[client.judgeId]?.put("latencyMs", lat)
                        }
                        sendToClient(client, JSONObject().put("type", "pong").put("ts", msg.optLong("ts", 0L)).toString())
                    }

                    "ping_all_phones" -> {
                        val pingMsg = JSONObject().put("type", "test_buzz").put("message", "JURY PING TEST").toString()
                        wsClients.filter { it.matId == mat.matId && it.role == "referee" }.forEach { sendToClient(it, pingMsg) }
                        logEvent(mat, "system", "Sent vibration ping test to all connected referee phones")
                        broadcastState(mat)
                    }

                    "referee_vote" -> {
                        val jid = msg.optString("judgeId", client.judgeId ?: "1")
                        handleRefereeVote(
                            mat,
                            jid,
                            msg.optString("side", "blue"),
                            msg.optInt("points", 1),
                            msg.optString("label", "Strike"),
                            client
                        )
                    }

                    "set_discipline" -> {
                        mat.discipline = if (msg.optString("discipline") == "poomsae") "poomsae" else "kyorugi"
                        logEvent(mat, "system", "Switched ${mat.matId.uppercase(Locale.US)} to ${mat.discipline.uppercase(Locale.US)}")
                        broadcastState(mat)
                    }

                    "timer_control" -> {
                        when (msg.optString("command")) {
                            "start" -> {
                                if (mat.phase in listOf("ready", "paused", "kyeshi")) {
                                    mat.phase = "fighting"
                                    logEvent(mat, "clock", "Round ${mat.round} started")
                                    broadcastState(mat, JSONObject().put("sound", "start"))
                                }
                            }
                            "pause" -> {
                                if (mat.phase in listOf("fighting", "golden", "rest")) {
                                    mat.phase = "paused"
                                    logEvent(mat, "clock", "Clock paused")
                                    broadcastState(mat)
                                }
                            }
                            "kyeshi" -> {
                                mat.phase = "kyeshi"
                                mat.kyeshiTimeLeft = mat.kyeshiDuration
                                logEvent(mat, "kyeshi", "Kyeshi Medical Timeout started (1:00)")
                                broadcastState(mat, JSONObject().put("sound", "penalty"))
                            }
                            "skip_rest" -> {
                                if (mat.phase == "rest" || mat.phase == "paused") advanceToNextRound(mat)
                            }
                            "golden_point" -> {
                                mat.blue.score = 0
                                mat.red.score = 0
                                mat.timeLeft = 60
                                mat.phase = "golden"
                                logEvent(mat, "clock", "Golden Point Sudden Death started")
                                broadcastState(mat, JSONObject().put("sound", "start"))
                            }
                            "adjust_time" -> {
                                mat.timeLeft = max(0, mat.timeLeft + msg.optInt("delta", 0))
                                broadcastState(mat)
                            }
                        }
                    }

                    "manual_score" -> {
                        awardPoints(mat, msg.optString("side", "blue"), msg.optInt("points", 1), "Jury Override")
                    }

                    "gamjeom" -> {
                        pushUndo(mat)
                        val side = msg.optString("side", "blue")
                        val delta = msg.optInt("delta", 1)
                        val actor = if (side == "blue") mat.blue else mat.red
                        val opp = if (side == "blue") mat.red else mat.blue
                        if (delta > 0) {
                            actor.gamJeom += 1
                            opp.score += 1
                            logEvent(mat, "gamjeom", "Gam-Jeom to ${side.uppercase(Locale.US)} (${actor.gamJeom}/${mat.maxGamJeom}) -> +1 opponent")
                        } else if (actor.gamJeom > 0) {
                            actor.gamJeom -= 1
                            opp.score = max(0, opp.score - 1)
                            logEvent(mat, "gamjeom", "Gam-Jeom removed from ${side.uppercase(Locale.US)}")
                        }
                        checkAutoWinRules(mat)
                        broadcastState(mat, JSONObject().put("sound", "penalty"))
                    }

                    "ivr_request" -> {
                        val side = msg.optString("side", "blue")
                        val actor = if (side == "blue") mat.blue else mat.red
                        if (actor.ivrQuota > 0) {
                            if (mat.phase == "fighting") mat.phase = "paused"
                            mat.ivrActive = true
                            mat.ivrSide = side
                            logEvent(mat, "ivr", "IVR Video Replay requested by ${side.uppercase(Locale.US)} coach")
                            broadcastState(mat, JSONObject().put("sound", "penalty"))
                        }
                    }

                    "ivr_resolve" -> {
                        val accepted = msg.optBoolean("accepted", true)
                        if (mat.ivrActive) {
                            val actor = if (mat.ivrSide == "blue") mat.blue else mat.red
                            if (!accepted && actor.ivrQuota > 0) actor.ivrQuota -= 1
                            logEvent(
                                mat,
                                "ivr",
                                "IVR (${mat.ivrSide.uppercase(Locale.US)}) ${if (accepted) "ACCEPTED — Quota Retained" else "REJECTED — Quota Lost"}"
                            )
                            mat.ivrActive = false
                            mat.ivrSide = ""
                            broadcastState(mat)
                        }
                    }

                    "award_decision" -> {
                        val side = msg.optString("side", "blue")
                        val code = msg.optString("code", "SUP")
                        if (code == "SUP" && mat.bestOf3 && mat.phase != "finished") {
                            awardRoundWin(mat, side, "SUP (Superiority)")
                        } else {
                            finishMatch(mat, side, code)
                        }
                    }

                    "undo" -> {
                        if (mat.undoStack.isNotEmpty()) {
                            val prev = mat.undoStack.removeAt(mat.undoStack.lastIndex)
                            restoreAthlete(mat.blue, prev.getJSONObject("blue"))
                            restoreAthlete(mat.red, prev.getJSONObject("red"))
                            mat.round = prev.optInt("round", mat.round)
                            mat.phase = prev.optString("phase", mat.phase)
                            mat.winner = if (prev.isNull("winner")) null else prev.optString("winner")
                            mat.winMethod = prev.optString("winMethod", "")
                            logEvent(mat, "system", "Jury undid last scoring action")
                            broadcastState(mat)
                        }
                    }

                    "update_settings" -> {
                        val s = msg.optJSONObject("settings") ?: JSONObject()
                        if (s.has("bestOf3")) mat.bestOf3 = s.optBoolean("bestOf3", mat.bestOf3)
                        if (s.has("consensusRequired")) mat.consensusRequired = s.optInt("consensusRequired", mat.consensusRequired)
                        if (s.has("consensusWindowMs")) mat.consensusWindowMs = s.optInt("consensusWindowMs", mat.consensusWindowMs)
                        if (s.has("roundDuration")) {
                            mat.roundDuration = s.optInt("roundDuration", mat.roundDuration)
                            if (mat.phase == "ready") mat.timeLeft = mat.roundDuration
                        }
                        if (s.has("pointGap")) mat.pointGap = s.optInt("pointGap", mat.pointGap)
                        if (s.has("advanceHeadPoints")) mat.advanceHeadPoints = s.optInt("advanceHeadPoints", 6)
                        if (s.has("overlayTheme")) mat.overlayTheme = s.optString("overlayTheme", mat.overlayTheme)
                        if (s.has("chromaKey")) mat.chromaKey = s.optBoolean("chromaKey", mat.chromaKey)
                        logEvent(mat, "system", "Rules updated (Adv Head = +${mat.advanceHeadPoints} pts)")
                        broadcastState(mat)
                    }

                    "update_match_info" -> {
                        if (msg.has("matchNumber")) mat.matchNumber = msg.optString("matchNumber")
                        if (msg.has("division")) mat.division = msg.optString("division")
                        if (msg.has("blueName")) mat.blue.name = msg.optString("blueName")
                        if (msg.has("blueClub")) mat.blue.club = msg.optString("blueClub")
                        if (msg.has("redName")) mat.red.name = msg.optString("redName")
                        if (msg.has("redClub")) mat.red.club = msg.optString("redClub")
                        broadcastState(mat)
                    }

                    "reset_match" -> {
                        mat.blue.resetFull()
                        mat.red.resetFull()
                        mat.round = 1
                        mat.phase = "ready"
                        mat.timeLeft = mat.roundDuration
                        mat.kyeshiTimeLeft = mat.kyeshiDuration
                        mat.winner = null
                        mat.winMethod = ""
                        mat.ivrActive = false
                        mat.ivrSide = ""
                        mat.pendingVotes.clear()
                        mat.undoStack.clear()
                        logEvent(mat, "system", "Match ${mat.matchNumber} reset")
                        broadcastState(mat)
                    }

                    "poomsae_submit" -> {
                        val jid = msg.optString("judgeId", client.judgeId ?: "1")
                        val accT = min(40, max(0, Math.round(msg.optDouble("accuracy", 4.0) * 10.0).toInt()))
                        val presT = min(60, max(0, Math.round(msg.optDouble("presentation", 4.5) * 10.0).toInt()))
                        mat.poomsaeScores[jid] = PoomsaeJudgeScore(jid, accT, presT, wallTime())
                        logEvent(mat, "poomsae", "J$jid Poomsae: Acc ${accT / 10.0} + Pres ${presT / 10.0} = ${(accT + presT) / 10.0}")
                        sendToClient(
                            client,
                            JSONObject().put("type", "vote_feedback").put("status", "confirmed").put("message", "POOMSAE SUBMITTED").toString()
                        )
                        broadcastState(mat, JSONObject().put("sound", "point"))
                    }

                    "poomsae_update" -> {
                        if (msg.has("athleteName")) mat.poomsaeAthlete = msg.optString("athleteName")
                        if (msg.has("club")) mat.poomsaeClub = msg.optString("club")
                        if (msg.has("poomsaeName")) mat.poomsaeForm = msg.optString("poomsaeName")
                        if (msg.has("revealScores")) mat.poomsaeReveal = msg.optBoolean("revealScores")
                        if (msg.optBoolean("saveToLeaderboard", false) && mat.poomsaeScores.isNotEmpty()) {
                            val accs = mat.poomsaeScores.values.map { it.accuracyTenths }.sorted()
                            val press = mat.poomsaeScores.values.map { it.presentationTenths }.sorted()
                            val useA = if (accs.size >= 5) accs.subList(1, accs.size - 1) else accs
                            val useP = if (press.size >= 5) press.subList(1, press.size - 1) else press
                            val avgA = useA.average() / 10.0
                            val avgP = useP.average() / 10.0
                            val total = avgA + avgP
                            mat.poomsaeLeaderboard.add(
                                JSONObject()
                                    .put("athlete", mat.poomsaeAthlete)
                                    .put("club", mat.poomsaeClub)
                                    .put("form", mat.poomsaeForm)
                                    .put("accuracy", String.format(Locale.US, "%.2f", avgA))
                                    .put("presentation", String.format(Locale.US, "%.2f", avgP))
                                    .put("total", String.format(Locale.US, "%.2f", total))
                            )
                            mat.poomsaeLeaderboard.sortByDescending { it.optDouble("total", 0.0) }
                        }
                        if (msg.optBoolean("clearScores", false)) {
                            mat.poomsaeScores.clear()
                            mat.poomsaeReveal = false
                            logEvent(mat, "poomsae", "Poomsae scores cleared")
                        }
                        broadcastState(mat)
                    }

                    "queue_add" -> {
                        mat.queue.add(
                            JSONObject()
                                .put("id", "q${System.currentTimeMillis()}")
                                .put("matchNumber", msg.optString("matchNumber", "M-${100 + mat.queue.size + 1}"))
                                .put("division", msg.optString("division", mat.division))
                                .put("blueName", msg.optString("blueName", "CHUNG"))
                                .put("blueClub", msg.optString("blueClub", "CLUB A"))
                                .put("redName", msg.optString("redName", "HONG"))
                                .put("redClub", msg.optString("redClub", "CLUB B"))
                        )
                        broadcastState(mat)
                    }

                    "queue_load" -> {
                        val id = msg.optString("id")
                        val idx = mat.queue.indexOfFirst { it.optString("id") == id }
                        if (idx >= 0) {
                            val item = mat.queue.removeAt(idx)
                            mat.matchNumber = item.optString("matchNumber")
                            mat.division = item.optString("division")
                            mat.blue = AthleteState(item.optString("blueName"), item.optString("blueClub"))
                            mat.red = AthleteState(item.optString("redName"), item.optString("redClub"))
                            mat.round = 1
                            mat.phase = "ready"
                            mat.timeLeft = mat.roundDuration
                            mat.winner = null
                            mat.winMethod = ""
                            mat.ivrActive = false
                            mat.pendingVotes.clear()
                            mat.undoStack.clear()
                            logEvent(mat, "system", "Loaded Match ${mat.matchNumber}: ${mat.blue.name} vs ${mat.red.name}")
                            broadcastState(mat)
                        }
                    }

                    "queue_delete" -> {
                        val id = msg.optString("id")
                        mat.queue.removeAll { it.optString("id") == id }
                        broadcastState(mat)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    // --- HTTP + RFC 6455 WebSocket Transport ---
    private fun handleConnection(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val headerBytes = readHttpHeader(input) ?: run { socket.close(); return }
            val headerStr = String(headerBytes, Charsets.UTF_8)
            val lines = headerStr.split("
")
            if (lines.isEmpty()) { socket.close(); return }
            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) { socket.close(); return }
            val fullPath = reqParts[1]
            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon > 0) {
                    headers[lines[i].substring(0, colon).trim().lowercase(Locale.US)] =
                        lines[i].substring(colon + 1).trim()
                }
            }

            val wsKey = headers["sec-websocket-key"]
            if (headers["upgrade"]?.equals("websocket", ignoreCase = true) == true && wsKey != null) {
                performWsHandshake(wsKey, output)
                val client = WsClient(socket, output)
                wsClients.add(client)
                readWsLoop(client, input)
            } else {
                serveHttpAsset(fullPath, output)
                socket.close()
            }
        } catch (_: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readHttpHeader(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val target = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 16384) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            matched = if (b.toByte() == target[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return buf.toByteArray()
        }
        return null
    }

    private fun performWsHandshake(key: String, output: OutputStream) {
        val magic = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val sha1 = MessageDigest.getInstance("SHA-1").digest(magic.toByteArray(Charsets.UTF_8))
        val accept = Base64.encodeToString(sha1, Base64.NO_WRAP)
        val resp = "HTTP/1.1 101 Switching Protocols
" +
            "Upgrade: websocket
" +
            "Connection: Upgrade
" +
            "Sec-WebSocket-Accept: $accept

"
        output.write(resp.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val data = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(data, read, count - read)
            if (n == -1) return null
            read += n
        }
        return data
    }

    private fun readWsLoop(client: WsClient, input: InputStream) {
        try {
            while (running && !client.socket.isClosed) {
                val head = readExact(input, 2) ?: break
                val opcode = head[0].toInt() and 0x0F
                val masked = (head[1].toInt() and 0x80) != 0
                var len = (head[1].toInt() and 0x7F).toLong()
                if (len == 126L) {
                    val ext = readExact(input, 2) ?: break
                    len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                } else if (len == 127L) {
                    val ext = readExact(input, 8) ?: break
                    len = 0L
                    for (i in 0..7) len = (len shl 8) or (ext[i].toInt() and 0xFF).toLong()
                }
                val maskKey = if (masked) readExact(input, 4) ?: break else null
                if (len > 1_048_576L) break
                val payload = readExact(input, len.toInt()) ?: break
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x8 -> break // Close
                    0x9 -> { // Ping -> Pong
                        synchronized(client.writeLock) {
                            client.output.write(byteArrayOf(0x8A.toByte(), 0x00))
                            client.output.flush()
                        }
                    }
                    0x1 -> handleWsMessage(client, String(payload, Charsets.UTF_8))
                }
            }
        } catch (_: Exception) {
        } finally {
            cleanupClient(client)
        }
    }

    private fun cleanupClient(client: WsClient) {
        wsClients.remove(client)
        try { client.socket.close() } catch (_: Exception) {}
        if (client.role == "referee" && client.judgeId != null) {
            val mat = getMat(client.matId)
            synchronized(mat) {
                if (mat.connectedReferees.remove(client.judgeId) != null) {
                    logEvent(mat, "system", "Referee Phone J${client.judgeId} disconnected")
                    broadcastState(mat)
                }
            }
        }
    }

    private fun encodeWsTextFrame(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write(0x81)
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size < 65536 -> {
                out.write(126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(127)
                val l = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((l shr (i * 8)) and 0xFF).toInt())
            }
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun serveHttpAsset(rawPath: String, output: OutputStream) {
        val cleanPath = rawPath.substringBefore("?")
        if (cleanPath == "/api/export/csv") {
            val query = rawPath.substringAfter("?", "")
            val matId = query.split("&").firstOrNull { it.startsWith("mat=") }?.substringAfter("=") ?: "mat1"
            val mat = getMat(matId)
            val sb = StringBuilder("CompletedAt,Mat,Match,Division,Blue,BlueClub,BlueRounds,BlueScore,BlueGJ,Red,RedClub,RedRounds,RedScore,RedGJ,Winner,Method
")
            synchronized(mat) {
                mat.completedMatches.forEach { r ->
                    sb.append(
                        listOf(
                            r.optString("completedAt"), r.optString("matId"), r.optString("matchNumber"),
                            r.optString("division"), r.optString("blueName"), r.optString("blueClub"),
                            r.optInt("blueRounds"), r.optInt("blueScore"), r.optInt("blueGJ"),
                            r.optString("redName"), r.optString("redClub"),
                            r.optInt("redRounds"), r.optInt("redScore"), r.optInt("redGJ"),
                            r.optString("winnerName"), r.optString("winMethod")
                        ).joinToString(",") { ""${it.toString().replace(""", """")}"" }
                    ).append("
")
                }
            }
            val body = sb.toString().toByteArray(Charsets.UTF_8)
            val header = "HTTP/1.1 200 OK
Content-Type: text/csv; charset=utf-8
" +
                "Content-Disposition: attachment; filename="tkd-results-$matId.csv"
" +
                "Content-Length: ${body.size}
Connection: close

"
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(body)
            output.flush()
            return
        }

        val assetName = when (cleanPath) {
            "/", "/console" -> "web/console.html"
            "/display" -> "web/display.html"
            "/overlay" -> "web/overlay.html"
            "/referee" -> "web/referee.html"
            else -> "web/${cleanPath.trimStart('/')}"
        }

        try {
            val bytes = context.assets.open(assetName).use { it.readBytes() }
            val mime = when {
                assetName.endsWith(".html") -> "text/html; charset=utf-8"
                assetName.endsWith(".js") -> "application/javascript; charset=utf-8"
                assetName.endsWith(".css") -> "text/css; charset=utf-8"
                else -> "application/octet-stream"
            }
            val header = "HTTP/1.1 200 OK
Content-Type: $mime
Content-Length: ${bytes.size}
Connection: close

"
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.flush()
        } catch (_: Exception) {
            val msg = "404 Not Found".toByteArray(Charsets.UTF_8)
            val header = "HTTP/1.1 404 Not Found
Content-Type: text/plain
Content-Length: ${msg.size}
Connection: close

"
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(msg)
            output.flush()
        }
    }
}
