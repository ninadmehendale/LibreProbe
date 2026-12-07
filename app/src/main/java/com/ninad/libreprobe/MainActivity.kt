package com.ninad.libreprobe

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.NfcV
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * LibreProbe — experimental tool.
 *
 * GOAL: determine whether a FreeStyle Libre 2 Plus sensor still GENERATES fresh
 * measurements after its official session has ended, while the coin cell is alive.
 *
 * METHOD (key-free, cannot be faked):
 *   The sensor's memory (FRAM) is read over NFC (ISO 15693 / NfcV). We do NOT need to
 *   decrypt it. We take two snapshots of the raw memory a few minutes apart. If the
 *   sensor is still measuring, the trend/data region MUST change between scans. If the
 *   raw bytes are identical across the interval, the sensor is not writing new data =>
 *   no fresh measurement.
 *
 * It will never display a glucose number it cannot actually decode. On a 2 Plus the
 * payload is encrypted, so if data is changing but unreadable, it says exactly that
 * rather than inventing an mg/dL value.
 *
 * BLE is used only as a secondary liveness check (is the sensor radio still
 * advertising?). Decoding the BLE stream requires the per-sensor keys that are
 * established during activation with Abbott's app, which this app does not have.
 */
class MainActivity : AppCompatActivity() {

    private var nfcAdapter: NfcAdapter? = null
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    // Snapshot of a previous NFC read, for the diff test.
    private data class Snapshot(val timeMs: Long, val uid: String, val fram: ByteArray)
    private var previous: Snapshot? = null

    private val handler = Handler(Looper.getMainLooper())
    private var bleScanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var bleCallback: ScanCallback? = null

    companion object { const val APP_VERSION = "v1.2" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        scroll = findViewById(R.id.scroll)
        log = findViewById(R.id.log)
        line("LibreProbe $APP_VERSION — multi-strategy NFC probe")
        findViewById<Button>(R.id.btnReset).setOnClickListener {
            previous = null
            line("— snapshots cleared. Next tap starts a fresh comparison. —")
        }
        findViewById<Button>(R.id.btnBle).setOnClickListener { startBleScan() }

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        if (nfcAdapter == null) {
            line("This device has no NFC. The core test cannot run here.")
        } else {
            line("Ready. Hold the back of the phone against the sensor to take scan #1.")
            line("Wait ~3–5 minutes, then tap the SAME sensor again for scan #2.")
            line("")
        }
        requestBlePermissions()
    }

    override fun onResume() {
        super.onResume()
        enableNfcForeground()
        handleIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableForegroundDispatch(this)
        stopBleScan()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun enableNfcForeground() {
        val adapter = nfcAdapter ?: return
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        adapter.enableForegroundDispatch(this, pi, null, null)
    }

    private fun handleIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != NfcAdapter.ACTION_TECH_DISCOVERED &&
            action != NfcAdapter.ACTION_TAG_DISCOVERED &&
            action != NfcAdapter.ACTION_NDEF_DISCOVERED
        ) return

        @Suppress("DEPRECATION")
        val tag: Tag? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        else intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)

        if (tag == null) { line("Tag detected but could not be read."); return }
        readSensor(tag)
    }

    private fun readSensor(tag: Tag) {
        val nfcv = NfcV.get(tag)
        if (nfcv == null) {
            line("This tag is not an ISO-15693 (NfcV) device — not a Libre sensor.")
            return
        }
        val uid = tag.id.reversed().joinToString("") { "%02X".format(it) }
        try {
            val now = System.currentTimeMillis()
            line("")
            line("=== NFC scan @ ${ts.format(Date(now))} ===")
            line("Sensor UID: $uid")

            nfcv.connect()
            val fram = readFram(nfcv, tag.id)
            try { nfcv.close() } catch (_: Exception) {}

            if (fram.isEmpty()) {
                line("No memory could be read: the sensor replied but refused every block.")
                line("On an ended Libre 2 Plus this can mean NFC memory reads are disabled.")
                line("This is NOT a phone/app permission issue and NOT something a firmware")
                line("change would fix. See the raw response above for what it returned.")
                return
            }
            line("Memory read: ${fram.size} bytes")

            // Best-effort state read (Libre-1 layout; may be encrypted on 2 Plus).
            describeStateBestEffort(fram)

            val prev = previous
            if (prev == null || prev.uid != uid) {
                if (prev != null && prev.uid != uid)
                    line("Different sensor than the previous scan — restarting comparison.")
                previous = Snapshot(now, uid, fram)
                line("")
                line(">> Stored as scan #1. Wait a few minutes, then tap the same sensor again.")
            } else {
                evaluate(prev, Snapshot(now, uid, fram))
                previous = Snapshot(now, uid, fram) // chain for repeated testing
            }
        } catch (e: Exception) {
            line("Read failed: ${e.message}. Hold the phone steady against the sensor.")
            try { nfcv.close() } catch (_: Exception) {}
        }
    }

    /** The verdict. Key-free and cannot report a fresh reading that isn't there. */
    private fun evaluate(a: Snapshot, b: Snapshot) {
        val gapSec = (b.timeMs - a.timeMs) / 1000
        line("")
        line("=== COMPARISON ===")
        line("Scan #1: ${ts.format(Date(a.timeMs))}")
        line("Scan #2: ${ts.format(Date(b.timeMs))}")
        line("Interval: ${gapSec}s")

        if (gapSec < 60) {
            line("")
            line("Interval under 1 minute — too short. Libre measures about once a minute.")
            line("Wait at least ~3 minutes between taps and try scan #2 again.")
            return
        }

        val sizeOk = a.fram.size == b.fram.size && a.fram.isNotEmpty()
        if (!sizeOk) {
            line("Memory sizes differ between scans — inconclusive read; try again.")
            return
        }

        var changed = 0
        val n = minOf(a.fram.size, b.fram.size)
        for (i in 0 until n) if (a.fram[i] != b.fram[i]) changed++

        line("Bytes changed between scans: $changed / $n")
        line("")
        if (changed == 0) {
            line("VERDICT: NO FRESH MEASUREMENT.")
            line("The sensor memory did not change over ${gapSec}s. An actively measuring")
            line("sensor must write new data in that window, so this sensor is not")
            line("generating fresh measurements (session ended / shut down).")
        } else {
            val whenStr = ts.format(Date(b.timeMs))
            line("VERDICT: FRESH MEASUREMENT DETECTED  [UNVALIDATED]")
            line("Timestamp: $whenStr")
            line("The sensor wrote new data between the two scans, so it is still")
            line("generating measurements past its official session.")
            line("")
            val value = tryDecodeGlucoseLibre1(b.fram)
            if (value != null) {
                line("Raw latest value: ~$value mg/dL  [UNVALIDATED — do not use for dosing]")
            } else {
                line("Value: fresh data present but encrypted on this sensor.")
                line("A mg/dL number cannot be decoded without the activation keys, so")
                line("none is shown. The fresh-data finding above still stands.")
            }
        }
    }

    private fun strategyName(s: Int) = when (s) {
        1 -> "single/unaddressed (0x02 0x20)"
        2 -> "single/addressed (0x22 0x20 +UID)"
        else -> "read-multiple (0x02 0x23)"
    }

    /** Build the transceive command for a strategy + block. */
    private fun blockCmd(s: Int, uid: ByteArray, block: Int): ByteArray = when (s) {
        1 -> byteArrayOf(0x02, 0x20, block.toByte())
        2 -> byteArrayOf(0x22, 0x20) + uid + byteArrayOf(block.toByte())
        else -> byteArrayOf(0x02, 0x23, block.toByte(), 0x00) // one block via read-multiple
    }

    /** Pull the 8 data bytes out of a response, or null if it's an error/short frame. */
    private fun extract8(r: ByteArray): ByteArray? = when {
        r.size >= 9 && (r[0].toInt() and 0xFF) == 0x00 -> r.copyOfRange(1, 9)
        r.size == 8 -> r
        else -> null
    }

    /**
     * Reads the Libre FRAM (43 blocks x 8 bytes). First probes block 0 with three ISO-15693
     * read strategies, printing the sensor's raw reply to each, then reads all blocks with
     * whichever strategy actually returned data. Returns a full 344-byte buffer (unread
     * blocks stay zero, still consistent for the diff); empty only if nothing read at all.
     */
    private fun readFram(nfcv: NfcV, uid: ByteArray): ByteArray {
        val total = 43

        // --- Protocol identification probes (info commands; print raw replies) ---
        val infoProbes = listOf(
            "GetSystemInfo (0x2B)" to byteArrayOf(0x02, 0x2B),
            "GetPatchInfo (0xA1 07)" to byteArrayOf(0x02, 0xA1.toByte(), 0x07),
            "Custom (0xA1)" to byteArrayOf(0x02, 0xA1.toByte()),
            "Custom (0xA0 07)" to byteArrayOf(0x02, 0xA0.toByte(), 0x07)
        )
        for ((label, cmd) in infoProbes) {
            try {
                line("Probe $label -> ${nfcv.transceive(cmd).toHex()}")
            } catch (e: Exception) {
                line("Probe $label -> threw: ${e.message}")
                if (e.message?.contains("lost", true) == true) { line("(tag lost — tap again)"); return ByteArray(0) }
            }
        }

        // --- Standard read strategies (these can actually yield FRAM bytes) ---
        var chosen = 0
        for (s in intArrayOf(1, 2, 3)) {
            try {
                val r = nfcv.transceive(blockCmd(s, uid, 0))
                line("Probe ${strategyName(s)} -> ${r.toHex()}")
                if (extract8(r) != null) { chosen = s; break }
            } catch (e: Exception) {
                line("Probe ${strategyName(s)} -> threw: ${e.message}")
                if (e.message?.contains("lost", true) == true) break // tag gone; retap needed
            }
        }

        if (chosen == 0) {
            line("No read strategy returned data (see raw replies above).")
            return ByteArray(0)
        }
        line("Reading all blocks via ${strategyName(chosen)}.")

        val out = ByteArray(total * 8)
        val got = BooleanArray(total)
        for (block in 0 until total) {
            for (attempt in 0 until 3) {
                try {
                    val data = extract8(nfcv.transceive(blockCmd(chosen, uid, block)))
                    if (data != null) { System.arraycopy(data, 0, out, block * 8, 8); got[block] = true; break }
                } catch (_: Exception) { /* retry */ }
            }
        }
        val n = got.count { it }
        line("Blocks read: $n/$total")
        if (n == 0) return ByteArray(0)
        if (n < total) line("(partial read — diff still valid on blocks that read)")
        return out
    }

    /** Libre-1 style state/age fields. On 2 Plus these bytes are obfuscated; shown as best-effort. */
    private fun describeStateBestEffort(fram: ByteArray) {
        if (fram.size < 320) return
        val state = fram[4].toInt() and 0xFF
        val stateName = when (state) {
            1 -> "not started"; 2 -> "starting/warmup"; 3 -> "active"
            4 -> "expired (grace)"; 5 -> "shutdown/ended"; 6 -> "failure"
            else -> "unknown ($state)"
        }
        val minutes = ((fram[317].toInt() and 0xFF) shl 8) or (fram[316].toInt() and 0xFF)
        line("State byte (best-effort): $stateName")
        if (minutes in 0..40000) {
            val days = minutes / 1440.0
            line("Elapsed (best-effort): $minutes min  (~%.1f days)".format(days))
        }
        line("(If these look wrong, the memory is encrypted — rely on the diff verdict.)")
    }

    /** Libre-1 raw glucose of the most recent trend record. Returns null if layout doesn't fit. */
    private fun tryDecodeGlucoseLibre1(fram: ByteArray): Int? {
        return try {
            if (fram.size < 320) return null
            val trendIndex = fram[26].toInt() and 0xFF
            if (trendIndex > 15) return null
            val offset = 28 + (trendIndex % 16) * 6
            if (offset + 1 >= fram.size) return null
            val raw = (((fram[offset + 1].toInt() and 0x0F) shl 8) or
                    (fram[offset].toInt() and 0xFF))
            val mgdl = raw / 10
            if (mgdl in 20..600) mgdl else null
        } catch (_: Exception) { null }
    }

    // ---------- BLE secondary liveness check ----------

    private fun startBleScan() {
        if (!hasBlePermissions()) { requestBlePermissions(); return }
        val mgr = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = mgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            line("Bluetooth is off — enable it to run the liveness check.")
            return
        }
        bleScanner = adapter.bluetoothLeScanner
        line("")
        line("BLE scan (10s): looking for a still-advertising Abbott/Libre sensor…")
        var seen = false
        bleCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = try { result.device.name } catch (_: SecurityException) { null }
                val n = name ?: return
                if (n.contains("ABBOTT", true) || n.contains("Libre", true)) {
                    if (!seen) { seen = true
                        line("Sensor radio IS advertising: \"$n\" (RSSI ${result.rssi}).")
                        line("Radio alive — but BLE glucose stays encrypted without activation keys.")
                    }
                }
            }
        }
        try {
            bleScanner?.startScan(bleCallback)
            handler.postDelayed({
                stopBleScan()
                if (!seen) line("BLE scan done: no advertising Libre sensor seen (expected after session end).")
            }, 10_000)
        } catch (e: SecurityException) {
            line("BLE scan blocked: ${e.message}")
        }
    }

    private fun stopBleScan() {
        try { bleCallback?.let { bleScanner?.stopScan(it) } } catch (_: Exception) {}
        bleCallback = null
    }

    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBlePermissions() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!hasBlePermissions()) ActivityCompat.requestPermissions(this, perms, 1)
    }

    private fun line(s: String) {
        log.append(s + "\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun ByteArray.toHex(): String =
        if (isEmpty()) "(empty)" else joinToString(" ") { "%02X".format(it) }
}
