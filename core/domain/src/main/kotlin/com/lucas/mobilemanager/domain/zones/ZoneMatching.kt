package com.lucas.mobilemanager.domain.zones

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Lecture et validation d'un fichier de détecteurs, avec des erreurs lisibles. */
object ZoneDetectorParser {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    sealed interface Result {
        data class Valid(val file: ZoneDetectorFile) : Result
        data class Invalid(
            val message: String,
            val reason: Error = Error.JSON,
            val location: String = "",
            val version: Int = 0,
            val detail: String = "",
        ) : Result
    }

    enum class Error { JSON, VERSION, PACKAGE, ZONE, SIGNALS, EMPTY_SIGNAL, EXIT, COLOR }

    fun parse(text: String): Result {
        val file = try {
            json.decodeFromString(ZoneDetectorFile.serializer(), text)
        } catch (e: SerializationException) {
            val detail = e.message?.lineSequence()?.firstOrNull().orEmpty()
            return Result.Invalid("JSON invalide : $detail", detail = detail)
        } catch (e: IllegalArgumentException) {
            val detail = e.message?.lineSequence()?.firstOrNull().orEmpty()
            return Result.Invalid("JSON invalide : $detail", detail = detail)
        }
        validate(file)?.let { return it }
        return Result.Valid(file)
    }

    private val COLOR = Regex("#[0-9A-Fa-f]{6}")

    fun encode(file: ZoneDetectorFile): String = json.encodeToString(ZoneDetectorFile.serializer(), file)

    private fun validate(file: ZoneDetectorFile): Result.Invalid? {
        if (file.version != ZoneDetectorFile.SUPPORTED_VERSION) {
            return Result.Invalid("Version ${file.version} non prise en charge (attendue : ${ZoneDetectorFile.SUPPORTED_VERSION}).", Error.VERSION, version = file.version)
        }
        for (app in file.apps) {
            if (app.packageName.isBlank()) return Result.Invalid("Une app n'a pas de package.", Error.PACKAGE)
            for (zone in app.zones) {
                val where = "${app.packageName} / ${zone.id.ifBlank { "?" }}"
                if (zone.id.isBlank()) return Result.Invalid("Une zone de ${app.packageName} n'a pas d'id.", Error.ZONE, app.packageName)
                if (zone.anyOf.isEmpty()) return Result.Invalid("$where : « anyOf » doit contenir au moins un signal.", Error.SIGNALS, where)
                if ((zone.anyOf + zone.noneOf + zone.hide).any { it.isEmpty }) return Result.Invalid("$where : un signal ne contient aucune condition.", Error.EMPTY_SIGNAL, where)
                if (zone.exit.any { it.definedActions != 1 }) return Result.Invalid("$where : chaque action de sortie doit définir une seule action.", Error.EXIT, where)
                if (listOf(zone.hideColor.light, zone.hideColor.dark).any { !COLOR.matches(it) }) {
                    return Result.Invalid("$where : « hideColor » attend des couleurs au format #RRGGBB.", Error.COLOR, where)
                }
            }
        }
        return null
    }
}

/** Zone détectée, avec ce qui l'a déclenchée (affiché par le mode diagnostic). */
data class ZoneMatch(
    val zone: ZoneDefinition,
    /** Indice du signal `anyOf` qui a correspondu. */
    val signalIndex: Int,
    /** Indices des nœuds qui ont déclenché ce signal. */
    val nodeIndices: List<Int>,
)

object ZoneMatcher {

    fun detect(file: ZoneDetectorFile, packageName: String, nodes: List<UiNode>): ZoneMatch? {
        for (zone in file.zonesFor(packageName)) {
            if (zone.noneOf.any { signal -> signal.hasContext(nodes) && nodes.any { signal.matches(it) } }) continue
            zone.anyOf.forEachIndexed { index, signal ->
                if (!signal.hasContext(nodes)) return@forEachIndexed
                val hits = nodes.indices.filter { signal.matches(nodes[it]) }
                if (hits.isNotEmpty()) return ZoneMatch(zone, index, hits)
            }
        }
        return null
    }

    /**
     * Identifiants complets (`pkg:id/nom`) à demander directement à l'app quand tous ses
     * signaux (`anyOf`, `noneOf`, `hide`) et ses sorties par clic portent sur un identifiant
     * exact : quelques requêtes ciblées remplacent alors le parcours de tout l'arbre (chaque nœud
     * lu est un aller-retour vers l'app). `null` si un signal exige le parcours complet.
     */
    fun exactViewIds(file: ZoneDetectorFile, packageName: String): Set<String>? {
        val zones = file.zonesFor(packageName).ifEmpty { return null }
        val ids = mutableSetOf<String>()
        for (zone in zones) {
            for (signal in zone.anyOf + zone.noneOf + zone.hide) {
                if (signal.requiresDesc != null) return null
                ids += signal.viewId ?: return null
                signal.requiresViewId?.let { ids += it }
            }
            for (action in zone.exit) {
                if (action.back) continue
                ids += action.clickViewId ?: action.scrollForwardViewId ?: return null
            }
        }
        return ids.mapTo(mutableSetOf()) { if (":id/" in it) it else "$packageName:id/$it" }
    }

    /** Indices des points d'entrée visibles de [zone] à masquer (signaux `hide`). */
    fun entryPoints(zone: ZoneDefinition, nodes: List<UiNode>): List<Int> =
        if (zone.hide.isEmpty()) emptyList() else nodes.indices.filter { i -> zone.hide.any { it.hasContext(nodes) && it.matches(nodes[i]) } }
}

private fun NodeSignal.hasContext(nodes: List<UiNode>): Boolean =
    (requiresViewId == null || nodes.any { it.visible && it.viewId.isViewId(requiresViewId) }) &&
        (requiresDesc == null || nodes.any { it.visible && it.desc.equalsAny(requiresDesc) })

fun NodeSignal.matches(node: UiNode): Boolean {
    if (!node.visible) return false
    viewId?.let { if (!node.viewId.isViewId(it)) return false }
    viewIdContains?.let { if (node.viewId?.contains(it, ignoreCase = true) != true) return false }
    text?.let { if (!node.text.equalsAny(it)) return false }
    textContains?.let { if (!node.text.containsAny(it)) return false }
    desc?.let { if (!node.desc.equalsAny(it)) return false }
    descContains?.let { if (!node.desc.containsAny(it)) return false }
    className?.let { if (node.className != it) return false }
    selected?.let { if (node.selected != it) return false }
    clickable?.let { if (node.clickable != it) return false }
    return !isEmpty
}

/** `reel_recycler` correspond à `com.google.android.youtube:id/reel_recycler`. */
internal fun String?.isViewId(expected: String): Boolean =
    this != null && (equals(expected, ignoreCase = true) || endsWith(":id/$expected", ignoreCase = true))

private fun String?.equalsAny(options: List<String>) = this != null && options.any { trim().equals(it, ignoreCase = true) }

private fun String?.containsAny(options: List<String>) = this != null && options.any { contains(it, ignoreCase = true) }

/** Action concrète à exécuter pour sortir d'une zone. */
sealed interface ExitStep {
    /** Cliquer le nœud [nodeIndex] (ou son premier parent cliquable). */
    data class Click(val nodeIndex: Int) : ExitStep
    data class ScrollForward(val nodeIndex: Int) : ExitStep
    data object Back : ExitStep
}

object ZoneExitPlanner {

    /**
     * Action à tenter pour l'essai n° [attempt] (0 = premier) : les actions applicables sont
     * prises dans l'ordre déclaré, une par essai, la dernière étant répétée. Sans action
     * applicable : retour arrière.
     */
    fun plan(zone: ZoneDefinition, nodes: List<UiNode>, attempt: Int = 0): ExitStep {
        val steps = zone.exit.mapNotNull { action ->
            if (action.back) return@mapNotNull ExitStep.Back
            action.scrollForwardViewId?.let { id ->
                val index = nodes.indexOfFirst { it.visible && it.viewId.isViewId(id) }
                return@mapNotNull if (index >= 0) ExitStep.ScrollForward(index) else null
            }
            val index = nodes.indexOfFirst { node ->
                node.visible && (
                    (action.clickViewId != null && node.viewId.isViewId(action.clickViewId)) ||
                        (action.clickDesc != null && node.desc.equalsAny(action.clickDesc)) ||
                        (action.clickText != null && node.text.equalsAny(action.clickText))
                    )
            }
            if (index >= 0) ExitStep.Click(index) else null
        }.distinct()
        // Le défilement reste la sortie tant que le fil est visible, même après plusieurs essais.
        steps.filterIsInstance<ExitStep.ScrollForward>().firstOrNull()?.let { return it }
        return steps.getOrNull(attempt.coerceIn(0, (steps.size - 1).coerceAtLeast(0))) ?: ExitStep.Back
    }
}
