package org.refactorkit.core

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes

/** Deletes an application-owned temporary tree through stable directory handles. */
object OwnedTemporaryTree {
    fun delete(root: Path): Boolean {
        val absolute = root.toAbsolutePath().normalize()
        val name = absolute.fileName ?: return false
        val parent = absolute.parent ?: return false
        return try {
            Files.newDirectoryStream(parent).use { opened ->
                val secure = opened as? SecureDirectoryStream<Path> ?: return false
                deleteRoot(secure, name)
            }
        } catch (_: IOException) {
            false
        } catch (_: DirectoryIteratorException) {
            false
        }
    }

    private fun deleteRoot(parent: SecureDirectoryStream<Path>, name: Path): Boolean {
        val attributes = attributes(parent, name) ?: return true
        if (!attributes.isDirectory || attributes.isSymbolicLink) return unlink(parent, name, attributes)
        val opened = openDirectory(parent, name) ?: return unlinkReplacement(parent, name)
        val contentsRemoved = opened.use { sameDirectory(attributes, directoryAttributes(opened)) && deleteContents(opened) }
        if (!contentsRemoved) return false
        val current = attributes(parent, name) ?: return true
        if (!sameDirectory(attributes, current)) return false
        return deleteDirectory(parent, name)
    }

    private fun deleteContents(directory: SecureDirectoryStream<Path>): Boolean {
        var success = true
        for (entry in directory) {
            val name = entry.fileName ?: return false
            if (name.nameCount != 1) return false
            val attributes = attributes(directory, name)
            if (attributes == null) continue
            success = if (attributes.isDirectory && !attributes.isSymbolicLink) {
                deleteChildDirectory(directory, name, attributes)
            } else {
                unlink(directory, name, attributes)
            } && success
        }
        return success
    }

    private fun deleteChildDirectory(
        parent: SecureDirectoryStream<Path>, name: Path, expected: BasicFileAttributes,
    ): Boolean {
        val child = openDirectory(parent, name) ?: return unlinkReplacement(parent, name)
        val contentsRemoved = child.use { sameDirectory(expected, directoryAttributes(child)) && deleteContents(child) }
        if (!contentsRemoved) return false
        val current = attributes(parent, name) ?: return true
        if (!sameDirectory(expected, current)) return false
        return deleteDirectory(parent, name)
    }

    private fun openDirectory(parent: SecureDirectoryStream<Path>, name: Path): SecureDirectoryStream<Path>? =
        try { parent.newDirectoryStream(name, NOFOLLOW_LINKS) } catch (_: IOException) { null }

    private fun attributes(parent: SecureDirectoryStream<Path>, name: Path): BasicFileAttributes? = try {
        requireNotNull(parent.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS))
            .readAttributes()
    } catch (_: NoSuchFileException) { null }

    private fun directoryAttributes(directory: SecureDirectoryStream<Path>): BasicFileAttributes? = try {
        directory.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
    } catch (_: IOException) {
        null
    }

    private fun sameDirectory(expected: BasicFileAttributes, actual: BasicFileAttributes?): Boolean =
        actual?.isDirectory == true && !actual.isSymbolicLink &&
            expected.fileKey() != null && expected.fileKey() == actual.fileKey()

    private fun unlinkReplacement(parent: SecureDirectoryStream<Path>, name: Path): Boolean =
        attributes(parent, name)?.let { unlink(parent, name, it) } ?: true

    private fun unlink(parent: SecureDirectoryStream<Path>, name: Path, attributes: BasicFileAttributes): Boolean = try {
        if (attributes.isDirectory && !attributes.isSymbolicLink) false
        else { parent.deleteFile(name); true }
    } catch (_: IOException) {
        false
    }

    private fun deleteDirectory(parent: SecureDirectoryStream<Path>, name: Path): Boolean = try {
        parent.deleteDirectory(name)
        true
    } catch (_: IOException) {
        false
    }
}
