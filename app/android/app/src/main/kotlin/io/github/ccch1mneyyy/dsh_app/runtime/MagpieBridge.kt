package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

/**
 * Links the shared Magpie bridge into the rootfs before launch.
 *
 * The Magpie Android app writes a DSH home under `Download/Magpie/dsh-go-home`
 * (Debug: `Download/Magpie-debug/dsh-go-home`) on phone storage and expects the
 * guest's `~/.agents/skills`, `~/.agents/AGENTS.md` and `~/.dsh/cordis.patch.yml`
 * to point at it. Without these links the bridge files stay unused, and because
 * they live in this app's private rootfs a reinstall would otherwise need the
 * person to recreate them by hand.
 *
 * Only links this class owns are created or removed: an existing file,
 * directory or foreign symlink at a destination is left untouched, and a
 * symlinked parent inside the rootfs is never written through.
 */
internal object MagpieBridge {
    private const val STORAGE_GUEST = "/sdcard"
    private val BRIDGE_DIRS = listOf(
        "Download/Magpie/dsh-go-home",
        "Download/Magpie-debug/dsh-go-home",
    )

    private class Entry(val guestPath: String, val bridgeName: String, val directory: Boolean)

    private val ENTRIES = listOf(
        Entry("root/.agents/skills", "skills", true),
        Entry("root/.agents/AGENTS.md", "AGENTS.md", false),
        Entry("root/.dsh/cordis.patch.yml", "dsh-home.patch.yml", false),
    )

    data class Result(
        val linked: List<String> = emptyList(),
        val removed: List<String> = emptyList(),
        val skipped: List<String> = emptyList(),
    ) {
        val changed: Boolean get() = linked.isNotEmpty() || removed.isNotEmpty()
        val summary: String
            get() = buildList {
                if (linked.isNotEmpty()) add("linked ${linked.joinToString()}")
                if (removed.isNotEmpty()) add("removed ${removed.joinToString()}")
                if (skipped.isNotEmpty()) add("kept ${skipped.joinToString()}")
            }.joinToString("; ")
    }

    private enum class Outcome { LINKED, UNCHANGED, REMOVED, SKIPPED }

    /**
     * Makes the bridge links under [rootfs] match the bridge found at [storageRoot].
     * With [enabled] false (phone storage not mounted in the guest) or no bridge,
     * owned links are removed rather than left dangling.
     */
    fun sync(rootfs: File, storageRoot: File, enabled: Boolean): Result {
        val bridge = if (enabled) pickBridge(storageRoot) else null
        if (bridge == null) {
            val removed = ArrayList<String>()
            for (entry in ENTRIES) {
                if (removeOwned(rootfs, entry) == Outcome.REMOVED) removed += entry.guestPath
            }
            return Result(removed = removed)
        }
        val linked = ArrayList<String>()
        val removed = ArrayList<String>()
        val skipped = ArrayList<String>()
        for (entry in ENTRIES) {
            val source = File(storageRoot, "${bridge}/${entry.bridgeName}")
            val present = if (entry.directory) source.isDirectory else source.isFile
            val outcome = if (present) {
                ensureLink(rootfs, entry, "$STORAGE_GUEST/$bridge/${entry.bridgeName}")
            } else {
                removeOwned(rootfs, entry)
            }
            when (outcome) {
                Outcome.LINKED -> linked += entry.guestPath
                Outcome.REMOVED -> removed += entry.guestPath
                Outcome.SKIPPED -> skipped += entry.guestPath
                Outcome.UNCHANGED -> Unit
            }
        }
        return Result(linked, removed, skipped)
    }

    /** Stable Magpie wins when both channels left a bridge on shared storage. */
    private fun pickBridge(storageRoot: File): String? = BRIDGE_DIRS.firstOrNull { rel ->
        val dir = File(storageRoot, rel)
        dir.isDirectory && ENTRIES.any { entry ->
            val source = File(dir, entry.bridgeName)
            if (entry.directory) source.isDirectory else source.isFile
        }
    }

    private fun isOwnedTarget(target: String): Boolean =
        BRIDGE_DIRS.any { target.startsWith("$STORAGE_GUEST/$it/") }

    private fun ensureLink(rootfs: File, entry: Entry, target: String): Outcome {
        val path = destination(rootfs, entry.guestPath, createParents = true) ?: return Outcome.SKIPPED
        try {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isSymbolicLink) return Outcome.SKIPPED
            val current = try {
                Files.readSymbolicLink(path).toString()
            } catch (_: IOException) {
                return Outcome.SKIPPED
            }
            if (current == target) return Outcome.UNCHANGED
            if (!isOwnedTarget(current)) return Outcome.SKIPPED
            Files.delete(path)
        } catch (_: NoSuchFileException) {
            // Nothing there yet: safe to create.
        } catch (_: IOException) {
            return Outcome.SKIPPED
        } catch (_: SecurityException) {
            return Outcome.SKIPPED
        }
        return try {
            Files.createSymbolicLink(path, Paths.get(target))
            Outcome.LINKED
        } catch (_: IOException) {
            Outcome.SKIPPED
        } catch (_: UnsupportedOperationException) {
            Outcome.SKIPPED
        } catch (_: SecurityException) {
            Outcome.SKIPPED
        }
    }

    private fun removeOwned(rootfs: File, entry: Entry): Outcome {
        val path = destination(rootfs, entry.guestPath, createParents = false) ?: return Outcome.UNCHANGED
        try {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isSymbolicLink) return Outcome.UNCHANGED
            val current = Files.readSymbolicLink(path).toString()
            if (!isOwnedTarget(current)) return Outcome.UNCHANGED
            Files.delete(path)
            return Outcome.REMOVED
        } catch (_: NoSuchFileException) {
            return Outcome.UNCHANGED
        } catch (_: IOException) {
            return Outcome.UNCHANGED
        } catch (_: SecurityException) {
            return Outcome.UNCHANGED
        }
    }

    /**
     * The destination inside [rootfs], creating missing parent directories when
     * asked. A parent that exists as a symlink or non-directory refuses the walk,
     * so a link never lands outside the rootfs.
     */
    private fun destination(rootfs: File, guestPath: String, createParents: Boolean): Path? {
        val root = rootfs.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return null
        var current = root
        val parts = guestPath.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        for (part in parts.dropLast(1)) {
            current = current.resolve(part)
            val attrs = try {
                Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                if (!createParents) return null
                try {
                    Files.createDirectory(current)
                } catch (_: IOException) {
                    return null
                } catch (_: SecurityException) {
                    return null
                }
                continue
            } catch (_: IOException) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            if (!attrs.isDirectory) return null
        }
        return current.resolve(parts.last())
    }
}
