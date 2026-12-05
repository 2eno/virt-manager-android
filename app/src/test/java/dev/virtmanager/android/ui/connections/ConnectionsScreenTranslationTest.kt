package dev.virtmanager.android.ui.connections

import android.os.Looper
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import dev.virtmanager.android.data.HostKeyPrompt
import dev.virtmanager.android.ui.components.HostKeyDialog
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Connections screen and the host key dialog follow the device's language: English by
 * default, French or German when the device uses one of them. The screen is rendered with no
 * saved connection, so it shows its empty state, and its theme menu is opened; the host key
 * dialog is rendered on its own and must quote the fingerprint command unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionsScreenTranslationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theScreenIsInEnglishByDefault() = assertScreenShows(
        themeButton = "Theme",
        "No connections yet",
        "Add a libvirt host reachable over SSH. Your phone talks to the host's virsh, just like virt-manager's qemu+ssh:// connections.",
        "Add a host",
        "Add connection",
        "Virtual Machine Manager",
        "System", "Light", "Dark",
    )

    @Config(qualifiers = "fr")
    @Test fun theScreenIsInFrench() = assertScreenShows(
        themeButton = "Thème",
        "Aucune connexion pour l’instant",
        "Ajoutez un hôte libvirt joignable en SSH. Votre téléphone dialogue avec le virsh de l’hôte, comme les connexions qemu+ssh:// de virt-manager.",
        "Ajouter un hôte",
        "Ajouter une connexion",
        "Gestionnaire de machines virtuelles",
        "Système", "Clair", "Sombre",
    )

    @Config(qualifiers = "de")
    @Test fun theScreenIsInGerman() = assertScreenShows(
        themeButton = "Design",
        "Noch keine Verbindungen",
        "Fügen Sie einen per SSH erreichbaren libvirt-Host hinzu. Ihr Telefon spricht mit virsh auf dem Host, genau wie die qemu+ssh://-Verbindungen von virt-manager.",
        "Host hinzufügen",
        "Verbindung hinzufügen",
        "Virtuelle Maschinenverwaltung",
        "System", "Hell", "Dunkel",
    )

    @Test fun theHostKeyDialogIsInEnglishByDefault() = assertHostKeyDialogShows(
        "Unknown host",
        "The authenticity of $ADDRESS can't be established. Compare the fingerprint with the output of \"$COMMAND\" on the host.",
        "Trust",
        "Cancel",
    )

    @Config(qualifiers = "fr")
    @Test fun theHostKeyDialogIsInFrench() = assertHostKeyDialogShows(
        "Hôte inconnu",
        "L’authenticité de $ADDRESS ne peut pas être établie. Comparez l’empreinte avec la sortie de « $COMMAND » sur l’hôte.",
        "Faire confiance",
        "Annuler",
    )

    @Config(qualifiers = "de")
    @Test fun theHostKeyDialogIsInGerman() = assertHostKeyDialogShows(
        "Unbekannter Host",
        "Die Echtheit von $ADDRESS kann nicht bestätigt werden. Vergleichen Sie den Fingerabdruck mit der Ausgabe von „$COMMAND“ auf dem Host.",
        "Vertrauen",
        "Abbrechen",
    )

    /**
     * Renders the screen and checks that it shows [texts]. The first one must belong to the
     * empty state, which appears once the saved connections are read; the theme menu, opened
     * with the button described as [themeButton], is then checked too.
     */
    private fun assertScreenShows(themeButton: String, vararg texts: String) {
        compose.setContent { ConnectionsScreen(onAdd = {}, onEdit = {}, onOpen = {}) }
        assertShown(texts.first())
        compose.onNodeWithContentDescription(themeButton).performClick()
        for (text in texts) assertShown(text)
    }

    /** Renders the dialog for an unknown host and checks that it shows [texts]. */
    private fun assertHostKeyDialogShows(vararg texts: String) {
        val prompt = HostKeyPrompt(
            host = "192.0.2.10", port = 22, keyType = "ssh-ed25519", fingerprint = "SHA256:test",
            changed = false, hop = null, answer = CompletableDeferred(),
        )
        compose.setContent { HostKeyDialog(prompt) }
        for (text in texts) assertShown(text)
    }

    /**
     * Waits up to 5 s for [text], running the main looper meanwhile, and fails with every
     * window's semantics tree if it doesn't show. The unmerged tree is searched, as the
     * floating button's label is only there.
     */
    private fun assertShown(text: String) {
        try {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: Throwable) {
            val trees = compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = Int.MAX_VALUE)
            throw AssertionError("\"$text\" not shown. Trees:\n$trees", e)
        }
    }

    private companion object {
        const val ADDRESS = "192.0.2.10:22"

        /** The command the dialog quotes; no translation may change it. */
        const val COMMAND = "ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub"
    }
}
