package com.starpilot.auto.nav

import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template

/** Destination search: saved places first, then StarPilot's search results. */
internal class SearchScreen(context: CarContext, private val controller: NavController, initialQuery: String?) : Screen(context) {
    private var query = initialQuery.orEmpty()
    private var results: List<NavPlace>? = null
    private var loading = false
    private var problem: String? = null
    private var selecting = false
    private var searchId = 0L

    init {
        if (query.trim().length >= 2) submit(query)
    }

    private fun submit(text: String) {
        val q = text.trim()
        if (q.length < 2) {
            CarToast.makeText(carContext, "Enter at least two characters", CarToast.LENGTH_SHORT).show()
            return
        }
        query = q
        loading = true
        problem = null
        val id = SystemClock.elapsedRealtime().also { searchId = it }
        invalidate()
        controller.search(q) { found, error ->
            if (id != searchId) return@search
            loading = false
            results = found
            problem = error
            invalidate()
        }
    }

    private fun choose(place: NavPlace) {
        if (selecting) return
        selecting = true
        invalidate()
        controller.select(place) { error ->
            selecting = false
            if (error != null) {
                CarToast.makeText(carContext, error.take(120), CarToast.LENGTH_LONG).show()
                invalidate()
            } else {
                screenManager.popToRoot()
            }
        }
    }

    private fun subtitle(place: NavPlace): String {
        val parts = mutableListOf<String>()
        controller.predictedPosition(SystemClock.elapsedRealtime())?.first?.let { ego ->
            val metric = controller.status?.isMetric ?: false
            parts += Maneuvers.spokenDistance(MapMath.distance(ego, place.point), metric)
                .replace(" meters", " m").replace(" kilometers", " km").replace(" miles", " mi").replace(" mile", " mi").replace(" feet", " ft")
        }
        place.label?.let { parts += it }
        place.address?.let { parts += it }
        return parts.joinToString(" · ").ifBlank { "Navigate here" }
    }

    override fun onGetTemplate(): Template {
        val builder = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { query = searchText }
            override fun onSearchSubmitted(searchText: String) = submit(searchText)
        }).setHeaderAction(Action.BACK).setSearchHint("Search for a place").setShowKeyboardByDefault(false)
        if (query.isNotBlank()) builder.setInitialSearchText(query)
        if (loading || selecting) return builder.setLoading(true).build()
        val list = ItemList.Builder()
        val status = controller.status
        val places = results ?: ((status?.favorites.orEmpty()) + (status?.recents.orEmpty())).distinctBy { it.name to it.point }
        if (problem != null) list.addItem(Row.Builder().setTitle("Search unavailable").addText(problem!!.take(120)).build())
        places.take(6).forEach { place ->
            list.addItem(Row.Builder().setTitle(place.name).addText(subtitle(place)).setOnClickListener { choose(place) }.build())
        }
        if (places.isEmpty() && problem == null) {
            list.addItem(Row.Builder().setTitle(if (results == null) "Search for a destination" else "No places found")
                .addText(if (results == null) "Saved places from Galaxy appear here" else "Try a different name or address").build())
        }
        return builder.setItemList(list.build()).build()
    }
}
