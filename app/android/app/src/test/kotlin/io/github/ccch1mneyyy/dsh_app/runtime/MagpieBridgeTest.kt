package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MagpieBridgeTest {
    private val files = kotlin.io.path.createTempDirectory("magpie-bridge").toFile()
    private val rootfs = File(files, "rootfs").apply { mkdirs() }
    private val storage = File(files, "storage").apply { mkdirs() }

    @After fun cleanUp() { files.deleteRecursively() }

    private fun bridge(rel: String = "Download/Magpie/dsh-go-home", skills: Boolean = true, agents: Boolean = true, patch: Boolean = true): File {
        val dir = File(storage, rel).apply { mkdirs() }
        if (skills) File(dir, "skills").apply { mkdirs() }
        if (agents) File(dir, "AGENTS.md").writeText("")
        if (patch) File(dir, "dsh-home.patch.yml").writeText("[]\n")
        return dir
    }

    private fun dest(guestPath: String) = File(rootfs, guestPath)

    private fun linkTarget(guestPath: String): String = Files.readSymbolicLink(dest(guestPath).toPath()).toString()

    @Test fun createsLinksToTheStableBridge() {
        bridge()
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(
            listOf("root/.agents/skills", "root/.agents/AGENTS.md", "root/.dsh/cordis.patch.yml"),
            result.linked,
        )
        assertTrue(result.changed)
        assertEquals("/sdcard/Download/Magpie/dsh-go-home/skills", linkTarget("root/.agents/skills"))
        assertEquals("/sdcard/Download/Magpie/dsh-go-home/AGENTS.md", linkTarget("root/.agents/AGENTS.md"))
        assertEquals("/sdcard/Download/Magpie/dsh-go-home/dsh-home.patch.yml", linkTarget("root/.dsh/cordis.patch.yml"))
        assertTrue(result.skipped.isEmpty())
    }

    @Test fun secondSyncLeavesLinksAlone() {
        bridge()
        MagpieBridge.sync(rootfs, storage, enabled = true)
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertFalse(result.changed)
        assertTrue(result.linked.isEmpty())
        assertTrue(result.removed.isEmpty())
        assertTrue(result.skipped.isEmpty())
    }

    @Test fun prefersStableOverDebugBridge() {
        bridge("Download/Magpie-debug/dsh-go-home")
        bridge("Download/Magpie/dsh-go-home")
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(3, result.linked.size)
        assertEquals("/sdcard/Download/Magpie/dsh-go-home/skills", linkTarget("root/.agents/skills"))
    }

    @Test fun usesDebugBridgeWhenStableIsAbsent() {
        bridge("Download/Magpie-debug/dsh-go-home")
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(3, result.linked.size)
        assertEquals("/sdcard/Download/Magpie-debug/dsh-go-home/skills", linkTarget("root/.agents/skills"))
    }

    @Test fun replacesOwnLinkWhenBridgeChannelChanges() {
        bridge("Download/Magpie-debug/dsh-go-home")
        MagpieBridge.sync(rootfs, storage, enabled = true)
        bridge("Download/Magpie/dsh-go-home")
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(3, result.linked.size)
        assertTrue(result.skipped.isEmpty())
        assertEquals("/sdcard/Download/Magpie/dsh-go-home/skills", linkTarget("root/.agents/skills"))
    }

    @Test fun leavesUserFileAndForeignLinkUntouched() {
        bridge()
        val agents = dest("root/.agents/AGENTS.md").apply { parentFile.mkdirs(); writeText("my own instructions\n") }
        val patch = dest("root/.dsh/cordis.patch.yml").apply {
            parentFile.mkdirs()
            Files.createSymbolicLink(toPath(), Paths.get("/root/my-own.patch.yml"))
        }
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(listOf("root/.agents/skills"), result.linked)
        assertEquals(listOf("root/.agents/AGENTS.md", "root/.dsh/cordis.patch.yml"), result.skipped)
        assertEquals("my own instructions\n", agents.readText())
        assertEquals("/root/my-own.patch.yml", Files.readSymbolicLink(patch.toPath()).toString())
    }

    @Test fun leavesUserDirectoryUntouched() {
        bridge()
        val skills = dest("root/.agents/skills").apply { mkdirs() }
        File(skills, "mine/SKILL.md").apply { parentFile.mkdirs(); writeText("mine\n") }
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(listOf("root/.agents/AGENTS.md", "root/.dsh/cordis.patch.yml"), result.linked)
        assertEquals(listOf("root/.agents/skills"), result.skipped)
        assertFalse(Files.isSymbolicLink(skills.toPath()))
        assertTrue(File(skills, "mine/SKILL.md").isFile)
    }

    @Test fun removesOwnedLinksWhenStorageIsOff() {
        bridge()
        MagpieBridge.sync(rootfs, storage, enabled = true)
        val foreign = dest("root/.dsh/other").apply {
            parentFile.mkdirs()
            Files.createSymbolicLink(toPath(), Paths.get("/root/keep.yml"))
        }
        val result = MagpieBridge.sync(rootfs, storage, enabled = false)
        assertEquals(listOf("root/.agents/skills", "root/.agents/AGENTS.md", "root/.dsh/cordis.patch.yml"), result.removed)
        for (path in listOf("root/.agents/skills", "root/.agents/AGENTS.md", "root/.dsh/cordis.patch.yml")) {
            assertFalse(Files.exists(dest(path).toPath(), LinkOption.NOFOLLOW_LINKS))
        }
        assertTrue(Files.exists(foreign.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun removesOwnedLinksWhenBridgeDisappears() {
        bridge()
        MagpieBridge.sync(rootfs, storage, enabled = true)
        File(storage, "Download/Magpie/dsh-go-home").deleteRecursively()
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(3, result.removed.size)
        assertFalse(Files.exists(dest("root/.agents/skills").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun linksOnlyPresentBridgeEntries() {
        bridge(skills = true, agents = false, patch = true)
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(listOf("root/.agents/skills", "root/.dsh/cordis.patch.yml"), result.linked)
        assertFalse(Files.exists(dest("root/.agents/AGENTS.md").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun refusesToWriteThroughSymlinkedParent() {
        bridge()
        val outside = File(files, "outside").apply { mkdirs() }
        File(rootfs, "root").mkdirs()
        Files.createSymbolicLink(dest("root/.agents").toPath(), outside.toPath())
        val result = MagpieBridge.sync(rootfs, storage, enabled = true)
        assertEquals(listOf("root/.dsh/cordis.patch.yml"), result.linked)
        assertEquals(listOf("root/.agents/skills", "root/.agents/AGENTS.md"), result.skipped)
        assertEquals(0, outside.listFiles()?.size ?: 0)
    }
}
