package maille

import android.app.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Intent
import android.os.*
import java.nio.ByteBuffer
import kotlin.random.Random

fun court(s: String): String {
    var t = s.trim()
    while (t.toByteArray().size > 16) t = t.dropLast(1)
    return t
}

class MailleService : Service() {
    companion object {
        var instance: MailleService? = null
        var affichage: (() -> Unit)? = null
        val journal = StringBuilder()
    }

    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val notifs by lazy { getSystemService(NotificationManager::class.java) }
    private val prefs by lazy { getSharedPreferences("maille", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val vus = HashSet<Int>()
    private val file = ArrayDeque<ByteArray>()
    private var emet = false
    private var depuis = 0L
    private var tours = 0
    private var numero = 2
    val contacts = HashMap<Int, Pair<String, Long>>()   // code -> (pseudo, dernière vue)

    val code: Int by lazy {
        if (!prefs.contains("code")) prefs.edit().putInt("code", Random.nextInt(1, 0x10000)).apply()
        prefs.getInt("code", 1)
    }

        fun nom(c: Int) = contacts[c]?.first ?: prefs.getString("c$c", null) ?: "%04X".format(c)

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        notifs.createNotificationChannel(NotificationChannel("actif", "Maille active", NotificationManager.IMPORTANCE_LOW))
        notifs.createNotificationChannel(NotificationChannel("msg", "Messages", NotificationManager.IMPORTANCE_HIGH))
        startForeground(1, notification("actif", "Maille est active", "Touche pour ouvrir"))
        surveiller.run()
    }

    private fun notification(canal: String, titre: String, texte: String) =
        Notification.Builder(this, canal)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(titre).setContentText(texte)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true).build()

    private fun note(s: String) { journal.append("$s\n"); affichage?.invoke() }

    // toutes les 10 s : écoute, présence (toutes les 20 s), contacts disparus
    private val surveiller: Runnable = object : Runnable {
        override fun run() {
            val maintenant = SystemClock.elapsedRealtime()
            if (adapter?.isEnabled != true) depuis = 0
            else {
                if (depuis == 0L || maintenant - depuis > 25 * 60_000) ecouter()
                if (tours++ % 2 == 0) emettre(1, 0, prefs.getString("pseudo", "")!!)
            }
            contacts.values.removeAll { maintenant - it.second > 90_000 }
            affichage?.invoke()
            main.postDelayed(this, 10_000)
        }
    }

    private fun ecouter() {
        val scanner = adapter.bluetoothLeScanner ?: return
        if (depuis != 0L) scanner.stopScan(recepteur)
        val filtre = ScanFilter.Builder()
            .setManufacturerData(0xFFFF, byteArrayOf(0x50), byteArrayOf(-1)).build()
        val reglages = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filtre), reglages, recepteur)
        depuis = SystemClock.elapsedRealtime()
    }

    fun envoyer(dest: Int, texte: String): Boolean {
        if (adapter?.isEnabled != true) return false
        emettre(0, dest, texte)
        note("Moi → ${if (dest == 0) "tous" else nom(dest)} : $texte")
        return true
    }

    private fun emettre(type: Int, dest: Int, texte: String) {
        val id = Random.nextInt()
        vus.add(id)
        diffuser(paquet(type, id, if (type == 0) 3 else 2, dest, code, texte.toByteArray()))
    }

    private fun paquet(type: Int, id: Int, sauts: Int, dest: Int, source: Int, texte: ByteArray) =
        ByteBuffer.allocate(11 + texte.size).put(0x50.toByte()).put(type.toByte()).putInt(id)
            .put(sauts.toByte()).putShort(dest.toShort()).putShort(source.toShort()).put(texte).array()

    private val recepteur = object : ScanCallback() {
        override fun onScanResult(t: Int, r: ScanResult) {
            val d = r.scanRecord?.getManufacturerSpecificData(0xFFFF) ?: return
            if (d.size < 11) return
            val buf = ByteBuffer.wrap(d, 1, d.size - 1)
            val type = buf.get().toInt()
            val id = buf.int
            val sauts = buf.get().toInt()
            val dest = buf.short.toInt() and 0xFFFF
            val source = buf.short.toInt() and 0xFFFF
            if (!vus.add(id)) return
            val octets = ByteArray(buf.remaining()).also { buf.get(it) }
            val texte = String(octets)
                        if (type == 1) {
                contacts[source] = texte to SystemClock.elapsedRealtime()
                prefs.edit().putString("c$source", texte).apply()
                
                affichage?.invoke()
            } else if (dest == 0 || dest == code) {
                note("${nom(source)} : $texte")
                notifs.notify(numero++, notification("msg", "Message de ${nom(source)}", texte))
            }
            if (dest != code && sauts > 0) diffuser(paquet(type, id, sauts - 1, dest, source, octets))
        }
        override fun onScanFailed(e: Int) = note("Erreur d'écoute $e")
    }

    private fun diffuser(p: ByteArray) {
        if (p[1].toInt() == 0) file.addFirst(p) else file.addLast(p)
        suivant()
    }

    private fun suivant() {
        if (emet || file.isEmpty() || adapter?.isEnabled != true) return
        val emetteur = adapter.bluetoothLeAdvertiser ?: return
        emet = true
        val p = file.removeFirst()
        val reglages = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(false).build()
        val donnees = AdvertiseData.Builder().addManufacturerData(0xFFFF, p).build()
        val suivi = object : AdvertiseCallback() {
            override fun onStartFailure(e: Int) = note("Erreur d'envoi $e")
        }
        emetteur.startAdvertising(reglages, donnees, suivi)
        main.postDelayed({
            if (adapter?.isEnabled == true) emetteur.stopAdvertising(suivi)
            emet = false
            suivant()
        }, if (p[1].toInt() == 0) 4000L else 1500L)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (adapter?.isEnabled == true) adapter.bluetoothLeScanner?.stopScan(recepteur)
        instance = null
        super.onDestroy()
    }
}
