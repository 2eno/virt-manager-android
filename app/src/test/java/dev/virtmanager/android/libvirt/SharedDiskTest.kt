package dev.virtmanager.android.libvirt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which other VMs use a disk image that deleting a VM would remove: directly, or through a
 * backing chain (linked clones, external snapshots), whatever form the paths are written in.
 * Images that may belong to a VM whose files can't all be checked are kept by default too.
 */
class SharedDiskTest {

    /**
     * A storage volume; [format] is null for one whose content libvirt doesn't read (a logical
     * volume), and [listed] is false for a file made since its pool was last refreshed.
     */
    private class Vol(
        val pool: String,
        val path: String,
        val format: String? = "qcow2",
        val backing: String? = null,
        val backingFormat: String? = "qcow2",
        var listed: Boolean = true,
    ) {
        val name get() = path.substringAfterLast('/')

        /** Shaped like `virsh vol-dumpxml` on libvirt 8.0.0, without permissions and timestamps. */
        fun xml() = "<volume type='file'>\n  <name>$name</name>\n  <key>$path</key>\n" +
            "  <target>\n    <path>$path</path>\n" + (format?.let { "    <format type='$it'/>\n" } ?: "") + "  </target>\n" +
            (backing?.let { "  <backingStore>\n    <path>$it</path>\n" + (backingFormat?.let { f -> "    <format type='$f'/>\n" } ?: "") + "  </backingStore>\n" } ?: "") +
            "</volume>\n"
    }

    /** A VM; a null XML is one that virsh fails to give. */
    private class Vm(val name: String, val uuid: String, val saved: String?, val live: String? = saved)

    /**
     * A host whose virsh answers like libvirt 8.0.0 did with real images: a volume is found by
     * path only in the form its pool lists it, files made since a pool was last refreshed aren't
     * volumes, and a virsh script goes on after a command that fails. `readlink -f` follows
     * [links] (a file or a directory to its target) and cleans up paths; it fails for every
     * path with [noReadlink], and answers [readlinkOutput] instead when given. Refreshing a
     * pool in [failingRefresh] fails.
     */
    private class Host(
        vararg val vms: Vm,
        val volumes: List<Vol> = emptyList(),
        val links: Map<String, String> = emptyMap(),
        val noReadlink: Boolean = false,
        val readlinkOutput: String? = null,
        val failingRefresh: Set<String> = emptySet(),
    ) : CommandRunner {
        val commands = mutableListOf<String>()
        val refreshed = mutableListOf<String>()

        override suspend fun run(command: String, stdin: String?): ExecResult {
            commands += command
            if (command.startsWith("while IFS= read -r p; do") && "readlink -f" in command) {
                val paths = stdin!!.removeSuffix("\n").split('\n')
                return ExecResult(0, readlinkOutput ?: paths.joinToString("") { p -> (if (noReadlink) "" else resolve(p)) + "\u0000" }, "")
            }
            val args = command.removePrefix("LC_ALL=C virsh ").removePrefix("-q ").removePrefix("-c qemu:///system ")
            if (!args.startsWith("'")) return answer(args)?.let { ExecResult(0, it, "") } ?: ExecResult(1, "", "error: failed\n")
            // A script run by one virsh: "cmd ; echo __VMA_SEP__ ; cmd ; echo __VMA_SEP__".
            val script = args.removeSurrounding("'").replace("'\"'\"'", "'")
            val outputs = script.split(" ; echo __VMA_SEP__").map { it.removePrefix(" ; ") }.filter { it.isNotEmpty() }
            return ExecResult(0, outputs.joinToString("") { (answer(it) ?: "") + "__VMA_SEP__" }, "")
        }

        private fun resolve(path: String): String {
            val link = links.keys.firstOrNull { path == it || path.startsWith("$it/") }
            return normalizePath(link?.let { links.getValue(it) + path.removePrefix(it) } ?: path)
        }

        private fun answer(command: String): String? {
            val a = command.split(' ')
            fun vm(arg: String) = vms.firstOrNull { it.uuid == arg || it.name == arg }
            fun volume(pool: String?, name: String?, path: String?) =
                volumes.firstOrNull { it.listed && (it.path == path || it.pool == pool && it.name == name) }
            return when {
                command == "list --all --uuid --name" -> vms.joinToString("") { "${it.uuid} ${it.name}\n" }
                a[0] == "dumpxml" && a[1] == "--inactive" -> vm(a.last())?.saved
                a[0] == "dumpxml" -> vm(a[1])?.live
                a[0] == "snapshot-list" -> ""
                a[0] == "vol-dumpxml" && a[1] == "--pool" -> volume(a[2], a[3], null)?.xml()
                a[0] == "vol-dumpxml" -> volume(null, null, a[1])?.xml()
                command == "pool-list --all --details" ->
                    " Name      State\n------------------\n" + volumes.map { it.pool }.distinct().joinToString("") { " $it   running\n" }
                a[0] == "pool-refresh" -> {
                    refreshed += a[1]
                    if (a[1] in failingRefresh) return null
                    volumes.filter { it.pool == a[1] }.forEach { it.listed = true }
                    "Pool ${a[1]} refreshed\n"
                }
                else -> null
            }
        }
    }

    private val img = "/var/lib/libvirt/images"
    private val tplUuid = "6695eb01-f6a4-8304-79aa-97f2502e193f"
    private val cloneUuid = "3f8ef90d-15b3-4147-9701-aff66e41f082"
    private val otherUuid = "d93dba55-848a-4468-b4ac-e2c3ff4b522e"
    private val webUuid = "0f3c4c5e-9a43-4f63-9d1e-2b7a54f3c0aa"

    private fun domain(name: String, vararg disks: String) =
        "<domain type='kvm'><name>$name</name><devices>${disks.joinToString("")}</devices></domain>"

    private fun fileDisk(path: String, format: String = "qcow2", target: String = "vda", device: String = "disk") =
        "<disk type='file' device='$device'><driver name='qemu' type='$format'/><source file='$path'/>" +
            "<target dev='$target' bus='virtio'/></disk>"

    /** The VM being deleted: a template whose image other VMs may be linked clones of. */
    private val template = Vm("tpl", tplUuid, domain("tpl", fileDisk("$img/tpl.qcow2")))

    /** A shut-off VM with one disk, saved by libvirt without its backing chain. */
    private fun shutOff(name: String, uuid: String, path: String) = Vm(name, uuid, domain(name, fileDisk(path)))

    private suspend fun candidate(host: Host) = VirshClient(host, "qemu:///system").deletionCandidates("tpl").disks.single()

    @Test fun aShutOffLinkedCloneKeepsTheTemplateImage() = runBlocking {
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/clone.qcow2"),
            volumes = listOf(
                Vol("default", "$img/clone.qcow2", backing = "$img/mid.qcow2"),
                Vol("default", "$img/mid.qcow2", backing = "$img/tpl.qcow2"),
                Vol("default", "$img/tpl.qcow2"),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertTrue(c.keptByDefault)
    }

    @Test fun aRunningVmsChainIsReadFromItsLiveXml() = runBlocking {
        // vda of a running VM is a linked clone of a linked clone of tpl.qcow2; its live XML
        // lists the whole chain (shaped like libvirt 8.0.0's), and none of it is in a pool.
        val live = domain(
            "clone",
            "<disk type='file' device='disk'><driver name='qemu' type='qcow2'/>" +
                "<source file='$img/clone2.qcow2' index='3'/>" +
                "<backingStore type='file' index='5'><format type='qcow2'/><source file='$img/clone.qcow2'/>" +
                "<backingStore type='file' index='6'><format type='qcow2'/><source file='$img/tpl.qcow2'/>" +
                "<backingStore/></backingStore></backingStore>" +
                "<target dev='vda' bus='virtio'/><alias name='virtio-disk0'/></disk>",
        )
        val host = Host(template, Vm("clone", cloneUuid, domain("clone", fileDisk("$img/clone2.qcow2")), live))
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertTrue(host.commands.joinToString("\n"), host.commands.none { "vol-dumpxml" in it })
    }

    @Test fun aRelativeBackingFileMatchesEvenWithoutReadlink() = runBlocking {
        // libvirt writes a backing file given as "../tpl.qcow2" from a subdirectory as
        // ".../sub/../tpl.qcow2"; here the host can't resolve paths.
        val live = domain(
            "clone",
            "<disk type='file' device='disk'><driver name='qemu' type='qcow2'/><source file='$img/sub/clone.qcow2'/>" +
                "<backingStore type='file'><format type='qcow2'/><source file='$img/sub/../tpl.qcow2'/><backingStore/></backingStore>" +
                "<target dev='vda' bus='virtio'/></disk>",
        )
        val other = Vm("other", otherUuid, domain("other", fileDisk("/srv/vm/other.img", format = "raw")))
        val host = Host(template, Vm("clone", cloneUuid, live), other, noReadlink = true)
        assertEquals(listOf("clone"), candidate(host).sharedWith)
    }

    @Test fun aSymlinkedBackingFileIsFollowedAsTheHostResolvesIt() = runBlocking {
        // /srv/images is a link to the pool's directory, and the clone was made through it.
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "/srv/images/clone.qcow2"),
            volumes = listOf(Vol("default", "$img/clone.qcow2", backing = "/srv/images/tpl.qcow2"), Vol("default", "$img/tpl.qcow2")),
            links = mapOf("/srv/images" to img),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun anOverlayIsFoundOnceThePoolIsRefreshed() = runBlocking {
        // An external snapshot of the shut-off clone: libvirt saved the new overlay as its disk,
        // and the pool hasn't listed it yet.
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/clone.1733390000"),
            volumes = listOf(
                Vol("default", "$img/clone.1733390000", backing = "$img/clone.qcow2", listed = false),
                Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2"),
                Vol("default", "$img/tpl.qcow2"),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertEquals(listOf("default"), host.refreshed)
    }

    @Test fun aChainOutsideThePoolsLeavesTheVmUnchecked() = runBlocking {
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "/srv/vm/clone.qcow2"),
            volumes = listOf(Vol("default", "$img/tpl.qcow2")),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(listOf("clone"), c.maybeSharedWith)
        assertTrue(c.keptByDefault)
        // The pools were refreshed once, in case the file had only just been made.
        assertEquals(listOf("default"), host.refreshed)
    }

    @Test fun anUnreadableConfigurationLeavesTheVmUnchecked() = runBlocking {
        val host = Host(template, Vm("other", otherUuid, saved = null, live = null))
        val c = candidate(host)
        assertEquals(listOf("other"), c.maybeSharedWith)
        assertTrue(c.keptByDefault)
    }

    @Test fun anImageOfAnotherVmIsNotMaybeSharedWithIt() = runBlocking {
        // "clone" can't be checked, but uses tpl.qcow2 directly: it is listed once, as a user.
        val host = Host(template, Vm("clone", cloneUuid, domain("clone", fileDisk("$img/tpl.qcow2"), fileDisk("/srv/vm/data.qcow2", target = "vdb"))))
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun unrelatedVmsLeaveTheImageDeletable() = runBlocking {
        // Raw images have no backing file: they are only looked up as possible LVM snapshots,
        // and one found nowhere neither refreshes the pools nor leaves its VM unchecked. A qcow2
        // image in a pool whose chain ends elsewhere doesn't use tpl.qcow2.
        val host = Host(
            template,
            Vm(
                "other", otherUuid,
                domain(
                    "other",
                    fileDisk("/srv/vm/other.img", format = "raw"),
                    fileDisk("/srv/iso/debian.iso", format = "raw", target = "sda", device = "cdrom"),
                    fileDisk("$img/other.qcow2", target = "vdb"),
                ),
            ),
            volumes = listOf(Vol("default", "$img/other.qcow2", backing = "/srv/base/other-base.img", backingFormat = "raw")),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertFalse(c.keptByDefault)
        assertEquals(emptyList<String>(), host.refreshed)
    }

    @Test fun aVolumeDiskIsComparedByItsPath() = runBlocking {
        val host = Host(
            template,
            Vm(
                "other", otherUuid,
                domain("other", "<disk type='volume' device='disk'><driver name='qemu' type='raw'/><source pool='default' volume='tpl.qcow2'/><target dev='vda'/></disk>"),
            ),
            volumes = listOf(Vol("default", "$img/tpl.qcow2")),
        )
        assertEquals(listOf("other"), candidate(host).sharedWith)
    }

    @Test fun aBackingLoopEnds() = runBlocking {
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/a.qcow2"),
            volumes = listOf(Vol("default", "$img/a.qcow2", backing = "$img/b.qcow2"), Vol("default", "$img/b.qcow2", backing = "$img/a.qcow2")),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun aChainTooLongToFollowLeavesTheVmUnchecked() = runBlocking {
        val chain = (0..70).map { "$img/s$it.qcow2" }
        val host = Host(
            template,
            shutOff("clone", cloneUuid, chain.first()),
            volumes = chain.zipWithNext { a, b -> Vol("default", a, backing = b) } + Vol("default", chain.last(), backing = "$img/tpl.qcow2"),
        )
        assertEquals(listOf("clone"), candidate(host).maybeSharedWith)
    }

    @Test fun aPathThroughASymlinkMatches() = runBlocking {
        // /srv/images is a link to the pool's directory.
        val host = Host(
            template,
            Vm("other", otherUuid, domain("other", fileDisk("/srv/images/tpl.qcow2", format = "raw"))),
            links = mapOf("/srv/images" to img),
        )
        assertEquals(listOf("other"), candidate(host).sharedWith)
    }

    @Test fun readlinkOutputThatDoesNotLineUpIsIgnored() = runBlocking {
        // Three answers for fewer paths can't be paired with them: here, pairing would make
        // "other"'s image the same file as tpl.qcow2.
        val host = Host(
            template,
            Vm("other", otherUuid, domain("other", fileDisk("/srv/vm/other.img", format = "raw"))),
            readlinkOutput = "$img/tpl.qcow2\u0000".repeat(3),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun aLinkTargetWithALineBreakShiftsNoOtherPath() = runBlocking {
        // /srv/images is a link to the pool's directory; /srv/odd/x.img links to a name with
        // a line break, which would shift every later answer if they were split by line.
        val host = Host(
            template,
            Vm("other", otherUuid, domain("other", fileDisk("/srv/odd/x.img", format = "raw"))),
            Vm("web", webUuid, domain("web", fileDisk("/srv/images/tpl.qcow2", format = "raw"))),
            links = mapOf("/srv/odd/x.img" to "/srv/odd/a\nb.img", "/srv/images" to img),
        )
        val c = candidate(host)
        assertEquals(listOf("web"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun anOverlayIsFoundThoughAnotherPoolFailsToRefresh() = runBlocking {
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/clone.1733390000"),
            volumes = listOf(
                Vol("broken", "/srv/broken/x.qcow2"),
                Vol("default", "$img/clone.1733390000", backing = "$img/tpl.qcow2", listed = false),
                Vol("default", "$img/tpl.qcow2"),
            ),
            failingRefresh = setOf("broken"),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertEquals(listOf("broken", "default"), host.refreshed)
    }

    @Test fun anUnreadableLiveXmlLeavesTheVmUnchecked() = runBlocking {
        val host = Host(template, Vm("other", otherUuid, domain("other", fileDisk("/srv/vm/other.img", format = "raw")), live = null))
        assertEquals(listOf("other"), candidate(host).maybeSharedWith)
    }

    @Test fun aQcow2ImageInALogicalVolumeLeavesTheVmUnchecked() = runBlocking {
        // libvirt doesn't read what a logical volume holds, so it lists no format and no backing
        // file for it. A VM reading one as raw only needs its path.
        val host = Host(
            template,
            Vm("clone", cloneUuid, domain("clone", "<disk type='block' device='disk'><driver name='qemu' type='qcow2'/><source dev='/dev/vg/clone'/><target dev='vda'/></disk>")),
            Vm("other", otherUuid, domain("other", "<disk type='volume' device='disk'><driver name='qemu' type='raw'/><source pool='vg' volume='other'/><target dev='vda'/></disk>")),
            volumes = listOf(Vol("vg", "/dev/vg/clone", format = null), Vol("vg", "/dev/vg/other", format = null), Vol("default", "$img/tpl.qcow2")),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(listOf("clone"), c.maybeSharedWith)
    }

    @Test fun aQcow2NetworkImageLeavesTheVmUnchecked() = runBlocking {
        // Its backing file can't be looked up in the storage pools; a raw one has none.
        fun rbd(name: String, format: String) =
            "<disk type='network' device='disk'><driver name='qemu' type='$format'/><source protocol='rbd' name='$name'/><target dev='vda'/></disk>"
        val host = Host(
            template,
            Vm("clone", cloneUuid, domain("clone", rbd("rbd/clone", "qcow2"))),
            Vm("other", otherUuid, domain("other", rbd("rbd/other", "raw"))),
            volumes = listOf(Vol("default", "$img/tpl.qcow2")),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(listOf("clone"), c.maybeSharedWith)
        // No pool can hold a network image's name: refreshing them wouldn't find it.
        assertEquals(emptyList<String>(), host.refreshed)
    }

    @Test fun aDiskRunningAsRawDoesNotHideTheChainOfItsSavedQcow2Configuration() = runBlocking {
        // The live XML ends the chain of a disk read as raw: that says nothing of what lies
        // below the same file read as qcow2, as the VM will on its next start.
        val live = domain(
            "clone",
            "<disk type='file' device='disk'><driver name='qemu' type='raw'/><source file='$img/clone.qcow2'/>" +
                "<backingStore/><target dev='vda' bus='virtio'/></disk>",
        )
        val host = Host(
            template,
            Vm("clone", cloneUuid, domain("clone", fileDisk("$img/clone.qcow2")), live),
            volumes = listOf(Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2"), Vol("default", "$img/tpl.qcow2")),
        )
        assertEquals(listOf("clone"), candidate(host).sharedWith)
    }

    @Test fun aRunningVolumeDiskOnlyNeedsItsPath() = runBlocking {
        // The live XML lists the chain below the volume; the pool doesn't have tpl.qcow2.
        val volumeDisk = "<disk type='volume' device='disk'><driver name='qemu' type='qcow2'/><source pool='default' volume='clone.qcow2'/>"
        val live = domain(
            "clone",
            volumeDisk + "<backingStore type='file'><format type='qcow2'/><source file='$img/tpl.qcow2'/><backingStore/></backingStore>" +
                "<target dev='vda' bus='virtio'/></disk>",
        )
        val host = Host(
            template,
            Vm("clone", cloneUuid, domain("clone", "$volumeDisk<target dev='vda' bus='virtio'/></disk>"), live),
            volumes = listOf(Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2")),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
        assertEquals(emptyList<String>(), host.refreshed)
    }

    @Test fun aMarkerInAnOutputLeavesEveryVmUnchecked() = runBlocking {
        // A description holding the marker that ends each output in a virsh script would give
        // "clone" the XML of "web", which doesn't use tpl.qcow2.
        val other = "<domain type='kvm'><name>other</name><description>__VMA_SEP__</description>" +
            "<devices>${fileDisk("/srv/vm/other.img", format = "raw")}</devices></domain>"
        val host = Host(
            template,
            Vm("other", otherUuid, other),
            Vm("web", webUuid, domain("web", fileDisk("/srv/vm/web.img", format = "raw"))),
            Vm("clone", cloneUuid, domain("clone", fileDisk("$img/tpl.qcow2"))),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(listOf("other", "web", "clone"), c.maybeSharedWith)
    }

    @Test fun aBackingFileReadAsRawIsUsedThoughNotLookedUp() = runBlocking {
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/clone.qcow2"),
            volumes = listOf(Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2", backingFormat = "raw")),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun aDiskWithoutFormatIsReadAsLibvirtFoundIt() = runBlocking {
        // A hypervisor other than QEMU may leave the format out: libvirt's own reading of the
        // file decides, raw (nothing below) or qcow2 (followed).
        fun noFormat(path: String) = "<disk type='file' device='disk'><source file='$path'/><target dev='vda'/></disk>"
        val host = Host(
            template,
            Vm("clone", cloneUuid, domain("clone", noFormat("$img/clone.qcow2"))),
            Vm("other", otherUuid, domain("other", noFormat("$img/other.img"))),
            volumes = listOf(
                Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2"),
                Vol("default", "$img/other.img", format = "raw"),
                Vol("default", "$img/tpl.qcow2"),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun anLvmSnapshotOfTheImageKeepsIt() = runBlocking {
        // libvirt gives a logical volume's origin as its backing store, and removing the origin
        // (lvremove -f) removes its snapshots too.
        fun lv(name: String) = "<disk type='block' device='disk'><driver name='qemu' type='raw'/><source dev='/dev/vg/$name'/><target dev='vda'/></disk>"
        val host = Host(
            Vm("tpl", tplUuid, domain("tpl", lv("tpl"))),
            Vm("clone", cloneUuid, domain("clone", lv("clone"))),
            Vm("other", otherUuid, domain("other", "<disk type='volume' device='disk'><driver name='qemu' type='raw'/><source pool='vg' volume='other'/><target dev='vda'/></disk>")),
            volumes = listOf(
                Vol("vg", "/dev/vg/tpl", format = null),
                Vol("vg", "/dev/vg/clone", format = null, backing = "/dev/vg/tpl", backingFormat = null),
                Vol("vg", "/dev/vg/other", format = null, backing = "/dev/vg/tpl", backingFormat = null),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone", "other"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun aUserFoundBeforeTheChainLeavesThePoolsIsCertain() = runBlocking {
        // tpl.qcow2 is itself a clone of a cloud image kept outside the pools.
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "$img/clone.qcow2"),
            volumes = listOf(
                Vol("default", "$img/clone.qcow2", backing = "$img/tpl.qcow2"),
                Vol("default", "$img/tpl.qcow2", backing = "/srv/cloud/debian.qcow2"),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }

    @Test fun aFileLinkedIntoAPoolIsNotFollowedAsItsTarget() = runBlocking {
        // QEMU looks for a relative backing file next to /srv/vm/clone.qcow2, libvirt next to
        // the link's target: what the pool says lies below it may not be what the VM reads.
        val host = Host(
            template,
            shutOff("clone", cloneUuid, "/srv/vm/clone.qcow2"),
            volumes = listOf(Vol("default", "$img/clone.qcow2", backing = "$img/base.qcow2"), Vol("default", "$img/base.qcow2")),
            links = mapOf("/srv/vm/clone.qcow2" to "$img/clone.qcow2"),
        )
        val c = candidate(host)
        assertEquals(emptyList<String>(), c.sharedWith)
        assertEquals(listOf("clone"), c.maybeSharedWith)
    }

    @Test fun anLvmSnapshotBelowAnOverlayKeepsItsOrigin() = runBlocking {
        // clone.qcow2's backing file is a logical volume made as an LVM snapshot of tpl's: what
        // that volume holds can't be followed, but its origin is known.
        fun lv(name: String) = "<disk type='block' device='disk'><driver name='qemu' type='raw'/><source dev='/dev/vg/$name'/><target dev='vda'/></disk>"
        val host = Host(
            Vm("tpl", tplUuid, domain("tpl", lv("tpl"))),
            shutOff("clone", cloneUuid, "$img/clone.qcow2"),
            volumes = listOf(
                Vol("vg", "/dev/vg/tpl", format = null),
                Vol("vg", "/dev/vg/base", format = null, backing = "/dev/vg/tpl", backingFormat = null),
                Vol("default", "$img/clone.qcow2", backing = "/dev/vg/base"),
            ),
        )
        val c = candidate(host)
        assertEquals(listOf("clone"), c.sharedWith)
        assertEquals(emptyList<String>(), c.maybeSharedWith)
    }
}
