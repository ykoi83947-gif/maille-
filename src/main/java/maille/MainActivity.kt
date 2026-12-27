package maille

import android.Manifest.permission.BLUETOOTH_ADVERTISE
import android.Manifest.permission.BLUETOOTH_SCAN
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.*
import android.view.WindowManager
import android.widget.*
import java.nio.ByteBuffer
import kotlin.random.Random

private const val ID = 0xFFFF            // identifiant réservé aux essais
private const val MARQUE: Byte = 0x4D    // "M" : un paquet de notre appli

class MainActivity : Activity() {
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val main = Handler(Looper.getMainLooper())
    private val vus = HashSet<Int>()
    private val file = ArrayDeque<ByteArray>()
    private var emet = false
    private var ecoute = false
    private lateinit var journal: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val saisie = EditText(this).apply { hint = "Message court (20 octets max)" }
        val bouton = Button(this).apply { text = "Envoyer" }
        journal = TextView(this).apply { textSize = 18f }
        bouton.setOnClickListener {
            var t = saisie.text.toString().trim()
            while (t.toByteArray().size > 20) t = t.dropLast(1)
            if (t.isEmpty()) return@setOnClickListener
            if (!pret()) { note("Active le Bluetooth et autorise l'appli."); return@setOnClickListener }
            val id = Random.nextInt()
            vus.add(id)
            diffuser(paquet(id, 3, t.toByteArray()))
            note("Moi : $t")
            saisie.text.clear()
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(saisie)
            addView(bouton)
            addView(ScrollView(this@MainActivity).apply { addView(journal) })
        })
        requestPermissions(arrayOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE), 1)
    }

    private fun pret() = checkSelfPermission(BLUETOOTH_SCAN) == PERMISSION_GRANTED &&
        checkSelfPermission(BLUETOOTH_ADVERTISE) == PERMISSION_GRANTED && adapter?.isEnabled == true

    private fun note(s: String) = journal.append("$s\n")

    private fun paquet(id: Int, sauts: Int, texte: ByteArray) =
        ByteBuffer.allocate(6 + texte.size).put(MARQUE).putInt(id).put(sauts.toByte()).put(texte).array()

    override fun onResume() { super.onResume(); ecouter() }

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
            if (d.size < 7) return
            val buf = ByteBuffer.wrap(d, 1, d.size - 1)
            val id = buf.int
            val sauts = buf.get().toInt()
            if (!vus.add(id)) return                  // déjà reçu
            val texte = ByteArray(buf.remaining()).also { buf.get(it) }
            note("Reçu : ${String(texte)}")
            if (sauts > 0) diffuser(paquet(id, sauts - 1, texte))   // relais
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
