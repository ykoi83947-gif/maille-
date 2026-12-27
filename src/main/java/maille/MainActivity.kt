package maille

import android.Manifest.permission.*
import android.app.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.*
import android.view.WindowManager
import android.widget.*
import java.nio.ByteBuffer
import kotlin.random.Random

private const val ID = 0xFFFF
private const val MARQUE: Byte = 0x4E   // "N" : paquet de la version 2

class MainActivity : Activity() {
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val notifs by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private val vus = HashSet<Int>()
    private val file = ArrayDeque<ByteArray>()
    private var emet = false
    private var ecoute = false
    private var numero = 1
    private lateinit var journal: TextView

    private val code: Int by lazy {
        val p = getPreferences(MODE_PRIVATE)
        if (!p.contains("code")) p.edit().putInt("code", Random.nextInt(1, 0x10000)).apply()
        p.getInt("code", 1)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        title = "Maille, mon code : %04X".format(code)
        notifs.createNotificationChannel(NotificationChannel("msg", "Messages", NotificationManager.IMPORTANCE_HIGH))
        journal = TextView(this).apply { textSize = 18f }
        val dest = EditText(this).apply { hint = "Code du destinataire (vide = tous)" }
        val saisie = EditText(this).apply { hint = "Message (17 octets max)" }
        val bouton = Button(this).apply { text = "Envoyer" }
        bouton.setOnClickListener {
            var t = saisie.text.toString().trim()
            while (t.toByteArray().size > 17) t = t.dropLast(1)
            val c = dest.text.toString().trim()
            val n = if (c.isEmpty()) 0 else c.toIntOrNull(16)?.takeIf { it in 1..0xFFFF }
            if (t.isEmpty()) return@setOnClickListener
            if (n == null) { dest.error = "Code de 4 caractères (0-9, A-F)"; return@setOnClickListener }
            if (!pret()) { note("Active le Bluetooth et autorise l'appli."); return@setOnClickListener }
            val id = Random.nextInt()
            vus.add(id)
            diffuser(paquet(id, 3, n, code, t.toByteArray()))
            note("Moi → ${if (n == 0) "tous" else "%04X".format(n)} : $t")
            saisie.text.clear()
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(dest); addView(saisie); addView(bouton)
            addView(ScrollView(this@MainActivity).apply { addView(journal) })
        })
        requestPermissions(arrayOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS), 1)
    }

    private fun pret() = checkSelfPermission(BLUETOOTH_SCAN) == PERMISSION_GRANTED &&
        checkSelfPermission(BLUETOOTH_ADVERTISE) == PERMISSION_GRANTED && adapter?.isEnabled == true

    private fun note(s: String) = journal.append("$s\n")

    private fun notifier(de: String, texte: String) = notifs.notify(numero++,
        Notification.Builder(this, "msg")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Message de $de").setContentText(texte).build())

    private fun paquet(id: Int, sauts: Int, dest: Int, source: Int, texte: ByteArray) =
        ByteBuffer.allocate(10 + texte.size).put(MARQUE).putInt(id).put(sauts.toByte())
            .putShort(dest.toShort()).putShort(source.toShort()).put(texte).array()

    // on écoute seulement quand l'appli est à l'écran
    override fun onStart() { super.onStart(); ecouter() }

    override fun onStop() {
        if (ecoute && adapter?.isEnabled == true) adapter.bluetoothLeScanner?.stopScan(recepteur)
        ecoute = false
        super.onStop()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) = ecouter()

    private fun ecouter() {
        if (ecoute || !pret()) return
        val scanner = adapter.bluetoothLeScanner ?: return
        val filtre = ScanFilter.Builder()
            .setManufacturerData(ID, byteArrayOf(MARQUE), byteArrayOf(-1)).build()
        val reglages = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filtre), reglages, recepteur)
        ecoute = true
        note("À l'écoute…")
    }

    private val recepteur = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val d = r.scanRecord?.getManufacturerSpecificData(ID) ?: return
            if (d.size < 11) return
            val buf = ByteBuffer.wrap(d, 1, d.size - 1)
            val id = buf.int
            val sauts = buf.get().toInt()
            val dest = buf.short.toInt() and 0xFFFF
            val source = buf.short.toInt() and 0xFFFF
            if (!vus.add(id)) return
            val texte = ByteArray(buf.remaining()).also { buf.get(it) }
            if (dest == 0 || dest == code) {
                val de = "%04X".format(source)
                note("$de : ${String(texte)}")
                notifier(de, String(texte))
            }
            if (dest != code && sauts > 0) diffuser(paquet(id, sauts - 1, dest, source, texte))
        }
        override fun onScanFailed(code: Int) = note("Erreur d'écoute $code")
    }

    private fun diffuser(p: ByteArray) { file.addLast(p); suivant() }

    private fun suivant() {
        if (emet || file.isEmpty() || !pret()) return
        val emetteur = adapter.bluetoothLeAdvertiser
        if (emetteur == null) { note("Ce téléphone ne peut pas émettre en BLE."); return }
        emet = true
        val reglages = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(false).build()
        val donnees = AdvertiseData.Builder().addManufacturerData(ID, file.removeFirst()).build()
        val suivi = object : AdvertiseCallback() {
            override fun onStartFailure(code: Int) = note("Erreur d'envoi $code")
        }
        emetteur.startAdvertising(reglages, donnees, suivi)
        main.postDelayed({
            if (pret()) emetteur.stopAdvertising(suivi)
            emet = false
            suivant()
        }, 4000)
    }
}
