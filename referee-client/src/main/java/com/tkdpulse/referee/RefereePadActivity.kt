package com.tkdpulse.referee

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max

class RefereePadActivity : AppCompatActivity() {

    private lateinit var hostIp: String
    private var hostPort: Int = 8080
    private lateinit var matId: String
    private lateinit var judgeId: String

    private var wsClient: SimpleWsClient? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pingRunnable: Runnable? = null
    private var lastLatencyMs = 8
    private var swappedSides = false
    private var advanceHeadPoints = 6

    // Poomsae integer-tenths state (zero floating-point bugs)
    private var accTenths = 40
    private var speedTenths = 15
    private var rhythmTenths = 15
    private var energyTenths = 15

    // UI References
    private lateinit var txtJudgeBadge: TextView
    private lateinit var txtConnState: TextView
    private lateinit var txtBlueLive: TextView
    private lateinit var txtClockLive: TextView
    private lateinit var txtRedLive: TextView
    private lateinit var txtFeedbackBanner: TextView
    private lateinit var kyorugiPadContainer: LinearLayout
    private lateinit var poomsaePadContainer: ScrollView

    private lateinit var leftButtons: List<TextView>
    private lateinit var rightButtons: List<TextView>

    private lateinit var txtPoomsaeAthlete: TextView
    private lateinit var txtPoomsaeTotal: TextView
    private lateinit var txtPoomsaeAcc: TextView
    private lateinit var txtPoomsaePres: TextView
    private lateinit var txtSpeedLbl: TextView
    private lateinit var txtRhythmLbl: TextView
    private lateinit var txtEnergyLbl: TextView

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_referee_pad)
        enableImmersive()

        hostIp = intent.getStringExtra("host_ip") ?: "192.168.43.1"
        hostPort = intent.getIntExtra("host_port", 8080)
        matId = intent.getStringExtra("mat_id") ?: "mat1"
        judgeId = intent.getStringExtra("judge_id") ?: "1"

        txtJudgeBadge = findViewById(R.id.txtJudgeBadge)
        txtConnState = findViewById(R.id.txtConnState)
        txtBlueLive = findViewById(R.id.txtBlueLive)
        txtClockLive = findViewById(R.id.txtClockLive)
        txtRedLive = findViewById(R.id.txtRedLive)
        txtFeedbackBanner = findViewById(R.id.txtFeedbackBanner)
        kyorugiPadContainer = findViewById(R.id.kyorugiPadContainer)
        poomsaePadContainer = findViewById(R.id.poomsaePadContainer)

        txtJudgeBadge.text = "${matId.uppercase(Locale.US)} • JUDGE $judgeId"

        leftButtons = listOf(
            findViewById(R.id.btnLeft1),
            findViewById(R.id.btnLeft2),
            findViewById(R.id.btnLeft3),
            findViewById(R.id.btnLeft4),
            findViewById(R.id.btnLeftAdv)
        )
        rightButtons = listOf(
            findViewById(R.id.btnRight1),
            findViewById(R.id.btnRight2),
            findViewById(R.id.btnRight3),
            findViewById(R.id.btnRight4),
            findViewById(R.id.btnRightAdv)
        )

        setupKyorugiTouchPads()
        setupPoomsaeControls()

        findViewById<Button>(R.id.btnSwapSides).setOnClickListener {
            swappedSides = !swappedSides
            refreshButtonStyles()
            vibrateShort(25)
        }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener { finish() }

        connectWebSocket()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupKyorugiTouchPads() {
        val labels = listOf("Punch", "Body Kick", "Head Kick", "Turn Body", "Advance Head")
        leftButtons.forEachIndexed { idx, btn ->
            btn.setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    val side = if (swappedSides) "red" else "blue"
                    val pts = if (idx == 4) advanceHeadPoints else (idx + 1)
                    triggerVote(v, side, pts, labels[idx])
                }
                true
            }
        }
        rightButtons.forEachIndexed { idx, btn ->
            btn.setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    val side = if (swappedSides) "blue" else "red"
                    val pts = if (idx == 4) advanceHeadPoints else (idx + 1)
                    triggerVote(v, side, pts, labels[idx])
                }
                true
            }
        }
        refreshButtonStyles()
    }

    private fun refreshButtonStyles() {
        val leftIsBlue = !swappedSides
        leftButtons.forEachIndexed { idx, btn ->
            val isAdv = idx == 4
            btn.setBackgroundResource(
                when {
                    leftIsBlue && isAdv -> R.drawable.bg_btn_blue_gold
                    leftIsBlue -> R.drawable.bg_btn_blue
                    isAdv -> R.drawable.bg_btn_red_gold
                    else -> R.drawable.bg_btn_red
                }
            )
            if (isAdv) btn.text = "+$advanceHeadPoints
ADVANCE HEAD"
        }
        rightButtons.forEachIndexed { idx, btn ->
            val isAdv = idx == 4
            btn.setBackgroundResource(
                when {
                    !leftIsBlue && isAdv -> R.drawable.bg_btn_blue_gold
                    !leftIsBlue -> R.drawable.bg_btn_blue
                    isAdv -> R.drawable.bg_btn_red_gold
                    else -> R.drawable.bg_btn_red
                }
            )
            if (isAdv) btn.text = "+$advanceHeadPoints
ADVANCE HEAD"
        }
    }

    private fun triggerVote(view: View, side: String, points: Int, label: String) {
        vibrateShort(35)
        view.alpha = 0.55f
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        mainHandler.postDelayed({
            view.alpha = 1.0f
            view.scaleX = 1.0f
            view.scaleY = 1.0f
        }, 120)

        val msg = JSONObject()
            .put("action", "referee_vote")
            .put("matId", matId)
            .put("judgeId", judgeId)
            .put("side", side)
            .put("points", points)
            .put("label", label)
            .toString()
        wsClient?.send(msg)
    }

    private fun setupPoomsaeControls() {
        txtPoomsaeAthlete = findViewById(R.id.txtPoomsaeAthlete)
        txtPoomsaeTotal = findViewById(R.id.txtPoomsaeTotal)
        txtPoomsaeAcc = findViewById(R.id.txtPoomsaeAcc)
        txtPoomsaePres = findViewById(R.id.txtPoomsaePres)
        txtSpeedLbl = findViewById(R.id.txtSpeedLbl)
        txtRhythmLbl = findViewById(R.id.txtRhythmLbl)
        txtEnergyLbl = findViewById(R.id.txtEnergyLbl)

        findViewById<Button>(R.id.btnMinorDed).setOnClickListener {
            vibrateShort(25)
            accTenths = max(0, accTenths - 1)
            updatePoomsaeDisplay()
        }
        findViewById<Button>(R.id.btnMajorDed).setOnClickListener {
            vibrateShort(45)
            accTenths = max(0, accTenths - 3)
            updatePoomsaeDisplay()
        }
        findViewById<Button>(R.id.btnAccReset).setOnClickListener {
            accTenths = 40
            updatePoomsaeDisplay()
        }

        val bindSeek = { id: Int, onChange: (Int) -> Unit ->
            findViewById<SeekBar>(id).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    onChange(5 + progress) // 0.5 to 2.0 in tenths
                    updatePoomsaeDisplay()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        bindSeek(R.id.seekSpeed) { speedTenths = it }
        bindSeek(R.id.seekRhythm) { rhythmTenths = it }
        bindSeek(R.id.seekEnergy) { energyTenths = it }

        findViewById<Button>(R.id.btnSubmitPoomsae).setOnClickListener {
            vibratePattern(longArrayOf(0, 40, 50, 70))
            val presTenths = speedTenths + rhythmTenths + energyTenths
            val msg = JSONObject()
                .put("action", "poomsae_submit")
                .put("matId", matId)
                .put("judgeId", judgeId)
                .put("accuracy", accTenths / 10.0)
                .put("presentation", presTenths / 10.0)
                .toString()
            wsClient?.send(msg)
            showBanner("POOMSAE SCORE SUBMITTED (${(accTenths + presTenths) / 10.0})", "#10B981")
        }
        updatePoomsaeDisplay()
    }

    private fun updatePoomsaeDisplay() {
        val presTenths = speedTenths + rhythmTenths + energyTenths
        txtSpeedLbl.text = String.format(Locale.US, "Speed & Power: %.1f", speedTenths / 10.0)
        txtRhythmLbl.text = String.format(Locale.US, "Rhythm & Tempo: %.1f", rhythmTenths / 10.0)
        txtEnergyLbl.text = String.format(Locale.US, "Expression of Energy: %.1f", energyTenths / 10.0)
        txtPoomsaeAcc.text = String.format(Locale.US, "ACCURACY: %.1f / 4.0", accTenths / 10.0)
        txtPoomsaePres.text = String.format(Locale.US, "PRESENTATION: %.1f / 6.0", presTenths / 10.0)
        txtPoomsaeTotal.text = String.format(Locale.US, "%.1f", (accTenths + presTenths) / 10.0)
    }

    private fun connectWebSocket() {
        wsClient = SimpleWsClient(
            host = hostIp,
            port = hostPort,
            onOpen = {
                wsClient?.send(
                    JSONObject()
                        .put("action", "register")
                        .put("matId", matId)
                        .put("role", "referee")
                        .put("judgeId", judgeId)
                        .put("name", "Judge $judgeId")
                        .toString()
                )
                mainHandler.post {
                    txtConnState.text = "LIVE ($hostIp • ${lastLatencyMs}ms)"
                    txtConnState.setTextColor(Color.parseColor("#34D399"))
                }
                startPingLoop()
            },
            onMessage = { raw ->
                mainHandler.post { handleServerMessage(raw) }
            },
            onClose = {
                mainHandler.post {
                    txtConnState.text = "RECONNECTING TO $hostIp..."
                    txtConnState.setTextColor(Color.parseColor("#EF4444"))
                }
            }
        )
        wsClient?.connect()
    }

    private fun startPingLoop() {
        pingRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                wsClient?.send(
                    JSONObject()
                        .put("action", "ping")
                        .put("matId", matId)
                        .put("ts", System.currentTimeMillis())
                        .put("latencyMs", lastLatencyMs)
                        .toString()
                )
                mainHandler.postDelayed(this, 3000)
            }
        }
        pingRunnable = r
        mainHandler.postDelayed(r, 3000)
    }

    private fun handleServerMessage(raw: String) {
        try {
            val obj = JSONObject(raw)
            when (obj.optString("type")) {
                "pong" -> {
                    val ts = obj.optLong("ts", 0L)
                    if (ts > 0L) {
                        lastLatencyMs = max(1, (System.currentTimeMillis() - ts).toInt())
                        txtConnState.text = "LIVE ($hostIp • ${lastLatencyMs}ms)"
                    }
                }
                "test_buzz" -> {
                    vibratePattern(longArrayOf(0, 80, 60, 80))
                    showBanner("JURY PING TEST RECEIVED!", "#38BDF8")
                }
                "vote_feedback" -> {
                    val status = obj.optString("status")
                    val msg = obj.optString("message", "")
                    when (status) {
                        "confirmed" -> {
                            vibratePattern(longArrayOf(0, 40, 45, 80))
                            showBanner(msg, "#10B981")
                        }
                        "clock_stopped" -> {
                            vibrateShort(110)
                            showBanner(msg, "#EF4444")
                        }
                        else -> showBanner(msg, "#F59E0B")
                    }
                }
                "state" -> {
                    val m = obj.optJSONObject("mat") ?: return
                    val isPoomsae = m.optString("discipline") == "poomsae"
                    kyorugiPadContainer.visibility = if (isPoomsae) View.GONE else View.VISIBLE
                    poomsaePadContainer.visibility = if (isPoomsae) View.VISIBLE else View.GONE

                    val blue = m.optJSONObject("blue")
                    val red = m.optJSONObject("red")
                    val settings = m.optJSONObject("settings")
                    val newAdv = settings?.optInt("advanceHeadPoints", 6) ?: 6
                    if (newAdv != advanceHeadPoints) {
                        advanceHeadPoints = newAdv
                        refreshButtonStyles()
                    }

                    txtBlueLive.text = "BLUE ${blue?.optInt("score", 0) ?: 0}"
                    txtRedLive.text = "${red?.optInt("score", 0) ?: 0} RED"
                    val sec = m.optInt("timeLeft", 0)
                    val clk = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
                    txtClockLive.text = "R${m.optInt("round", 1)} • $clk • ${m.optString("phase", "READY").uppercase(Locale.US)}"

                    val poo = m.optJSONObject("poomsae")
                    if (poo != null) {
                        txtPoomsaeAthlete.text = "${poo.optString("athleteName")} • ${poo.optString("poomsaeName")}"
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun showBanner(text: String, hexColor: String) {
        txtFeedbackBanner.text = text
        txtFeedbackBanner.setTextColor(Color.parseColor(hexColor))
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun vibrateShort(ms: Long) {
        try {
            val v = getVibrator() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (_: Exception) {}
    }

    private fun vibratePattern(pattern: LongArray) {
        try {
            val v = getVibrator() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(pattern, -1)
            }
        } catch (_: Exception) {}
    }

    private fun enableImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onDestroy() {
        pingRunnable?.let { mainHandler.removeCallbacks(it) }
        wsClient?.close()
        super.onDestroy()
    }
}
