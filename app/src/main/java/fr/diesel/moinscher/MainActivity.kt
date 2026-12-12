package fr.diesel.moinscher

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Station(
    val enseigne: String,
    val adresse: String,
    val ville: String,
    val cp: String,
    val lat: Double,
    val lon: Double,
    val prix: Double,
    val maj: String,
    val distanceKm: Double
)

class MainActivity : Activity() {

    companion object {
        private const val RAYON_PROCHE_KM = 35     // onglet « Plus proches »
        private const val RAYON_PRIX_KM = 75       // onglet « Moins chères »
        private const val NB_MOINS_CHERES = 100    // nombre de stations affichées par prix
        private const val PRIX_RECENTS_JOURS = 7   // ignore les prix non mis à jour depuis 7 jours
        private const val PAGE = 100               // maximum autorisé par l'API par requête
        private const val MAX_STATIONS = 600       // sécurité pour les grandes villes
        private const val REQ_LOC = 42
        private const val API =
            "https://data.economie.gouv.fr/api/explore/v2.1/catalog/datasets/" +
                "prix-des-carburants-en-france-flux-instantane-v2/records"
        // Référentiel des enseignes (data.gouv.fr, © Chiffrex & contributeurs OpenStreetMap, licence ODbL)
        private const val URL_ENSEIGNES =
            "https://www.data.gouv.fr/fr/datasets/r/0207ded0-2d19-47af-b1a6-62915ec1b721"
        private const val FICHIER_ENSEIGNES = "enseignes.csv"
        private const val ENSEIGNES_MAX_AGE_MS = 7L * 24 * 3600 * 1000  // rafraîchi une fois par semaine
        private const val VERT = "#1B5E20"
        private const val ORANGE = "#E65100"
    }

    private enum class Tri { DISTANCE, PRIX }

    private lateinit var nearestPrice: TextView
    private lateinit var nearestInfo: TextView
    private lateinit var cheapestPrice: TextView
    private lateinit var cheapestInfo: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnDistance: Button
    private lateinit var btnPrix: Button
    private lateinit var btnRefresh: Button
    private lateinit var list: ListView

    private val main = Handler(Looper.getMainLooper())
    private var proches: List<Station> = emptyList()      // ≤ 35 km, triées par distance
    private var moinsCheres: List<Station> = emptyList()  // ≤ 75 km, triées par prix
    private var affichees: List<Station> = emptyList()
    private var minProches = 0.0
    private var minCheres = 0.0
    private var tri = Tri.DISTANCE
    private var locationListener: LocationListener? = null
    @Volatile private var enseignes: Map<String, String> = emptyMap()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        nearestPrice = findViewById(R.id.nearestPrice)
        nearestInfo = findViewById(R.id.nearestInfo)
        cheapestPrice = findViewById(R.id.cheapestPrice)
        cheapestInfo = findViewById(R.id.cheapestInfo)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        btnDistance = findViewById(R.id.btnDistance)
        btnPrix = findViewById(R.id.btnPrix)
        btnRefresh = findViewById(R.id.btnRefresh)
        list = findViewById(R.id.list)

        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> ouvrirNavigation(affichees[pos]) }
        findViewById<View>(R.id.cardNearest).setOnClickListener {
            proches.firstOrNull()?.let { ouvrirNavigation(it) }
        }
        findViewById<View>(R.id.cardCheapest).setOnClickListener {
            moinsCheres.firstOrNull()?.let { ouvrirNavigation(it) }
        }
        btnDistance.setOnClickListener { changerTri(Tri.DISTANCE) }
        btnPrix.setOnClickListener { changerTri(Tri.PRIX) }
        btnRefresh.setOnClickListener { demarrer() }

        majBoutons()
        demarrer()
    }

    // ---------- Classement ----------

    private fun changerTri(t: Tri) {
        tri = t
        majBoutons()
        appliquerTri()
        list.setSelection(0)
    }

    private fun majBoutons() {
        fun style(b: Button, actif: Boolean) {
            b.backgroundTintList = ColorStateList.valueOf(Color.parseColor(if (actif) VERT else "#E0E0E0"))
            b.setTextColor(if (actif) Color.WHITE else Color.parseColor("#333333"))
        }
        style(btnDistance, tri == Tri.DISTANCE)
        style(btnPrix, tri == Tri.PRIX)
    }

    private fun appliquerTri() {
        affichees = if (tri == Tri.DISTANCE) proches else moinsCheres
        adapter.notifyDataSetChanged()
    }

    // ---------- Localisation ----------

    private fun demarrer() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOC
            )
            return
        }
        chargement("Recherche de votre position…")
        obtenirPosition()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOC) {
            if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) demarrer()
            else erreur("Autorisez la localisation pour trouver les stations autour de vous.")
        }
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun obtenirPosition() {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true)
        if (providers.isEmpty()) {
            erreur("La localisation est désactivée. Activez-la puis appuyez sur ↻.")
            return
        }

        // Position récente connue (moins de 2 min) : utilisation immédiate
        val derniere = providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
        if (derniere != null && System.currentTimeMillis() - derniere.time < 2 * 60 * 1000) {
            chercherStations(derniere)
            return
        }

        var recu = false
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (recu) return
                recu = true
                lm.removeUpdates(this)
                chercherStations(location)
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        locationListener = listener
        for (p in providers) {
            if (p == LocationManager.PASSIVE_PROVIDER) continue
            runCatching { lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper()) }
        }
        main.postDelayed({
            if (!recu) {
                recu = true
                lm.removeUpdates(listener)
                if (derniere != null) chercherStations(derniere)
                else erreur("Impossible d'obtenir votre position. Réessayez à l'extérieur.")
            }
        }, 20_000)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        locationListener?.let {
            (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(it)
        }
    }

    // ---------- API prix-carburants (data.economie.gouv.fr) ----------

    private fun chercherStations(pos: Location) {
        chargement("Recherche des stations autour de vous…")
        Thread {
            try {
                if (enseignes.isEmpty()) enseignes = chargerEnseignes()
                val lat = pos.latitude
                val lon = pos.longitude
                // 1) toutes les stations à 35 km (pour le classement par distance)
                val p = appelerApi(lat, lon, RAYON_PROCHE_KM, MAX_STATIONS)
                    .sortedWith(compareBy({ it.distanceKm }, { it.prix }))
                // 2) les moins chères à 75 km (la requête est déjà triée par prix)
                val c = appelerApi(lat, lon, RAYON_PRIX_KM, NB_MOINS_CHERES)
                    .sortedWith(compareBy({ it.prix }, { it.distanceKm }))
                main.post { afficher(p, c) }
            } catch (e: Exception) {
                main.post { erreur("Erreur réseau : ${e.message ?: "inconnue"}") }
            }
        }.start()
    }

    private fun appelerApi(lat: Double, lon: Double, rayonKm: Int, max: Int): List<Station> {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -PRIX_RECENTS_JOURS) }
        val depuis = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        val point = String.format(Locale.US, "POINT(%.6f %.6f)", lon, lat)
        val where = "gazole_prix is not null" +
            " and gazole_maj >= date'$depuis'" +
            " and within_distance(geom, geom'$point', ${rayonKm}km)"

        val out = ArrayList<Station>()
        var offset = 0
        while (offset < max) {
            val url = API +
                "?select=" + enc("id,adresse,ville,cp,geom,gazole_prix,gazole_maj") +
                "&where=" + enc(where) +
                "&order_by=" + enc("gazole_prix asc, id asc") +
                "&limit=${minOf(PAGE, max - offset)}&offset=$offset"
            val recus = lirePage(url, lat, lon, out)
            if (recus < minOf(PAGE, max - offset)) break
            offset += PAGE
        }
        return out
    }

    /** Lit une page de résultats, ajoute les stations à [out] et renvoie le nombre de lignes reçues. */
    private fun lirePage(url: String, lat: Double, lon: Double, out: MutableList<Station>): Int {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Accept", "application/json")
        try {
            val code = conn.responseCode
            if (code != 200) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                throw Exception("HTTP $code ${err.take(150)}")
            }
            val body = conn.inputStream.bufferedReader().readText()
            val results = JSONObject(body).getJSONArray("results")
            for (i in 0 until results.length()) {
                val o = results.getJSONObject(i)
                val geom = o.optJSONObject("geom") ?: continue
                val sLat = geom.optDouble("lat")
                val sLon = geom.optDouble("lon")
                val prix = o.optDouble("gazole_prix")
                if (sLat.isNaN() || sLon.isNaN() || prix.isNaN() || prix <= 0) continue
                val id = o.optString("id")
                out.add(
                    Station(
                        enseigne = enseignes[id].orEmpty(),
                        adresse = o.optString("adresse").ifBlank { "Adresse inconnue" }.capitaliser(),
                        ville = o.optString("ville").capitaliser(),
                        cp = o.optString("cp"),
                        lat = sLat,
                        lon = sLon,
                        prix = prix,
                        maj = o.optString("gazole_maj"),
                        distanceKm = distanceKm(lat, lon, sLat, sLon)
                    )
                )
            }
            return results.length()
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- Enseignes (Carrefour, TotalEnergies, E.Leclerc…) ----------

    /** Charge la table id station → enseigne. Téléchargée au plus une fois par semaine, sinon lue en cache. */
    private fun chargerEnseignes(): Map<String, String> {
        val cache = File(filesDir, FICHIER_ENSEIGNES)
        val perime = !cache.exists() || System.currentTimeMillis() - cache.lastModified() > ENSEIGNES_MAX_AGE_MS
        if (perime) {
            try {
                val conn = URL(URL_ENSEIGNES).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = true
                try {
                    if (conn.responseCode == 200) {
                        val tmp = File(filesDir, "$FICHIER_ENSEIGNES.tmp")
                        conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                        if (tmp.length() > 10_000) tmp.renameTo(cache) else tmp.delete()
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                // pas grave : on garde l'ancien cache s'il existe
            }
        }
        if (!cache.exists()) return emptyMap()
        val map = HashMap<String, String>(12_000)
        runCatching {
            cache.bufferedReader().useLines { lignes ->
                lignes.drop(1).forEach { ligne ->
                    val cols = decouperCsv(ligne)
                    if (cols.size >= 2 && cols[1].isNotBlank()) map[cols[0].trim()] = cols[1].trim()
                }
            }
        }
        return map
    }

    /** Découpe une ligne CSV (séparateur virgule, champs éventuellement entre guillemets). */
    private fun decouperCsv(ligne: String): List<String> {
        val out = ArrayList<String>(8)
        val sb = StringBuilder()
        var guillemets = false
        var i = 0
        while (i < ligne.length) {
            val c = ligne[i]
            when {
                c == '"' && guillemets && i + 1 < ligne.length && ligne[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> guillemets = !guillemets
                c == ',' && !guillemets -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    private fun Station.nom(): String = if (enseigne.isNotBlank()) enseigne else "Station"

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun String.capitaliser(): String =
        lowercase(Locale.FRANCE).split(" ").joinToString(" ") { mot ->
            mot.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.FRANCE) else it.toString() }
        }

    // ---------- Affichage ----------

    private fun prixTexte(p: Double) = String.format(Locale.FRANCE, "%.3f €", p)

    private fun kmTexte(d: Double) =
        if (d < 10) String.format(Locale.FRANCE, "%.1f km", d) else String.format(Locale.FRANCE, "%.0f km", d)

    private fun majTexte(maj: String): String {
        // Format reçu : 2026-11-14T09:30:00+00:00 → "14/11 09:30"
        if (maj.length < 16) return ""
        return "${maj.substring(8, 10)}/${maj.substring(5, 7)} ${maj.substring(11, 16)}"
    }

    private fun afficher(p: List<Station>, c: List<Station>) {
        proches = p
        moinsCheres = c
        progress.visibility = View.GONE
        btnRefresh.isEnabled = true

        val proche = p.firstOrNull()
        val moinsCher = c.firstOrNull()
        minProches = p.minOfOrNull { it.prix } ?: 0.0
        minCheres = moinsCher?.prix ?: 0.0

        nearestPrice.text = proche?.let { prixTexte(it.prix) } ?: "—"
        nearestInfo.text = proche?.let { "${it.nom()} · ${it.ville}\n${kmTexte(it.distanceKm)}" } ?: "Aucune à $RAYON_PROCHE_KM km"
        cheapestPrice.text = moinsCher?.let { prixTexte(it.prix) } ?: "—"
        cheapestInfo.text = moinsCher?.let { "${it.nom()} · ${it.ville}\n${kmTexte(it.distanceKm)}" } ?: "Aucune à $RAYON_PRIX_KM km"

        status.text = when {
            proche == null && moinsCher == null ->
                "Aucune station avec un prix diesel récent dans un rayon de $RAYON_PRIX_KM km."
            proche != null && moinsCher != null && proche.prix - moinsCher.prix > 0.0005 ->
                String.format(
                    Locale.FRANCE,
                    "Le moins cher (à %s) fait économiser %.2f € sur 50 L par rapport au plus proche",
                    kmTexte(moinsCher.distanceKm), (proche.prix - moinsCher.prix) * 50
                )
            proche != null && moinsCher != null -> "Le plus proche est aussi le moins cher !"
            else -> ""
        }
        appliquerTri()
        list.setSelection(0)
    }

    private fun chargement(msg: String) {
        progress.visibility = View.VISIBLE
        btnRefresh.isEnabled = false
        status.text = msg
    }

    private fun erreur(msg: String) {
        progress.visibility = View.GONE
        btnRefresh.isEnabled = true
        status.text = msg
    }

    private fun ouvrirNavigation(s: Station) {
        val label = Uri.encode("${s.nom()} ${s.adresse}, ${s.ville}")
        val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:${s.lat},${s.lon}?q=${s.lat},${s.lon}($label)"))
        try {
            startActivity(geo)
        } catch (e: Exception) {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/dir/?api=1&destination=${s.lat},${s.lon}")
                )
            )
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = affichees.size
        override fun getItem(position: Int) = affichees[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_station, parent, false)
            val s = affichees[position]
            v.findViewById<TextView>(R.id.rank).text = "${position + 1}"
            v.findViewById<TextView>(R.id.title).text = s.nom()
            v.findViewById<TextView>(R.id.subtitle).text =
                "${s.adresse}, ${s.ville}\n${kmTexte(s.distanceKm)} · maj ${majTexte(s.maj)}"

            // Prix + écart avec le moins cher de la zone
            val ecart = s.prix - (if (tri == Tri.DISTANCE) minProches else minCheres)
            val prixView = v.findViewById<TextView>(R.id.price)
            prixView.gravity = Gravity.END
            if (ecart < 0.0005) {
                prixView.text = "${prixTexte(s.prix)}\nmeilleur prix"
                prixView.setTextColor(Color.parseColor(VERT))
            } else {
                prixView.text = prixTexte(s.prix) + String.format(Locale.FRANCE, "\n+%.3f", ecart)
                prixView.setTextColor(Color.parseColor(if (ecart <= 0.03) VERT else ORANGE))
            }
            return v
        }
    }
}
