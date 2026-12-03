package io.github.crackster.slgr

import android.content.Context
import kotlin.math.cos
import kotlin.math.sqrt

/** The nearest town, from a list inside the app (GeoNames, towns above 15000 people). Never asks the internet. */
object PlaceNames {
    private const val KM_PER_DEGREE = 111.32

    class Place(val lat: Double, val lon: Double, val name: String, val country: String)

    private var places: List<Place>? = null

    /** Background thread: the first call reads the list. Empty if there is no town within 100 km. */
    @Synchronized
    fun label(context: Context, lat: Double, lon: Double): String {
        val list = places ?: context.assets.open("places.tsv").bufferedReader().useLines { parse(it) }.also { places = it }
        return label(list, lat, lon)
    }

    fun parse(lines: Sequence<String>): List<Place> = lines.mapNotNull { line ->
        val c = line.split('\t')
        if (c.size < 4) null else Place(c[0].toDouble(), c[1].toDouble(), c[2], c[3])
    }.toList()

    fun label(list: List<Place>, lat: Double, lon: Double): String {
        var best: Place? = null
        var bestKm = 100.0
        val narrow = cos(Math.toRadians(lat))   // degrees of longitude get narrower towards the poles
        for (p in list) {
            val north = (p.lat - lat) * KM_PER_DEGREE
            if (north > bestKm || north < -bestKm) continue
            val east = ((p.lon - lon + 540) % 360 - 180) * KM_PER_DEGREE * narrow
            val km = sqrt(north * north + east * east)
            if (km < bestKm) {
                best = p
                bestKm = km
            }
        }
        val p = best ?: return ""
        return if (bestKm < 5) "${p.name}, ${p.country}" else "${bestKm.toInt()} km from ${p.name}, ${p.country}"
    }
}
