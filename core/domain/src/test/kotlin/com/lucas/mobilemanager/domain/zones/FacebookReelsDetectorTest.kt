package com.lucas.mobilemanager.domain.zones

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FacebookReelsDetectorTest {
    private val facebook = "com.facebook.katana"
    private val detectors = (ZoneDetectorParser.parse(File(System.getProperty("mobileManager.zoneDetectors")).readText())
        as ZoneDetectorParser.Result.Valid).file
    private val reels = detectors.zonesFor(facebook).single { it.id == "reels" }
    private val navigationTab = "android.app.ActionBar\$Tab"
    private val button = "android.widget.Button"

    @Test
    fun `selected visible Facebook Reels tabs are recognized`() {
        for (description in listOf("Reels", "Reels, onglet 3 sur 6", "Reels, tab 3 of 6")) {
            val tab = UiNode(desc = description, className = navigationTab, selected = true, clickable = true)
            assertEquals("reels", ZoneMatcher.detect(detectors, facebook, listOf(tab))?.zone?.id)
            assertNull(ZoneMatcher.detect(detectors, facebook, listOf(tab.copy(visible = false))))
            assertNull(ZoneMatcher.detect(detectors, facebook, listOf(tab.copy(className = button))))
        }
    }

    @Test
    fun `an inactive Reels tab can be masked without blocking the Home feed`() {
        val nodes = listOf(
            UiNode(desc = "Accueil, onglet 1 sur 6", className = navigationTab, selected = true, clickable = true),
            UiNode(desc = "Reels, onglet 3 sur 6", className = navigationTab, clickable = true),
            UiNode(text = "Reels"),
            UiNode(desc = "Un Reel partagé", className = button, clickable = true),
        )

        assertNull(ZoneMatcher.detect(detectors, facebook, nodes))
        assertEquals(listOf(1), ZoneMatcher.entryPoints(reels, nodes))
        assertEquals(ExitStep.Back, ZoneExitPlanner.plan(reels, nodes))
        assertEquals(ExitStep.Click(0), ZoneExitPlanner.plan(reels, nodes, attempt = 1))
        assertNull(ZoneMatcher.detect(detectors, "com.facebook.orca", nodes + nodes[1].copy(selected = true)))
    }

    @Test
    fun `a reel opened from the feed requires the visible player and its back button`() {
        val player = UiNode(desc = "Reel", className = button)
        val back = UiNode(desc = "Retour", className = button, clickable = true)

        assertEquals("reels", ZoneMatcher.detect(detectors, facebook, listOf(player, back))?.zone?.id)
        assertEquals("reels", ZoneMatcher.detect(detectors, facebook, listOf(player, back.copy(desc = "Back")))?.zone?.id)
        assertNull(ZoneMatcher.detect(detectors, facebook, listOf(player)))
        assertNull(ZoneMatcher.detect(detectors, facebook, listOf(player, back.copy(visible = false))))
        assertNull(ZoneMatcher.detect(detectors, facebook, listOf(player.copy(clickable = true), back)))
        assertNull(ZoneMatcher.exactViewIds(detectors, facebook))
    }
}
