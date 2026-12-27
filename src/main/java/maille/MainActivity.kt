package maille

import android.Manifest.permission.*
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private var ouvert: Int? = null        // null = liste, 0 = Tous, sinon le contact
    private lateinit var liste: LinearLayout
    private lateinit var discussion: LinearLayout
    private lateinit var entete: TextView
    private lateinit var journal: TextView
    private lateinit var saisie: EditText
    private val prefs by lazy { getSharedPreferences("maille", MODE_PRIVATE) }

    private fun colonne() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun bouton(t: String, action: () -> Unit) =
        Button(this).apply { text = t; isAllCaps = false; setOnClickListener { action() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        liste = colonne()
        entete = TextView(this)
        journal = TextView(this).apply { textSize = 18f }
        saisie = EditText(this).apply { hint = "Message (120 octets max)" }
        discussion = colonne().apply {
            addView(bouton("← Conversations") { ouvrir(null) })
            addView(entete); addView(saisie)
            addView(bouton("Envoyer") { envoyer() })
            addView(journal)
        }
        setContentView(ScrollView(this).apply {
            addView(colonne().apply { setPadding(32, 32, 32, 32); addView(liste); addView(discussion) })
        })
        requestPermissions(arrayOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS), 1)
        if (prefs.getString("pseudo", "")!!.isEmpty()) demanderPseudo()
    }

    private fun ouvrir(c: Int?) { ouvert = c; saisie.text.clear(); afficher() }

    private fun envoyer() {
        val c = ouvert ?: return
        val t = couper(saisie.text.toString(), 120)
        val s = MailleService.instance ?: return
        if (t.isEmpty()) return
        val erreur = s.envoyer(c, t)
        if (erreur == null) saisie.text.clear()
        else Toast.makeText(this, erreur, Toast.LENGTH_LONG).show()
    }

    @Deprecated("Retour")
    override fun onBackPressed() { if (ouvert != null) ouvrir(null) else super.onBackPressed() }

    private fun demanderPseudo() {
        val champ = EditText(this)
        AlertDialog.Builder(this).setTitle("Choisis ton pseudo").setView(champ).setCancelable(false)
            .setPositiveButton("OK") { _, _ ->
                val p = court(champ.text.toString())
                if (p.isEmpty()) demanderPseudo()
                else { prefs.edit().putString("pseudo", p).apply(); demarrer() }
            }.show()
    }

    private fun demarrer() {
        if (prefs.getString("pseudo", "")!!.isNotEmpty() &&
            checkSelfPermission(BLUETOOTH_SCAN) == PERMISSION_GRANTED &&
            checkSelfPermission(BLUETOOTH_ADVERTISE) == PERMISSION_GRANTED)
            startForegroundService(Intent(this, MailleService::class.java))
    }

    private fun afficher() {
        val s = MailleService.instance
        val c = ouvert
        title = "${prefs.getString("pseudo", "")} : ${s?.contacts?.size ?: 0} à proximité"
        liste.visibility = if (c == null) View.VISIBLE else View.GONE
        discussion.visibility = if (c == null) View.GONE else View.VISIBLE
        if (s == null) return
        if (c == null) {
            liste.removeAllViews()
            liste.addView(bouton("Tous (non chiffré)") { ouvrir(0) })
            prefs.all.keys.filter { it.matches(Regex("c\\d+")) }.map { it.drop(1).toInt() }
                .sortedBy { if (it in s.contacts) 0 else 1 }
                .forEach { n ->
                    val etat = if (n in s.contacts) "● " else "○ "
                    liste.addView(bouton(etat + "${s.nom(n)} #%04X".format(n)) { ouvrir(n) })
                }
            liste.addView(bouton("Arrêter Maille") {
                stopService(Intent(this, MailleService::class.java))
                finish()
            })
        } else {
            entete.text = if (c == 0) "Tous : lisible par tous, non chiffré" else {
                val code = s.securite(c)
                s.nom(c) + if (code == null) " : en attente de sa clé…" else " : chiffré 🔒\nCode de sécurité : $code"
            }
            journal.text = s.texte(c)
        }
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
