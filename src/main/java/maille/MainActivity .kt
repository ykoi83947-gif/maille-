package maille

import android.Manifest.permission.*
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.widget.*

class MainActivity : Activity() {
    private lateinit var journal: TextView
    private lateinit var cible: Button
    private var dest = 0
    private val prefs by lazy { getSharedPreferences("maille", MODE_PRIVATE) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        journal = TextView(this).apply { textSize = 18f }
        cible = Button(this).apply { text = "À : tous"; setOnClickListener { choisir() } }
        val saisie = EditText(this).apply { hint = "Message (120 octets max)" }
        val envoyer = Button(this).apply { text = "Envoyer" }
        val arreter = Button(this).apply { text = "Arrêter Maille" }
        envoyer.setOnClickListener {
            val t = couper(saisie.text.toString(), 120)
            if (t.isEmpty()) return@setOnClickListener
            if (MailleService.instance?.envoyer(dest, t) == true) saisie.text.clear()
            else Toast.makeText(this, "Active le Bluetooth et autorise Maille.", Toast.LENGTH_LONG).show()
        }
        arreter.setOnClickListener {
            stopService(Intent(this, MailleService::class.java))
            finish()
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(cible); addView(saisie); addView(envoyer); addView(arreter)
            addView(ScrollView(this@MainActivity).apply { addView(journal) })
        })
        requestPermissions(arrayOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS), 1)
        if (prefs.getString("pseudo", "")!!.isEmpty()) demanderPseudo()
    }

    private fun demanderPseudo() {
        val champ = EditText(this)
        AlertDialog.Builder(this).setTitle("Choisis ton pseudo").setView(champ).setCancelable(false)
            .setPositiveButton("OK") { _, _ ->
                val p = court(champ.text.toString())
                if (p.isEmpty()) demanderPseudo()
                else { prefs.edit().putString("pseudo", p).apply(); demarrer() }
            }.show()
    }

    private fun choisir() {
        val s = MailleService.instance ?: return
        val connus = prefs.all.keys.filter { it.matches(Regex("c\\d+")) }.map { it.drop(1).toInt() }
        val codes = listOf(0) + connus.sortedBy { if (it in s.contacts) 0 else 1 }
        val noms = codes.map {
            if (it == 0) "Tous"
            else (if (it in s.contacts) "● " else "○ ") + "${s.nom(it)} #%04X".format(it)
        }
        AlertDialog.Builder(this).setTitle("Contacts")
            .setItems(noms.toTypedArray()) { _, i ->
                dest = codes[i]
                cible.text = "À : ${noms[i]}"
            }.show()
    }

    private fun demarrer() {
        if (prefs.getString("pseudo", "")!!.isNotEmpty() &&
            checkSelfPermission(BLUETOOTH_SCAN) == PERMISSION_GRANTED &&
            checkSelfPermission(BLUETOOTH_ADVERTISE) == PERMISSION_GRANTED)
            startForegroundService(Intent(this, MailleService::class.java))
    }

    private fun afficher() {
        val proches = MailleService.instance?.contacts?.size ?: 0
        title = "${prefs.getString("pseudo", "")} : $proches à proximité"
        journal.text = MailleService.instance?.texte() ?: ""
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) = demarrer()

    override fun onResume() {
        super.onResume()
        MailleService.affichage = { afficher() }
        demarrer()
        afficher()
    }

    override fun onPause() { MailleService.affichage = null; super.onPause() }
}
