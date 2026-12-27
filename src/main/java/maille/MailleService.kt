package maille

import android.app.*
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Intent
import android.os.*
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random

fun couper(s: String, max: Int): String {
    var t = s.trim()
    while (t.toByteArray().size > max) t = t.dropLast(1)
    return t
}
fun court(s: String) = couper(s, 16)

private class Ligne(val texte: String, val mid: Int, var ok: Boolean)
private const val JOUR = 24 * 60 * 60_000L

class MailleService : Service() {
    companion object {
        var instance: MailleService? = null
        var affichage: (() -> Unit)? = null
    }

    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val notifs by lazy { getSystemService(NotificationManager::class.java) }
    private val prefs by lazy { getSharedPreferences("maille", MODE_PRIVATE) }
    private val fichier by lazy { File(filesDir, "etat.json") }
    private val main = Handler(Looper.getMainLooper())
    private val vus = LinkedHashSet<Int>()                       // paquets déjà traités
    private val livres = LinkedHashSet<String>()                 // messages arrivés
    private val garde = LinkedHashMap<Int, Pair<ByteArray, Long>>()  // paquets transportés
    private val lignes = ArrayList<Ligne>()                      // historique
    private val file = ArrayDeque<ByteArray>()
    private var emet = false
    private var depuis = 0L
    private var tours = 0
    private var numero = 2
    val contacts = HashMap<Int, Pair<String, Long>>()

    val code: Int by lazy {
        if (!prefs.contains("code")) prefs.edit().putInt("code", Random.nextInt(1, 0x10000)).apply()
        prefs.getInt("code", 1)
    }

    fun nom(c: Int) = contacts[c]?.first ?: prefs.getString("c$c", null) ?: "%04X".format(c)
    fun texte() = lignes.asReversed().joinToString("\n") { it.texte + if (it.ok) "  ✓" else "" }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        lire()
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

    private fun lire() {
        try {
            val o = JSONObject(fichier.readText())
            val v = o.getJSONArray("vus")
            for (i in 0 until v.length()) vus.add(v.getInt(i))
            val l = o.getJSONArray("livres")
            for (i in 0 until l.length()) livres.add(l.getString(i))
            val g = o.getJSONArray("garde")
            for (i in 0 until g.length()) {
                val e = g.getJSONArray(i)
                val p = Base64.decode(e.getString(0), Base64.NO_WRAP)
                garde[ByteBuffer.wrap(p).getInt(2)] = p to e.getLong(1)
            }
            val h = o.getJSONArray("lignes")
            for (i in 0 until h.length()) {
                val e = h.getJSONArray(i)
                lignes.add(Ligne(e.getString(0), e.getInt(1), e.getBoolean(2)))
            }
        } catch (e: Exception) { }   // premier lancement
    }

    private val ecrire = Runnable {
        while (vus.size > 3000) vus.remove(vus.first())
        while (livres.size > 500) livres.remove(livres.first())
        while (lignes.size > 200) lignes.removeAt(0)
        val g = JSONArray()
        garde.values.forEach { g.put(JSONArray().put(Base64.encodeToString(it.first, Base64.NO_WRAP)).put(it.second)) }
        val h = JSONArray()
        lignes.forEach { h.put(JSONArray().put(it.texte).put(it.mid).put(it.ok)) }
        fichier.writeText(JSONObject().put("vus", JSONArray(vus.toList()))
            .put("livres", JSONArray(livres.toList())).put("garde", g).put("lignes", h).toString())
    }

    private fun change() {
        affichage?.invoke()
        main.removeCallbacks(ecrire)
        main.postDelayed(ecrire, 1000)
    }

    private fun noter(t: String, mid: Int = -1) { lignes.add(Ligne(t, mid, false)); change() }

    private val surveiller: Runnable = object : Runnable {
        override fun run() {
            val top = SystemClock.elapsedRealtime()
            garde.values.removeAll { System.currentTimeMillis() - it.second > JOUR }
            contacts.values.removeAll { top - it.second > 90_000 }
            if (adapter?.isEnabled != true) depuis = 0
            else {
                if (depuis == 0L || top - depuis > 25 * 60_000) ecouter()
                if (tours % 2 == 0) diffuser(paquet(1, 0, prefs.getString("pseudo", "")!!.toByteArray()))
                if (tours % 12 == 11 && contacts.isNotEmpty()) vider()
                tours++
            }
            affichage?.invoke()
            main.postDelayed(this, 10_000)
        }
    }

    private fun ecouter() {
        val scanner = adapter.bluetoothLeScanner ?: return
        if (depuis != 0L) scanner.stopScan(recepteur)
        val filtre = ScanFilter.Builder()
            .setManufacturerData(0xFFFF, byteArrayOf(0x51), byteArrayOf(-1)).build()
        val reglages = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filtre), reglages, recepteur)
        depuis = SystemClock.elapsedRealtime()
    }

    // paquet : marque, type (0 message, 1 présence, 2 accusé), id, sauts, destinataire, source, contenu
    private fun paquet(type: Int, dest: Int, contenu: ByteArray): ByteArray {
        val id = Random.nextInt()
        vus.add(id)
        return ByteBuffer.allocate(11 + contenu.size).put(0x51.toByte()).put(type.toByte()).putInt(id)
            .put((if (type == 1) 2 else 3).toByte()).putShort(dest.toShort()).putShort(code.toShort())
            .put(contenu).array()
    }

    private fun garder(p: ByteArray) {
        garde[ByteBuffer.wrap(p).getInt(2)] = p.copyOf() to System.currentTimeMillis()
        while (garde.size > 300) garde.remove(garde.keys.first())
    }

    // retransmet tout ce qu'on transporte
    private fun vider() = garde.values.forEach { diffuser(it.first.copyOf().also { p -> p[6] = 3 }) }

    fun envoyer(dest: Int, message: String): Boolean {
        if (adapter?.isEnabled != true) return false
        val octets = message.toByteArray()
        val mid = Random.nextInt(0x10000)
        val total = (octets.size + 11) / 12
        for (i in 0 until total) {
            val part = octets.copyOfRange(i * 12, minOf(octets.size, (i + 1) * 12))
            val p = paquet(0, dest, ByteBuffer.allocate(4 + part.size)
                .putShort(mid.toShort()).put(i.toByte()).put(total.toByte()).put(part).array())
            garder(p)
            diffuser(p)
        }
        noter("Moi → ${if (dest == 0) "tous" else nom(dest)} : $message", if (dest == 0) -1 else mid)
        return true
    }

    private fun u(p: ByteArray, i: Int) = ByteBuffer.wrap(p).getShort(i).toInt() and 0xFFFF

    private fun recevoir(d: ByteArray) {
        if (d.size < 11) return
        val type = d[1].toInt()
        val id = ByteBuffer.wrap(d).getInt(2)
        val sauts = d[6].toInt()
        val dest = u(d, 7)
        val source = u(d, 9)
        if (source == code || !vus.add(id)) return
        val relais = d.copyOf().also { it[6] = (sauts - 1).toByte() }

        if (type == 1) {
            val nouveau = source !in contacts
            val pseudo = String(d, 11, d.size - 11)
            contacts[source] = pseudo to SystemClock.elapsedRealtime()
            prefs.edit().putString("c$source", pseudo).apply()
            if (sauts > 0) diffuser(relais)
            if (nouveau) vider()
            affichage?.invoke()
            return
        }
        if (d.size < 13) return
        val mid = u(d, 11)

        if (type == 2) {
            livres.add("$dest-$mid")
            garde.values.removeAll { it.first[1].toInt() == 0 && u(it.first, 9) == dest &&
                u(it.first, 7) == source && u(it.first, 11) == mid }
            if (dest == code) lignes.filter { it.mid == mid }.forEach { it.ok = true }
            else { garder(d); if (sauts > 0) diffuser(relais) }
            change()
            return
        }
        if (d.size < 16) return
        val cle = "$source-$mid"
        if (dest != 0 && cle in livres) return
        garder(d)
        if (dest != code && sauts > 0) diffuser(relais)
        if ((dest == 0 || dest == code) && cle !in livres) {
            val parts = garde.values.map { it.first }
                .filter { it[1].toInt() == 0 && u(it, 9) == source && u(it, 11) == mid }
                .distinctBy { it[13] }.sortedBy { it[13] }
            if (parts.size == d[14].toInt()) {
                var octets = ByteArray(0)
                parts.forEach { octets += it.copyOfRange(15, it.size) }
                val message = String(octets)
                livres.add(cle)
                noter("${nom(source)} : $message")
                notifs.notify(numero++, notification("msg", "Message de ${nom(source)}", message))
                if (dest == code) {
                    garde.values.removeAll { it.first[1].toInt() == 0 && u(it.first, 9) == source && u(it.first, 11) == mid }
                    val accuse = paquet(2, source, ByteBuffer.allocate(2).putShort(mid.toShort()).array())
                    garder(accuse)
                    diffuser(accuse)
                }
            }
        }
        change()
    }

    private val recepteur = object : ScanCallback() {
        override fun onScanResult(t: Int, r: ScanResult) {
            recevoir(r.scanRecord?.getManufacturerSpecificData(0xFFFF) ?: return)
        }
        override fun onScanFailed(e: Int) = noter("Erreur d'écoute $e")
    }

    private fun diffuser(p: ByteArray) {
        if (file.any { it.copyOfRange(2, 6).contentEquals(p.copyOfRange(2, 6)) }) return
        if (p[1].toInt() == 1) file.addFirst(p) else file.addLast(p)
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
            override fun onStartFailure(e: Int) = noter("Erreur d'envoi $e")
        }
        emetteur.startAdvertising(reglages, donnees, suivi)
        main.postDelayed({
            if (adapter?.isEnabled == true) emetteur.stopAdvertising(suivi)
            emet = false
            suivant()
        }, if (p[1].toInt() == 1) 1200L else 2000L)
    }

    override fun onDestroy() {
        ecrire.run()
        main.removeCallbacksAndMessages(null)
        if (adapter?.isEnabled == true) adapter.bluetoothLeScanner?.stopScan(recepteur)
        instance = null
        super.onDestroy()
    }
}
