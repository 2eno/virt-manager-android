package dev.virtmanager.android.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

/** Messages for a console channel the SSH server didn't open. */
class ChannelFailureTest {
    @Test fun tcp() {
        assertEquals("The SSH server doesn't allow TCP forwarding (AllowTcpForwarding in sshd_config)", channelFailure("127.0.0.1:5900", false, 1))
        assertEquals("The SSH server can't connect to 127.0.0.1:5900", channelFailure("127.0.0.1:5900", false, 2))
    }

    @Test fun socketNamesBothCauses() {
        val expected = "The SSH server can't open the socket /run/vnc.sock (missing, or AllowStreamLocalForwarding is off in sshd_config)"
        assertEquals(expected, channelFailure("/run/vnc.sock", true, 1))
        assertEquals(expected, channelFailure("/run/vnc.sock", true, 2))
    }

    @Test fun noAnswerOrClosed() {
        assertEquals("The SSH server didn't open a channel to h:1 in time", channelFailure("h:1", false, -1))
        assertEquals("The SSH connection was closed", channelFailure("h:1", true, -2))
        assertEquals("The SSH server refused the channel to h:1 (reason 4)", channelFailure("h:1", false, 4))
    }
}
