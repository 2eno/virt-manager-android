package dev.virtmanager.android.ui.components

import dev.virtmanager.android.libvirt.DomainState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * EN: Which VM lifecycle actions ask for confirmation. Both VM screens (the host's machine list
 * and the VM page) show [DomainAction.confirm] in a dialog before running the action, so an
 * action without it runs on the first tap.
 *
 * FR : Quelles actions sur le cycle de vie d'une VM demandent une confirmation. Les deux écrans
 * de VM (la liste des machines de l'hôte et la page de la VM) affichent [DomainAction.confirm]
 * dans un dialogue avant de lancer l'action : une action qui n'en a pas part au premier tap.
 */
class DomainActionsTest {
    /**
     * EN: Every action that stops, restarts or freezes the guest into a saved state.
     * FR : Toutes les actions qui arrêtent, redémarrent ou figent la VM dans un état sauvegardé.
     */
    @Test fun everyActionThatStopsOrRestartsTheGuestIsConfirmed() {
        val stopping = listOf(
            DomainAction.SHUTDOWN,
            DomainAction.REBOOT,
            DomainAction.RESET,
            DomainAction.FORCE_OFF,
            DomainAction.SAVE,
        )
        for (action in stopping) assertNotNull("${action.name} must ask for confirmation", action.confirm)
    }

    /**
     * EN: The primary button of a running VM's card is one tap away; it must never stop the VM
     * without asking.
     * FR : Le bouton principal de la carte d'une VM en marche est à un tap ; il ne doit jamais
     * arrêter la VM sans demander.
     */
    @Test fun thePrimaryActionOfARunningVmIsConfirmed() {
        for (state in listOf(DomainState.RUNNING, DomainState.BLOCKED, DomainState.SHUTTING_DOWN)) {
            val primary = DomainAction.primaryFor(state)
            assertNotNull("$state must have a primary action", primary)
            assertNotNull("the primary action of $state (${primary!!.name}) must ask for confirmation", primary.confirm)
        }
    }

    /**
     * EN: Exactly Start, Resume and Pause act on the first tap. Start and Resume bring services
     * back; a pause makes them unavailable, but Resume undoes it at once and nothing is lost.
     * Listing the whole set makes any new action choose explicitly.
     * FR : Seuls Start, Resume et Pause agissent au premier tap. Start et Resume rétablissent les
     * services ; une pause les rend indisponibles, mais Resume l'annule aussitôt sans rien perdre.
     * Comparer l'ensemble complet force toute nouvelle action à faire ce choix explicitement.
     */
    @Test fun onlyStartResumeAndPauseActOnTheFirstTap() {
        assertEquals(
            setOf(DomainAction.START, DomainAction.RESUME, DomainAction.PAUSE),
            DomainAction.entries.filter { it.confirm == null }.toSet(),
        )
    }
}
