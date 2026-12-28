package com.deepseekharness.app.phone

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneGuestChrootSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun runSh(cmd: String) {
        val proc = ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals("shell failed ($output): $cmd", 0, proc.waitFor())
    }

    private fun seedLocal(dir: File, bridgeContent: String) {
        dir.mkdirs()
        File(dir, "bridge.json").writeText(bridgeContent)
        File(dir, "relay.cjs").writeText(PhoneGuest.RELAY_JS)
        File(dir, "phone.patch.yml").writeText(PhoneGuest.PATCH_YAML)
    }

    @Test
    fun enabledSyncPreservesExistingOnDemandPatchAndRelayWhileUpdatingBridge() {
        val localDir = File(tmp.root, "app files/phone's")
        val rootDir = File(tmp.root, "rootfs")
        val runDir = File(tmp.root, "run")
        seedLocal(localDir, "{\"v\":1,\"token\":\"fresh-token\"}\n")

        val guestDir = File(rootDir, PhoneGuest.GUEST_DIR.removePrefix("/")).apply { mkdirs() }
        val patchFile = File(guestDir, "phone.patch.yml")
        val relayFile = File(guestDir, "relay.cjs")
        val onDemandPatch = "- insert:\n    - id: dsh-app-phone\n      config:\n        toolLoading: on-demand\n"
        val customRelay = "#!/usr/bin/env node\n// start.sh relay\n"
        patchFile.writeText(onDemandPatch)
        relayFile.writeText(customRelay)
        val oldStamp = 1_700_000_000_000L
        patchFile.setLastModified(oldStamp)
        relayFile.setLastModified(oldStamp)

        runDir.mkdirs()
        File(runDir, "phone_control_disabled").writeText("1\n")

        val cmd = PhoneGuest.chrootSyncCommand(true, localDir.absolutePath, rootDir.absolutePath, runDir.absolutePath)
        runSh(cmd)

        assertEquals(onDemandPatch, patchFile.readText())
        assertEquals(customRelay, relayFile.readText())
        assertEquals(oldStamp, patchFile.lastModified())
        assertEquals(oldStamp, relayFile.lastModified())

        val bridgeDst = File(rootDir, PhoneGuest.CONFIG.removePrefix("/"))
        assertTrue(bridgeDst.isFile)
        assertEquals("{\"v\":1,\"token\":\"fresh-token\"}\n", bridgeDst.readText())
        assertFalse(File(bridgeDst.parentFile, ".bridge.json.tmp").exists())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(bridgeDst.toPath())))
        assertFalse(File(runDir, "phone_control_disabled").exists())
        assertEquals("1", File(runDir, "phone_control_enabled").readText().trim())
    }

    @Test
    fun enabledSyncSeedsMissingOrEmptyGuestFiles() {
        val localDir = File(tmp.root, "local")
        val rootDir = File(tmp.root, "rootfs")
        val runDir = File(tmp.root, "run")
        seedLocal(localDir, "{\"v\":1,\"token\":\"seed-token\"}\n")

        val guestDir = File(rootDir, PhoneGuest.GUEST_DIR.removePrefix("/")).apply { mkdirs() }
        File(guestDir, "phone.patch.yml").writeText("") // 0-byte corrupted file should be re-seeded

        val cmd = PhoneGuest.chrootSyncCommand(true, localDir.absolutePath, rootDir.absolutePath, runDir.absolutePath)
        runSh(cmd)

        val patchDst = File(rootDir, PhoneGuest.PATCH.removePrefix("/"))
        val relayDst = File(rootDir, PhoneGuest.RELAY.removePrefix("/"))
        assertEquals(PhoneGuest.PATCH_YAML, patchDst.readText())
        assertEquals(PhoneGuest.RELAY_JS, relayDst.readText())
    }

    @Test
    fun disabledSyncRemovesBridgeAndLeavesPatchUntouched() {
        val rootDir = File(tmp.root, "rootfs")
        val runDir = File(tmp.root, "run").apply { mkdirs() }
        val guestDir = File(rootDir, PhoneGuest.GUEST_DIR.removePrefix("/")).apply { mkdirs() }
        val stateDir = File(rootDir, PhoneGuest.STATE_DIR.removePrefix("/")).apply { mkdirs() }
        val patchFile = File(guestDir, "phone.patch.yml")
        patchFile.writeText("toolLoading: on-demand\n")
        val bridgeDst = File(stateDir, "bridge.json")
        bridgeDst.writeText("{\"v\":1}\n")
        File(runDir, "phone_control_enabled").writeText("1\n")

        val cmd = PhoneGuest.chrootSyncCommand(false, null, rootDir.absolutePath, runDir.absolutePath)
        runSh(cmd)

        assertTrue(File(runDir, "phone_control_disabled").isFile)
        assertFalse(File(runDir, "phone_control_enabled").exists())
        assertFalse(bridgeDst.exists())
        assertEquals("toolLoading: on-demand\n", patchFile.readText())
    }

    @Test
    fun enabledSyncReturnsNonZeroAndCleansTmpWhenBridgeSourceMissing() {
        val localDir = File(tmp.root, "missing-bridge").apply { mkdirs() }
        File(localDir, "relay.cjs").writeText(PhoneGuest.RELAY_JS)
        File(localDir, "phone.patch.yml").writeText(PhoneGuest.PATCH_YAML)
        val rootDir = File(tmp.root, "rootfs")
        val runDir = File(tmp.root, "run")

        val cmd = PhoneGuest.chrootSyncCommand(true, localDir.absolutePath, rootDir.absolutePath, runDir.absolutePath)
        val proc = ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
        assertTrue("expected non-zero exit code", proc.waitFor() != 0)
        assertFalse(File(rootDir, "${PhoneGuest.STATE_DIR.removePrefix("/")}/.bridge.json.tmp").exists())
    }
}
