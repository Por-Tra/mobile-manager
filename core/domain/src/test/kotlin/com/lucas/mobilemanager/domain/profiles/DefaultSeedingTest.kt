package com.lucas.mobilemanager.domain.profiles

import app.cash.turbine.test
import com.lucas.mobilemanager.domain.model.Profile
import com.lucas.mobilemanager.domain.model.UserPreferences
import com.lucas.mobilemanager.domain.repository.ProfileRepository
import com.lucas.mobilemanager.domain.repository.UserPreferencesRepository
import com.lucas.mobilemanager.domain.rules.Rule
import com.lucas.mobilemanager.domain.rules.RuleAction
import com.lucas.mobilemanager.domain.rules.Target
import com.lucas.mobilemanager.domain.zones.SeedDefaultZoneRules
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultSeedingTest {

    private val profiles = FakeProfileRepository()
    private val preferences = FakePreferencesRepository()
    private val seed = SeedDefaultProfiles(profiles, preferences)

    @Test
    fun `seeds the default profiles, all disabled`() = runTest {
        profiles.observeProfiles().test {
            assertEquals(emptyList<Profile>(), awaitItem())

            seed()

            val seeded = expectMostRecentItem()
            assertEquals(listOf("Sommeil", "Études", "Temps libre"), seeded.map { it.name })
            assertTrue(seeded.none { it.enabled })
        }
    }

    @Test
    fun `seeds only once, even after the user deleted the profiles`() = runTest {
        seed()
        profiles.observeProfiles().test {
            awaitItem().forEach { profiles.delete(it.id) }
            assertEquals(emptyList<Profile>(), expectMostRecentItem())

            seed()

            expectNoEvents()
        }
    }

    @Test
    fun `existing installations only gain the new Facebook rule`() = runTest {
        val facebook = Rule(Target.Zone("com.facebook.katana", "reels"), RuleAction.Block)
        val youtube = Rule(Target.Zone("com.google.android.youtube", "shorts"), RuleAction.Allow)
        val existing = FakePreferencesRepository(UserPreferences(defaultZoneRulesVersion = 1))
        profiles.replaceGlobalRules(listOf(youtube))
        val seedZones = SeedDefaultZoneRules(profiles, existing)

        seedZones()
        assertEquals(listOf(youtube, facebook), profiles.observeGlobalRules().first())
        assertEquals(2, existing.preferences.first().defaultZoneRulesVersion)

        profiles.replaceGlobalRules(listOf(youtube))
        seedZones()
        assertEquals(listOf(youtube), profiles.observeGlobalRules().first())
    }

    @Test
    fun `a configured Facebook rule is preserved while missing defaults are added`() = runTest {
        val facebook = Rule(Target.Zone("com.facebook.katana", "reels"), RuleAction.Allow)
        profiles.replaceGlobalRules(listOf(facebook))

        SeedDefaultZoneRules(profiles, preferences)()

        assertEquals(listOf(
            facebook,
            Rule(Target.Zone("com.instagram.android", "reels"), RuleAction.Block),
            Rule(Target.Zone("com.google.android.youtube", "shorts"), RuleAction.Block),
        ), profiles.observeGlobalRules().first())
    }

    private class FakeProfileRepository : ProfileRepository {
        private val state = MutableStateFlow<List<Profile>>(emptyList())
        private val globalRules = MutableStateFlow<List<Rule>>(emptyList())
        private var nextId = 1L

        override fun observeProfiles(): Flow<List<Profile>> = state
        override fun observeGlobalRules(): Flow<List<Rule>> = globalRules

        override suspend fun upsert(profile: Profile): Long {
            val id = if (profile.id == 0L) nextId++ else profile.id
            state.update { list -> list.filterNot { it.id == id } + profile.copy(id = id) }
            return id
        }

        override suspend fun delete(profileId: Long) = state.update { list -> list.filterNot { it.id == profileId } }
        override suspend fun setEnabled(profileId: Long, enabled: Boolean) =
            state.update { list -> list.map { if (it.id == profileId) it.copy(enabled = enabled) else it } }

        override suspend fun replaceGlobalRules(rules: List<Rule>) { globalRules.value = rules }
        override suspend fun insertMissingGlobalRules(rules: List<Rule>) = globalRules.update { existing ->
            existing + rules.filter { candidate -> existing.none { it.target == candidate.target } }
        }
    }

    private class FakePreferencesRepository(initial: UserPreferences = UserPreferences()) : UserPreferencesRepository {
        private val state = MutableStateFlow(initial)
        override val preferences: Flow<UserPreferences> = state
        override suspend fun setOnboardingCompleted(completed: Boolean) =
            state.update { it.copy(onboardingCompleted = completed) }
        override suspend fun setDefaultProfilesSeeded(seeded: Boolean) =
            state.update { it.copy(defaultProfilesSeeded = seeded) }
        override suspend fun setDefaultAppBlocksSeeded(seeded: Boolean) =
            state.update { it.copy(defaultAppBlocksSeeded = seeded) }
        override suspend fun clearLegacyScrollGuardSettings() = Unit
        override suspend fun setDefaultZoneRulesVersion(version: Int) =
            state.update { it.copy(defaultZoneRulesVersion = version) }
        override suspend fun setScreenTimeGoal(minutes: Int?) =
            state.update { it.copy(screenTimeGoalMinutes = minutes) }
        override suspend fun setSharedBudget(enabled: Boolean, minutes: Int, packages: Set<String>) =
            state.update { it.copy(sharedBudgetEnabled = enabled, sharedBudgetMinutes = minutes, sharedBudgetPackages = packages) }
        override suspend fun setOpeningPause(enabled: Boolean, seconds: Int, packages: Set<String>) =
            state.update { it.copy(openingPauseEnabled = enabled, openingPauseSeconds = seconds, openingPausePackages = packages) }
        override suspend fun setLimitWarnings(enabled: Boolean) = state.update { it.copy(limitWarningsEnabled = enabled) }
    }
}
