package com.tkdpulse.referee

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.Executors

class ConnectActivity : AppCompatActivity() {

    private lateinit var txtRadarStatus: TextView
    private lateinit var discoveredContainer: LinearLayout
    private lateinit var spinnerMat: Spinner
    private lateinit var spinnerJudge: Spinner
    private lateinit var edtHostIp: EditText
    private lateinit var edtHostPort: EditText
    private lateinit var btnConnect: Button

    @Volatile private var listening = false
    private var udpSocket: DatagramSocket? = null
    private val discoveredHosts = LinkedHashMap<String, JSONObject>()
    private val udpExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_connect)

        txtRadarStatus = findViewById(R.id.txtRadarStatus)
        discoveredContainer = findViewById(R.id.discoveredContainer)
        spinnerMat = findViewById(R.id.spinnerMat)
        spinnerJudge = findViewById(R.id.spinnerJudge)
        edtHostIp = findViewById(R.id.edtHostIp)
        edtHostPort = findViewById(R.id.edtHostPort)
        btnConnect = findViewById(R.id.btnConnect)

        val mats = listOf("Mat 1", "Mat 2", "Mat 3", "Mat 4")
        val judges = listOf("Judge 1", "Judge 2", "Judge 3", "Judge 4", "Judge 5")
        spinnerMat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, mats)
        spinnerJudge.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, judges)

        val prefs = getSharedPreferences("tkd_ref_prefs", Context.MODE_PRIVATE)
        edtHostIp.setText(prefs.getString("last_ip", "192.168.43.1"))
        edtHostPort.setText(prefs.getInt("last_port", 8080).toString())
        spinnerMat.setSelection(prefs.getInt("last_mat_idx", 0))
        spinnerJudge.setSelection(prefs.getInt("last_judge_idx", 0))

        btnConnect.setOnClickListener {
            val ip = edtHostIp.text.toString().trim()
            val port = edtHostPort.text.toString().trim().toIntOrNull() ?: 8080
            if (ip.isEmpty()) {
                Toast.makeText(this, "Enter Host IP or tap a discovered Host", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchPad(ip, port)
        }
    }

    override fun onResume() {
        super.onResume()
        startUdpListener()
    }

    override fun onPause() {
        super.onPause()
        stopUdpListener()
    }

    private fun startUdpListener() {
        listening = true
        udpExecutor.execute {
            try {
                val ds = DatagramSocket(45454)
                ds.broadcast = true
                udpSocket = ds
                val buf = ByteArray(1024)
                while (listening) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    try {
                        val obj = JSONObject(msg)
                        if (obj.optString("app") == "TKD_PULSE_PRO") {
                            val ip = obj.optString("ip")
                            val port = obj.optInt("port", 8080)
                            val key = "$ip:$port"
                            if (!discoveredHosts.containsKey(key)) {
                                discoveredHosts[key] = obj
                                runOnUiThread { renderDiscovered() }
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopUdpListener() {
        listening = false
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
    }

    private fun renderDiscovered() {
        txtRadarStatus.text = "Found ${discoveredHosts.size} TKD Pulse Host(s) — Tap to Auto-Connect:"
        discoveredContainer.removeAllViews()
        discoveredHosts.values.forEach { obj ->
            val ip = obj.optString("ip")
            val port = obj.optInt("port", 8080)
            val name = obj.optString("hostName", "TKD Scoring Host")
            val btn = Button(this).apply {
                text = "CONNECT: $name ($ip:$port)"
                setBackgroundColor(0xFF1D4ED8.toInt())
                setTextColor(0xFFFFFFFF.toInt())
                setOnClickListener {
                    edtHostIp.setText(ip)
                    edtHostPort.setText(port.toString())
                    launchPad(ip, port)
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
            discoveredContainer.addView(btn, lp)
        }
    }

    private fun launchPad(ip: String, port: Int) {
        val matIdx = spinnerMat.selectedItemPosition
        val judgeIdx = spinnerJudge.selectedItemPosition
        val matId = "mat${matIdx + 1}"
        val judgeId = (judgeIdx + 1).toString()

        getSharedPreferences("tkd_ref_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_ip", ip)
            .putInt("last_port", port)
            .putInt("last_mat_idx", matIdx)
            .putInt("last_judge_idx", judgeIdx)
            .apply()

        startActivity(Intent(this, RefereePadActivity::class.java).apply {
            putExtra("host_ip", ip)
            putExtra("host_port", port)
            putExtra("mat_id", matId)
            putExtra("judge_id", judgeId)
        })
    }
}
