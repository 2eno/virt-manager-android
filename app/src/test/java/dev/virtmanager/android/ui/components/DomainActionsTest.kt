package dev.virtmanager.android.ui.components

import dev.virtmanager.android.libvirt.DomainState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Which VM lifecycle actions ask for confirmation. Both VM screens (the host's machine list
 * and the VM page) show [DomainAction.confirm] in a dialog before running the action, so an
 * action without it runs on the first tap.
 */
class DomainActionsTest {
    /**
     * Every action that stops, restarts or freezes the guest into a saved state.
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
     * The primary button of a running VM's card is one tap away; it must never stop the VM
     * without asking.
     */
    @Test fun thePrimaryActionOfARunningVmIsConfirmed() {
        for (state in listOf(DomainState.RUNNING, DomainState.BLOCKED, DomainState.SHUTTING_DOWN)) {
            val primary = DomainAction.primaryFor(state)
            assertNotNull("$state must have a primary action", primary)
            assertNotNull("the primary action of $state (${primary!!.name}) must ask for confirmation", primary.confirm)
        }
    }

    /**
     * Exactly Start, Resume and Pause act on the first tap. Start and Resume bring services
     * back; a pause makes them unavailable, but Resume undoes it at once and nothing is lost.
     * Listing the whole set makes any new action choose explicitly.
     */
    @Test fun onlyStartResumeAndPauseActOnTheFirstTap() {
        assertEquals(
            setOf(DomainAction.START, DomainAction.RESUME, DomainAction.PAUSE),
            DomainAction.entries.filter { it.confirm == null }.toSet(),
        )
    }
}
