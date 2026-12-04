package dev.virtmanager.android.libvirt.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EN: Saving a device's form changes only what the user changed. The tests take a device as
 * libvirt stores it, with settings the form doesn't show (startupPolicy, seclabel, TPM state …),
 * change a value through the form's settings and, except where noted, compare the whole device
 * XML with the expected one.
 *
 * FR : Enregistrer le formulaire d'un périphérique ne change que ce que l'utilisateur a modifié.
 * Les tests partent d'un périphérique tel que libvirt l'enregistre, avec des réglages que le
 * formulaire n'affiche pas (startupPolicy, seclabel, état du TPM …), changent une valeur via les
 * réglages du formulaire et, sauf mention contraire, comparent tout le XML du périphérique à celui
 * attendu.
 */
class DeviceSettingsPreservationTest {
    private fun alma() = DomainConfig.parse(javaClass.getResource("/almalinux10.xml")!!.readText())

    /**
     * EN: [xml] serialized like [DomainConfig.deviceXml], without the indentation between tags
     * unless [indented]. FR : [xml] sérialisé comme [DomainConfig.deviceXml], sans l'indentation
     * entre les balises sauf si [indented].
     */
    private fun norm(xml: String, indented: Boolean = false) = Dom.serialize(Dom.parse(prepare(xml, indented)).documentElement)

    private fun prepare(xml: String, indented: Boolean) =
        if (indented) xml.trimIndent() else xml.trimIndent().replace(Regex(">\\s+<"), "><")

    /**
     * EN: Adds [xml] to a VM (after [before] changed the VM), reads its form settings, changes
     * them with [edit], applies them like the "Apply" button does and returns the device's XML.
     * FR : Ajoute [xml] à une VM (après que [before] a modifié la VM), lit les réglages de son
     * formulaire, les change avec [edit], les applique comme le bouton « Apply » et renvoie le XML
     * du périphérique.
     */
    private inline fun <reified T : DeviceSettings> edited(
        xml: String,
        indented: Boolean = false,
        before: (DomainConfig) -> Unit = {},
        edit: (T) -> DeviceSettings,
    ): String {
        val cfg = alma()
        before(cfg)
        val index = cfg.addDevice(prepare(xml, indented))
        val el = cfg.deviceElement(index)!!
        edit(DeviceSettings.read(el) as T).apply(el, cfg)
        return cfg.deviceXml(index)!!
    }

    // EN: A LUKS-encrypted Windows disk whose image may be missing, kept out of host relabelling.
    // FR : Disque Windows chiffré LUKS dont l'image peut manquer, exclu du réétiquetage de l'hôte.
    private val fileDisk = """
        <disk type='file' device='disk'>
          <driver name='qemu' type='qcow2' cache='none' io='native' discard='unmap'/>
          <source file='/var/lib/libvirt/images/win11.qcow2' startupPolicy='optional'>
            <seclabel model='dac' relabel='no'/>
            <encryption format='luks'><secret type='passphrase' uuid='0a81f5b2-8403-7b23-c8d6-21ccc2f80d6f'/></encryption>
          </source>
          <target dev='vdb' bus='virtio'/>
          <boot order='2'/>
          <address type='pci' domain='0x0000' bus='0x05' slot='0x00' function='0x0'/>
        </disk>
    """

    // EN: A shared multipath LUN with SCSI persistent reservations, as used by guest clusters.
    // FR : LUN multipath partagée avec réservations SCSI persistantes, comme pour un cluster.
    private val blockLun = """
        <disk type='block' device='lun'>
          <driver name='qemu' type='raw' cache='none' io='native'/>
          <source dev='/dev/mapper/mpatha'>
            <seclabel model='selinux' relabel='no'/>
            <reservations managed='yes'/>
          </source>
          <target dev='sdb' bus='scsi'/>
          <shareable/>
          <address type='drive' controller='0' bus='0' target='0' unit='1'/>
        </disk>
    """

    @Test fun diskCacheChangeKeepsEverythingElse() {
        assertEquals(
            norm(fileDisk.replace("cache='none'", "cache='writeback'")),
            edited<DiskSettings>(fileDisk) { it.copy(cache = "writeback") },
        )
        assertEquals(
            norm(blockLun.replace("io='native'", "io='native' discard='unmap'")),
            edited<DiskSettings>(blockLun) { it.copy(discard = "unmap") },
        )
    }

    @Test fun diskSourcePathAndTypeChangesKeepSourceDetails() {
        // EN: A new path is written into the existing <source>. FR : Un nouveau chemin est écrit
        //     dans la <source> existante.
        assertEquals(
            norm(fileDisk.replace("win11.qcow2", "win11-clone.qcow2")),
            edited<DiskSettings>(fileDisk) { it.copy(source = "/var/lib/libvirt/images/win11-clone.qcow2") },
        )
        assertEquals(
            norm(blockLun.replace("/dev/mapper/mpatha", "/dev/mapper/mpathb")),
            edited<DiskSettings>(blockLun) { it.copy(source = "/dev/mapper/mpathb") },
        )

        // EN: The form has no source type choice; these type switches go through the API.
        //     file <-> block swaps the path attribute and keeps the rest.
        // FR : Le formulaire n'a pas de choix de type de source ; ces changements de type passent
        //      par l'API. file <-> block échange l'attribut du chemin et garde le reste.
        val image = """
            <disk type='file' device='disk'>
              <driver name='qemu' type='raw'/>
              <source file='/srv/data.img' startupPolicy='optional'><seclabel model='dac' relabel='no'/></source>
              <target dev='vdc' bus='virtio'/>
            </disk>
        """
        val blockDev = image.replace("type='file'", "type='block'").replace("file='/srv/data.img'", "dev='/dev/vg0/data'")
        assertEquals(norm(blockDev), edited<DiskSettings>(image) { it.copy(sourceType = "block", source = "/dev/vg0/data") })
        assertEquals(norm(image), edited<DiskSettings>(blockDev) { it.copy(sourceType = "file", source = "/srv/data.img") })

        // EN: A pool volume describes other storage: its <source> is replaced.
        // FR : Un volume de pool décrit un autre stockage : sa <source> est remplacée.
        val pooled = """
            <disk type='volume' device='disk'>
              <driver name='qemu' type='qcow2'/>
              <source pool='default' volume='data.qcow2'/>
              <target dev='vdc' bus='virtio'/>
            </disk>
        """
        assertEquals(
            norm(pooled.replace("type='volume'", "type='file'").replace("pool='default' volume='data.qcow2'", "file='/var/lib/libvirt/images/data.qcow2'")),
            edited<DiskSettings>(pooled) { it.copy(sourceType = "file", source = "/var/lib/libvirt/images/data.qcow2") },
        )
    }

    @Test fun cdromMediaChangeKeepsStartupPolicy() {
        val cdrom = """
            <disk type='file' device='cdrom'>
              <driver name='qemu' type='raw'/>
              <source file='/iso/virtio-win.iso' startupPolicy='optional'/>
              <target dev='sdb' bus='sata'/>
              <readonly/>
            </disk>
        """
        val ejected = cdrom.replace("file='/iso/virtio-win.iso' ", "")
        assertEquals(norm(ejected), edited<DiskSettings>(cdrom) { it.copy(source = null) })
        assertEquals(
            norm(cdrom.replace("virtio-win.iso", "debian.iso")),
            edited<DiskSettings>(ejected) { it.copy(source = "/iso/debian.iso") },
        )

        // EN: Without other settings, ejecting removes <source>; inserting creates it before
        //     <target>. FR : Sans autre réglage, éjecter retire <source> ; insérer la crée avant
        //     <target>.
        val plain = cdrom.replace(" startupPolicy='optional'", "")
        val empty = plain.replace("<source file='/iso/virtio-win.iso'/>", "")
        assertEquals(norm(empty), edited<DiskSettings>(plain) { it.copy(source = null) })
        assertEquals(norm(plain), edited<DiskSettings>(empty) { it.copy(source = "/iso/virtio-win.iso") })
    }

    @Test fun tpmEditKeepsBackendUnlessItsTypeChanges() {
        // EN: A Windows 11 TPM with BitLocker: its state is encrypted and kept across undefine.
        // FR : TPM d'un Windows 11 avec BitLocker : son état est chiffré et survit à undefine.
        val bitlocker = """
            <tpm model='tpm-tis'>
              <backend type='emulator' version='2.0' persistent_state='yes'>
                <encryption secret='6dd3e4a5-1d76-44ce-961f-f119f5aad935'/>
                <active_pcr_banks><sha256/><sha384/></active_pcr_banks>
              </backend>
              <alias name='ua-tpm0'/>
            </tpm>
        """
        assertEquals(
            norm(bitlocker.replace("tpm-tis", "tpm-crb")),
            edited<TpmSettings>(bitlocker) { it.copy(model = "tpm-crb") },
        )

        // EN: A TPM 1.2 stays 1.2: its state is not silently swapped for a new, empty TPM 2.0.
        // FR : Un TPM 1.2 reste en 1.2 : son état n'est pas remplacé sans rien dire par un nouveau
        //      TPM 2.0 vide.
        val tpm12 = "<tpm model='tpm-tis'><backend type='emulator' version='1.2'/></tpm>"
        assertEquals(norm(tpm12.replace("tpm-tis", "tpm-crb")), edited<TpmSettings>(tpm12) { it.copy(model = "tpm-crb") })

        // EN: A passthrough backend gets the new device path. FR : Un backend passthrough reçoit le
        //     nouveau chemin du périphérique.
        val host = "<tpm model='tpm-tis'><backend type='passthrough'><device path='/dev/tpm0'/></backend></tpm>"
        assertEquals(norm(host.replace("/dev/tpm0", "/dev/tpmrm0")), edited<TpmSettings>(host) { it.copy(path = "/dev/tpmrm0") })

        // EN: Switching the backend type builds a new backend. FR : Changer de type de backend en
        //     construit un nouveau.
        assertEquals(
            norm("<tpm model='tpm-tis'><backend type='passthrough'><device path='/dev/tpm0'/></backend><alias name='ua-tpm0'/></tpm>"),
            edited<TpmSettings>(bitlocker) { it.copy(backend = "passthrough", path = "/dev/tpm0") },
        )
        assertEquals(
            norm("<tpm model='tpm-crb'><backend type='emulator' version='2.0'/></tpm>"),
            edited<TpmSettings>(host) { it.copy(model = "tpm-crb", backend = "emulator", path = null) },
        )
    }

    @Test fun consoleTargetChangeKeepsTcpSource() {
        val console = """
            <console type='tcp'>
              <source mode='bind' host='127.0.0.1' service='4555'/>
              <protocol type='telnet'/>
              <target type='virtio' port='0'/>
            </console>
        """
        // EN: libvirt allows a serial target only on the first console: the VM's pty console goes.
        // FR : libvirt n'accepte une cible série que sur la première console : celle en pty de la
        //      VM est retirée.
        val firstConsole: (DomainConfig) -> Unit = { cfg -> cfg.removeDevice(cfg.devices().first { it.tag == "console" }.index) }
        assertEquals(
            norm(console.replace("type='virtio'", "type='serial'")),
            edited<CharSettings>(console, before = firstConsole) { it.copy(targetType = "serial") },
        )
        // EN: Another backend type drops the old type's <source>. FR : Un autre type de backend
        //     retire la <source> de l'ancien type.
        // EN: Checked on the parts that matter. FR : Vérifié sur les parties qui comptent.
        val pty = edited<CharSettings>(console) { it.copy(type = "pty") }
        assertTrue(pty, pty.startsWith("<console type=\"pty\"") && "<source" !in pty)
    }

    @Test fun rngWithoutHostDeviceHasNoForm() {
        val cfg = alma()
        val egd = cfg.addDevice("<rng model='virtio'><backend model='egd' type='tcp'><source mode='connect' host='localhost' service='1024'/><protocol type='raw'/></backend></rng>")
        val builtin = cfg.addDevice("<rng model='virtio'><backend model='builtin'/></rng>")
        assertNull(DeviceSettings.read(cfg.deviceElement(egd)!!))
        assertNull(DeviceSettings.read(cfg.deviceElement(builtin)!!))
        val random = cfg.devices().first { it.label == "RNG /dev/urandom" }
        assertEquals(RngSettings("/dev/urandom"), DeviceSettings.read(cfg.deviceElement(random.index)!!))
    }

    @Test fun filesystemEditKeepsNinePAccessMode() {
        val share = """
            <filesystem type='mount' accessmode='mapped'>
              <driver type='path' wrpolicy='immediate'/>
              <source dir='/srv/share'/>
              <target dir='share'/>
              <address type='pci' domain='0x0000' bus='0x07' slot='0x00' function='0x0'/>
            </filesystem>
        """
        assertEquals(
            norm(share.replace("</filesystem>", "<readonly/></filesystem>")),
            edited<FilesystemSettings>(share) { it.copy(readOnly = true) },
        )
        // EN: virtiofs only supports passthrough. FR : virtiofs n'accepte que passthrough.
        val virtiofs = "<filesystem type='mount' accessmode='squash'><driver type='path'/><source dir='/srv'/><target dir='srv'/></filesystem>"
        assertEquals(
            norm(virtiofs.replace("squash", "passthrough").replace("'path'", "'virtiofs'")),
            edited<FilesystemSettings>(virtiofs) { it.copy(driver = "virtiofs") },
        )
    }

    @Test fun graphicsEditKeepsNetworkListenAndRenderNode() {
        val vnc = "<graphics type='vnc' port='-1' autoport='yes' keymap='fr'><listen type='network' network='default'/></graphics>"
        assertEquals("network:default", (DeviceSettings.read(Dom.parse(vnc).documentElement) as GraphicsSettings).listen)
        assertEquals(
            norm(vnc.replace("keymap='fr'", "keymap='fr' passwd='s3cret'")),
            edited<GraphicsSettings>(vnc) { it.copy(password = "s3cret") },
        )
        // EN: Choosing "Localhost only" replaces it. FR : Choisir « Localhost only » la remplace.
        assertEquals(
            norm("<graphics type='vnc' port='-1' autoport='yes' keymap='fr' listen='127.0.0.1'><listen type='address' address='127.0.0.1'/></graphics>"),
            edited<GraphicsSettings>(vnc) { it.copy(listen = "127.0.0.1") },
        )

        val gl = """
            <graphics type='spice'>
              <listen type='none'/>
              <image compression='off'/>
              <gl enable='yes' rendernode='/dev/dri/by-path/pci-0000:00:02.0-render'/>
            </graphics>
        """
        // EN: <listen> is written again, after the other children. FR : <listen> est réécrit,
        //     après les autres enfants.
        assertEquals(
            norm("<graphics type='spice' passwd='s3cret'><image compression='off'/><gl enable='yes' rendernode='/dev/dri/by-path/pci-0000:00:02.0-render'/><listen type='none'/></graphics>"),
            edited<GraphicsSettings>(gl) { it.copy(password = "s3cret") },
        )
        assertEquals(
            norm("<graphics type='spice'><image compression='off'/><listen type='none'/></graphics>"),
            edited<GraphicsSettings>(gl) { it.copy(openGl = false) },
        )
    }

    @Test fun videoHeadsChangeKeepsMemoryAddressAndRenderNode() {
        val qxl = """
            <video>
              <model type='qxl' ram='65536' vram='65536' vgamem='16384' heads='1'/>
              <address type='pci' domain='0x0000' bus='0x00' slot='0x01' function='0x0'/>
            </video>
        """
        assertEquals(norm(qxl.replace("heads='1'", "heads='2'")), edited<VideoSettings>(qxl) { it.copy(heads = 2) })

        // EN: libvirt accepts a render node on <acceleration> only with the vhost-user GPU.
        // FR : libvirt n'accepte un render node sur <acceleration> qu'avec le GPU vhost-user.
        val virgl = """
            <video>
              <driver name='vhostuser'/>
              <model type='virtio' heads='1'><acceleration accel3d='yes' rendernode='/dev/dri/renderD128'/></model>
              <address type='pci' domain='0x0000' bus='0x00' slot='0x01' function='0x0'/>
            </video>
        """
        assertEquals(norm(virgl.replace("heads='1'", "heads='2'")), edited<VideoSettings>(virgl) { it.copy(heads = 2) })
        assertEquals(
            norm(virgl.replace("<acceleration accel3d='yes' rendernode='/dev/dri/renderD128'/>", "")),
            edited<VideoSettings>(virgl) { it.copy(accel3d = false) },
        )
        // EN: A new model drops what belonged to the old one. FR : Un nouveau modèle retire ce qui
        //     appartenait à l'ancien.
        assertEquals(norm("<video><model heads='1' type='virtio'/></video>"), edited<VideoSettings>(qxl) { it.copy(model = "virtio") })
    }

    @Test fun usbRedirectionPortChangeKeepsTcpSourceSettings() {
        val redir = """
            <redirdev bus='usb' type='tcp'>
              <source mode='connect' host='usbhost.lan' service='4000' tls='yes'><reconnect enabled='yes' timeout='10'/></source>
              <protocol type='raw'/>
              <boot order='3'/>
              <address type='usb' bus='0' port='3'/>
            </redirdev>
        """
        assertEquals(norm(redir.replace("4000", "4001")), edited<RedirdevSettings>(redir) { it.copy(port = 4001) })
        // EN: Another type drops the TCP source (checked on the parts that matter).
        // FR : Un autre type retire la source TCP (vérifié sur les parties qui comptent).
        val spice = edited<RedirdevSettings>(redir) { it.copy(type = "spicevmc") }
        assertTrue(spice, spice.startsWith("<redirdev bus=\"usb\" type=\"spicevmc\"") && "<source" !in spice && "<boot order=\"3\"/>" in spice)
    }

    @Test fun vsockCidChangeKeepsModel() {
        val vsock = "<vsock model='virtio-non-transitional'><cid auto='yes'/></vsock>"
        assertEquals(
            norm("<vsock model='virtio-non-transitional'><cid auto='no' address='5'/></vsock>"),
            edited<VsockSettings>(vsock) { it.copy(autoCid = false, cid = 5) },
        )
    }

    @Test fun unchangedFormLeavesDeviceAsIs() {
        // EN: The Apply button stays disabled while nothing changed; for other callers, applying
        //     the settings read from a device, unchanged, is a no-op for every form here.
        // FR : Le bouton Apply reste désactivé tant que rien n'a changé ; pour les autres
        //      appelants, appliquer sans modification les réglages lus sur un périphérique ne
        //      change rien, pour chaque formulaire ici.
        listOf(fileDisk, blockLun).forEach { assertEquals(norm(it), edited<DiskSettings>(it) { s -> s }) }
        val unchanged = listOf(
            "<tpm model='tpm-crb'><backend type='emulator' version='2.0' persistent_state='yes'><encryption secret='6dd3e4a5-1d76-44ce-961f-f119f5aad935'/></backend></tpm>",
            "<console type='file'><source path='/var/log/guest-console.log' append='on'/><target type='virtio' port='1'/></console>",
            "<filesystem type='mount' accessmode='mapped'><driver type='path'/><source dir='/srv'/><target dir='srv'/></filesystem>",
            "<graphics type='vnc' port='-1' autoport='yes'><listen type='network' network='default'/></graphics>",
            "<video><model type='qxl' ram='65536' vram='65536' vgamem='16384' heads='1'/></video>",
            "<redirdev bus='usb' type='tcp'><source mode='connect' host='h' service='4000' tls='yes'/></redirdev>",
            "<vsock model='virtio-transitional'><cid auto='yes'/></vsock>",
        )
        unchanged.forEach { xml -> assertEquals(xml, norm(xml), edited<DeviceSettings>(xml) { it }) }
    }

    @Test fun indentedXmlAsDumpedByVirshIsKept() {
        // EN: virsh dumpxml indents its output; the whitespace between tags is kept as well.
        // FR : virsh dumpxml indente sa sortie ; les espaces entre les balises sont gardés aussi.
        assertEquals(
            norm(fileDisk.replace("cache='none'", "cache='writeback'"), indented = true),
            edited<DiskSettings>(fileDisk, indented = true) { it.copy(cache = "writeback") },
        )
        val tpm = """
            <tpm model='tpm-tis'>
              <backend type='emulator' version='2.0' persistent_state='yes'>
                <encryption secret='6dd3e4a5-1d76-44ce-961f-f119f5aad935'/>
              </backend>
            </tpm>
        """
        assertEquals(norm(tpm.replace("tpm-tis", "tpm-crb"), indented = true), edited<TpmSettings>(tpm, indented = true) { it.copy(model = "tpm-crb") })
    }
}
