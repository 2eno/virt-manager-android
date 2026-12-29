package dev.virtmanager.android.libvirt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuAccessTest {
    private val qemu = 64055
    private val kvmGroup = 108

    @Test fun identityFromCapabilities() {
        val caps = """
            <capabilities><host>
              <secmodel><model>apparmor</model><doi>0</doi></secmodel>
              <secmodel><model>dac</model><doi>0</doi>
                <baselabel type='kvm'>+64055:+994</baselabel>
                <baselabel type='qemu'>+64055:+108</baselabel>
              </secmodel>
            </host></capabilities>
        """.trimIndent()
        assertEquals(64055 to 994, QemuAccess.qemuIdentity(caps, "kvm"))
        assertEquals(64055 to 108, QemuAccess.qemuIdentity(caps, "qemu"))
        assertNull(QemuAccess.qemuIdentity("<capabilities><host/></capabilities>", "kvm"))
    }

    @Test fun oversizedIdsDoNotThrow() {
        val caps = """
            <capabilities><host><secmodel><model>dac</model>
              <baselabel type='kvm'>+99999999999:+994</baselabel>
              <baselabel type='qemu'>+64055:+108</baselabel>
            </secmodel></host></capabilities>
        """.trimIndent()
        assertEquals(64055 to 108, QemuAccess.qemuIdentity(caps, "kvm"))
        val out = "P /img\nD 99999999999 0 755 /\nD 0 0 755 /img\n"
        val problem = QemuAccess.parse(out, 64055, 108)
        assertNull(problem)
    }

    @Test fun classicPermissionBits() {
        val home = QemuAccess.Dir("/home/zeno", 1000, 1000, "700".toInt(8))
        assertFalse(QemuAccess.canSearch(home, qemu, setOf(kvmGroup)))
        assertTrue(QemuAccess.canSearch(home.copy(mode = "711".toInt(8)), qemu, setOf(kvmGroup)))
        // Group access counts when QEMU's user is in the folder's group.
        assertTrue(QemuAccess.canSearch(home.copy(mode = "750".toInt(8)), qemu, setOf(kvmGroup, 1000)))
        assertFalse(QemuAccess.canSearch(home.copy(mode = "750".toInt(8)), qemu, setOf(kvmGroup)))
        assertTrue(QemuAccess.canSearch(home, 0, emptySet()))
    }

    @Test fun aclRules() {
        val base = QemuAccess.Dir("/home/zeno", 1000, 1000, "700".toInt(8))
        val granted = base.copy(acl = listOf("user::rwx", "user:64055:--x", "group::---", "mask::--x", "other::---"))
        assertTrue(QemuAccess.canSearch(granted, qemu, setOf(kvmGroup)))
        // The mask limits named entries.
        val masked = base.copy(acl = listOf("user::rwx", "user:64055:--x\t#effective:---", "group::---", "mask::---", "other::---"))
        assertFalse(QemuAccess.canSearch(masked, qemu, setOf(kvmGroup)))
        // A minimal ACL is just the mode bits.
        val plain = base.copy(acl = listOf("user::rwx", "group::---", "other::---"))
        assertFalse(QemuAccess.canSearch(plain, qemu, setOf(kvmGroup)))
        val namedGroup = base.copy(acl = listOf("user::rwx", "group::---", "group:108:--x", "mask::--x", "other::---"))
        assertTrue(QemuAccess.canSearch(namedGroup, qemu, setOf(kvmGroup)))
    }

    @Test fun parsesTheScriptOutput() {
        val out = """
            U libvirt-qemu
            G 108 
            P /home/zeno/isos/debian 13.iso
            D 1000 1000 755 /home/zeno/isos
            A user::rwx
            A group::r-x
            A other::r-x
            D 1000 1000 700 /home/zeno
            A user::rwx
            A group::---
            A other::---
            D 0 0 755 /home
            D 0 0 755 /
            P /var/lib/libvirt/images/vm.qcow2
            D 0 0 711 /var/lib/libvirt/images
            D 0 0 755 /var/lib/libvirt
            D  /var/lib
            D 0 0 755 /var
            D 0 0 755 /
        """.trimIndent()
        val p = QemuAccess.parse(out, qemu, kvmGroup)!!
        assertEquals("libvirt-qemu", p.user)
        assertEquals(mapOf("/home/zeno/isos/debian 13.iso" to listOf("/home/zeno")), p.blocked)
        assertEquals("setfacl -m u:libvirt-qemu:x /home/zeno", p.command)
        assertNull(QemuAccess.parse(out.replace("D 1000 1000 700 /home/zeno", "D 1000 1000 711 /home/zeno")
            .replace("A group::---\nA other::---", "A group::---\nA other::--x"), qemu, kvmGroup))
    }

    @Test fun scriptQuotesPaths() {
        val s = QemuAccess.script(qemu, listOf("/home/zeno/it's here.iso"))
        assertTrue(s, s.contains("dirname -- '/home/zeno/it'\"'\"'s here.iso'"))
        assertTrue(s.contains("getent passwd 64055"))
    }

    @Test fun refusedImageFileIsDiagnosed() {
        val msg = "internal error: process exited while connecting to monitor: qemu-system-x86_64: -blockdev {...}: " +
            "Could not open '/var/lib/libvirt/images/AI-Chat.qcow2': Permission denied"
        val path = QemuAccess.refusedPath(msg)!!
        assertEquals("/var/lib/libvirt/images/AI-Chat.qcow2", path)

        // Owned by root, mode 600: QEMU's user can't read it.
        val root = QemuAccess.parseFileCheck("0 0 600\nN\n", path, "libvirt-qemu", qemu, setOf(kvmGroup))
        assertFalse(root.readable)
        assertEquals(listOf("sudo chown libvirt-qemu: /var/lib/libvirt/images/AI-Chat.qcow2"), root.commands)

        // Readable for QEMU, AppArmor on: the profile is the problem.
        val aa = QemuAccess.parseFileCheck("64055 108 600\nY\n", path, "libvirt-qemu", qemu, setOf(kvmGroup))
        assertTrue(aa.readable && aa.apparmor)
        assertTrue(aa.commands.any { it.contains("'/var/lib/libvirt/images/** rwk,'") && it.contains("abstractions/libvirt-qemu") })
    }

    @Test fun hostileUserNameFallsBackToUid() {
        val out = "U a; rm -rf /\nG 108\nP /iso/a.iso\nD 1000 1000 700 /iso\n"
        val p = QemuAccess.parse(out, qemu, 108)!!
        assertEquals(qemu.toString(), p.user)
        assertEquals("setfacl -m u:64055:x /iso", p.command)
        assertEquals("libvirt-qemu", QemuAccess.parse(out.replace("a; rm -rf /", "libvirt-qemu"), qemu, 108)!!.user)
        for (bad in listOf("\$(id)", "`id`", "a b", "-x", "a\"b", "it's")) {
            assertEquals(bad, qemu.toString(), QemuAccess.parse(out.replace("a; rm -rf /", bad), qemu, 108)!!.user)
        }
    }

    @Test fun hostileValuesInCommandsAreQuoted() {
        val q = "'\"'\"'" // how Shell.quote writes a single quote
        val p = QemuAccess.Problem("a; rm -rf /", 1, mapOf("f" to listOf("/it's/dir")))
        assertEquals("setfacl -m 'u:a; rm -rf /:x' '/it${q}s/dir'", p.command)
        val root = QemuAccess.FileProblem("/x/it's.iso", "a; rm -rf /", apparmor = false, readable = false)
        assertEquals(listOf("sudo chown 'a; rm -rf /:' '/x/it${q}s.iso'"), root.commands)
        val aa = QemuAccess.FileProblem("/x/it's/f.iso", "u", apparmor = true, readable = true)
        assertTrue(aa.commands.any { it == "echo '/x/it${q}s/** rwk,' | sudo tee -a /etc/apparmor.d/local/abstractions/libvirt-qemu" })
    }
}
