package com.evofactory.homeboard

import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import org.json.JSONObject

/** A dashboard of Home Assistant, by its [urlPath]: null for its default one, Overview */
class HaDashboardInfo(val urlPath: String?, val title: String) {
    /** How it's saved in the settings: its url path, or "" for the default one */
    val key get() = urlPath.orEmpty()
}

/**
 * A dashboard as the Assistant tab shows it: its [views], each a list of cards, the [names] its
 * cards give entities in place of their own, and the types of the cards it can't show, e.g.
 * markdown or custom cards, once each.
 */
class HaDashboard(val views: List<DashboardView>, val names: Map<String, String>, val skipped: List<String>) {
    /** Every entity on it, to follow */
    val entityIds
        get() = views.flatMap { view ->
            view.cards.flatMap { card -> card.ids.filterNot(::isGraphKey) + card.graphs.values.flatMap { graph -> graph.entities.map { it.id } } }
        }.distinct()
    val cardCount get() = views.sumOf { it.cards.size }

    /**
     * Its views with the one keyed [lead] first, the others in their order (the user's choice,
     * 2026-12-02: the Assistant tab's dashboard can put one of its views forward)
     */
    fun viewsLedBy(lead: String?): List<DashboardView> {
        val first = views.firstOrNull { it.key == lead } ?: return views
        return listOf(first) + views.filter { it.key != lead }
    }
}

/** A view (page) of a dashboard: known by its [key], its url path in Home Assistant or else its place; shown by its [icon] where it has one, as Home Assistant does */
class DashboardView(val key: String, val title: String, val icon: String?, val cards: List<SensorCard>)

/**
 * A heading of a card or of a part of it: Home Assistant's heading card shows an [icon] before it,
 * and its "subtitle" style ([small]) is smaller than its "title" style, as other cards' titles are
 */
data class CardTitle(val text: String, val icon: String? = null, val small: Boolean = false)

/** A tile card's trend graph: its entity's history over the last [hours], in the tile's [color] if it has one */
class HaTrend(val hours: Double, val color: Color?)

/**
 * What the Assistant tab and the Home tab's panel show of Home Assistant: each a [dashboard] (its
 * key, see [HaDashboardInfo.key]) or, if null, the sensors and actions chosen; the Assistant tab
 * with or without the [bottomRow], each with its sections in columns or not.
 */
data class HaDisplay(
    val dashboard: String? = null,
    val bottomRow: Boolean = false,
    val sectionColumns: Boolean = false,
    val homeDashboard: String? = null,
    val homeColumns: Boolean = true,
    // The view of the Assistant tab's dashboard shown first, before the others (its DashboardView.key); null for its first one
    val leadView: String? = null,
) {
    /** The dashboards to read, each once */
    val dashboards get() = listOfNotNull(dashboard, homeDashboard).distinct()
}

/** The dashboard [key] as Home Assistant's lovelace/config wants it: no url path for the default one */
fun dashboardUrlPath(key: String): String? = key.ifEmpty { null }

/**
 * Reads a dashboard's layout as Home Assistant stores it ([config]) into cards for the Assistant
 * tab. Null for a dashboard Home Assistant builds itself (a "strategy"): there's no layout to read.
 *
 * Each block of the dashboard becomes one card, as Home Assistant shows it: a section, in a view
 * of sections, or else a card at the view's top level, stacks and grids flattened. A heading (or
 * titled card) at a block's top titles the card, and later ones head their part of it (see
 * [SensorCard.subtitles]). A weather forecast shows inside its block, or as a weather card when
 * it's alone. A gauge shows as a bar, in its colors, and a history graph as charts and timelines. The badges are a card at the top. Cards it can't show are listed in
 * [HaDashboard.skipped].
 */
fun parseDashboard(config: JSONObject?): HaDashboard? {
    if (config == null || config.has("strategy")) return null
    val names = mutableMapOf<String, String>()
    val skipped = linkedSetOf<String>()
    val views = config.optJSONArray("views").objects().mapIndexedNotNull { index, view ->
        if (view.has("strategy")) {
            skipped += "view built by Home Assistant"
            return@mapIndexedNotNull null
        }
        val cards = CardBuilder("v$index", names, skipped)
        // The view's badges first: entities shown at its top
        view.optJSONArray("badges")?.let { badges ->
            badges.items().forEach { cards.add(entityOf(it)) }
            cards.close()
        }
        // A section is one block, whatever it holds; so is each card of a view without sections
        view.optJSONArray("sections").objects().forEach { section ->
            section.optJSONArray("cards").objects().forEach(cards::read)
            cards.close()
        }
        view.optJSONArray("cards").objects().forEach { card ->
            cards.read(card)
            cards.close()
        }
        val title = view.string("title") ?: view.string("path") ?: "View ${index + 1}"
        DashboardView(view.string("path") ?: "$index", title, view.string("icon"), cards.cards).takeIf { it.cards.isNotEmpty() }
    }
    return HaDashboard(views, names, skipped.toList())
}

private class CardBuilder(private val prefix: String, private val names: MutableMap<String, String>, private val skipped: MutableSet<String>) {
    val cards = mutableListOf<SensorCard>()
    private var title: CardTitle? = null
    private val ids = mutableListOf<String>()
    private val subtitles = mutableMapOf<Int, CardTitle>()
    private val gauges = mutableMapOf<Int, HaGauge>()
    private val graphs = mutableMapOf<String, HaGraph>()
    private val trends = mutableMapOf<Int, HaTrend>()
    private val presets = mutableMapOf<Int, List<String>>()
    private val labels = mutableMapOf<Int, String>()
    private val splits = mutableMapOf<Int, CardTitle>()

    /**
     * An entity, in its place: one shown twice in a block shows twice, as on the dashboard (a stack
     * repeating an entity of its section used to come out empty). Its place in [ids], null if it isn't an entity.
     */
    fun add(id: String?, name: String? = null): Int? {
        if (id == null || !id.contains('.')) return null
        ids += id
        if (name != null) {
            names[id] = name
            labels[ids.size - 1] = name
        }
        return ids.size - 1
    }

    /** Ends the card being built, if it has anything; a heading with nothing after it is dropped */
    fun close() {
        if (ids.isNotEmpty()) {
            cards += SensorCard(
                "$prefix-${cards.size}", title?.text.orEmpty(), ids.toList(), subtitles.filterKeys { it < ids.size }, gauges.toMap(), graphs.toMap(),
                titleIcon = title?.icon, titleSmall = title?.small == true, trends = trends.toMap(), presets = presets.toMap(), labels = labels.toMap(),
                splits = splits.filterKeys { it < ids.size },
            )
        }
        title = null
        ids.clear()
        subtitles.clear()
        gauges.clear()
        graphs.clear()
        trends.clear()
        presets.clear()
        labels.clear()
        splits.clear()
    }

    /**
     * A heading: the card's title at its top, otherwise the title of the part that follows. An icon
     * alone is a heading too. The user's rules (2026-12-02), for any card's title: "(Fans)" shows as
     * "Fans" in the smaller subtitle style, and "[Fans]" as "Fans" at a title's size, starting a card
     * of its own below the one before (in the same column), unless it's the first.
     */
    private fun heading(text: String?, icon: String? = null, small: Boolean = false) {
        if (text == null && icon == null) return
        val (words, mark) = cardTitleMark(text.orEmpty())
        val heading = CardTitle(words, icon, mark == CardTitleMark.Small || (mark == null && small))
        when {
            ids.isEmpty() && subtitles.isEmpty() && splits.isEmpty() && title == null -> title = heading
            mark == CardTitleMark.Split -> splits[ids.size] = heading
            else -> subtitles[ids.size] = heading
        }
    }

    fun read(card: JSONObject) {
        when (val type = card.optString("type")) {
            "heading" -> {
                // "title" by default, or the smaller "subtitle"
                heading(card.string("heading"), card.string("icon"), card.string("heading_style") == "subtitle")
                card.optJSONArray("badges")?.items()?.forEach { add(entityOf(it)) }
            }
            in Stacks -> {
                heading(card.string("title"))
                card.optJSONArray("cards").objects().forEach(::read)
            }
            "conditional" -> card.optJSONObject("card")?.let(::read)
            "weather-forecast" -> add(card.string("entity"), card.string("name"))
            in ListCards -> {
                heading(card.string("title"))
                card.optJSONArray("entities")?.items()?.forEach { row ->
                    add(entityOf(row), (row as? JSONObject)?.string("name"))
                }
            }
            "gauge" -> {
                add(card.string("entity"), card.string("name"))?.let { place -> gauges[place] = parseGauge(card) }
            }
            "history-graph" -> {
                heading(card.string("title"))
                val graph = parseGraph(card)
                if (graph.entities.isEmpty()) return
                // In the card's entities, in its place
                val key = "graph:${graphs.size}"
                ids += key
                graphs[key] = graph
            }
            "tile" -> {
                val id = card.string("entity") ?: return run { skipped += type }
                val place = add(id, card.string("name")) ?: return
                // Its trend graph feature, the only one shown: the others are controls the tile offers
                val trend = card.optJSONArray("features").objects().firstOrNull { it.string("type") == "trend-graph" }
                if (trend != null) {
                    trends[place] = HaTrend(trend.optDouble("hours_to_show").takeIf { it > 0 } ?: 24.0, haColor(card.string("color")))
                }
                // The presets its climate-preset-modes feature lists: without a list, all of the entity's show
                val presetFeature = card.optJSONArray("features").objects().firstOrNull { it.string("type") == "climate-preset-modes" }
                val presetList = presetFeature?.optJSONArray("preset_modes")?.items()?.filterIsInstance<String>().orEmpty()
                if (presetList.isNotEmpty()) presets[place] = presetList
            }
            in EntityCards -> {
                val id = card.string("entity")
                // Without an entity, e.g. a button that opens another page: nothing to show
                if (id != null) add(id, card.string("name")) else skipped += type
            }
            else -> skipped += type.ifEmpty { "card without a type" }
        }
    }
}

private val Stacks = setOf("vertical-stack", "horizontal-stack", "grid")

// Cards listing entities, as strings or { entity, name } rows
private val ListCards = setOf("entities", "glance")

// Cards showing one entity: shown as its reading, or a button for scenes, scripts and buttons
private val EntityCards = setOf(
    "entity", "sensor", "button", "entity-button", "light", "thermostat", "humidifier",
    "alarm-panel", "media-control", "picture-entity", "plant-status",
)

enum class CardTitleMark { Small, Split }

/** A card title's mark, and its words without it: "(Fans)" is a small title, "[Fans]" starts a card of its own (see CardBuilder.heading) */
fun cardTitleMark(text: String): Pair<String, CardTitleMark?> {
    val trimmed = text.trim()
    if (trimmed.length < 2) return text to null
    val inside = trimmed.substring(1, trimmed.length - 1).trim()
    return when {
        trimmed.startsWith("(") && trimmed.endsWith(")") -> inside to CardTitleMark.Small
        trimmed.startsWith("[") && trimmed.endsWith("]") -> inside to CardTitleMark.Split
        else -> text to null
    }
}

/** The entity of a row or badge: "light.kitchen", or { "entity": "light.kitchen" } */
private fun entityOf(item: Any?): String? = when (item) {
    is String -> item
    is JSONObject -> item.string("entity")
    else -> null
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONArray.items(): List<Any?> = (0 until length()).map { opt(it) }

/** The string at [key]; null if missing, null or empty */
private fun JSONObject.string(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }
