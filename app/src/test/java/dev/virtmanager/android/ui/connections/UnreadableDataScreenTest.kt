package dev.virtmanager.android.ui.connections

import android.os.Looper
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import dev.virtmanager.android.VirtManagerApp
import dev.virtmanager.android.data.dataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Unreadable saved data is shown as an error, and reset only once the user confirms. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = VirtManagerApp::class)
class UnreadableDataScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app: VirtManagerApp = ApplicationProvider.getApplicationContext()

    // The DataStore outlives a test, so each one starts and ends with an empty one.
    @Before @After fun clear() { runBlocking { app.dataStore.edit { it.clear() } } }

    private fun raw(key: String): String? = runBlocking { app.dataStore.data.first()[stringPreferencesKey(key)] }

    private fun store(key: String) {
        runBlocking { app.dataStore.edit { it[stringPreferencesKey(key)] = BROKEN } }
    }

    private fun shown(text: String) =
        compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitUntil(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun unreadableConnectionsAreResetOnlyAfterConfirmation() {
        store("connections")
        compose.setContent { ConnectionsScreen(onAdd = {}, onEdit = {}, onOpen = {}) }
        waitUntil { shown("The saved connections can't be read") }
        assertEquals(false, shown("No connections yet"))
        assertEquals(false, shown("Add connection"))

        compose.onNodeWithText("Reset…").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(BROKEN, raw("connections"))

        compose.onNodeWithText("Reset…").performClick()
        compose.onNodeWithText("Reset").performClick()
        waitUntil { shown("No connections yet") }
        assertEquals(false, shown("The saved connections can't be read"))
        assertEquals(BROKEN, raw("connections_unreadable_1"))
    }

    @Test fun unreadableHostKeysAreResetOnlyAfterConfirmation() {
        store("known_hosts")
        compose.setContent { ConnectionsScreen(onAdd = {}, onEdit = {}, onOpen = {}) }
        waitUntil { shown("The saved host keys can't be read") }
        assertEquals(BROKEN, raw("known_hosts"))
        compose.onNodeWithText("Reset…").performClick()
        compose.onNodeWithText("Reset").performClick()
        waitUntil { !shown("The saved host keys can't be read") }
        assertEquals(BROKEN, raw("known_hosts_unreadable_1"))
    }

    @Test fun savingAConnectionShowsTheErrorAndKeepsTheForm() {
        store("connections")
        var done = false
        compose.setContent { ConnectionEditScreen(connectionId = null, onDone = { done = true }) }
        compose.onNode(hasSetTextAction() and hasText("Host")).performTextInput("kvm.example.org")
        compose.onNode(hasSetTextAction() and hasText("Username")).performTextInput("admin")
        compose.onNodeWithText("Save").performClick()
        waitUntil { shown("The saved connections can't be read") }
        assertEquals(false, done)
        assertEquals(BROKEN, raw("connections"))
    }

    @Test fun editingAConnectionShowsTheError() {
        store("connections")
        compose.setContent { ConnectionEditScreen(connectionId = "nas", onDone = {}) }
        waitUntil { shown("The saved connections can't be read") }
    }

    private companion object {
        const val BROKEN = "[{\"id\":\"nas\",\"name\":"
    }
}
