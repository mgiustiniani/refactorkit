package org.refactorkit.core

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Best-effort cleanup of an application-owned temporary tree without following symbolic links. */
object OwnedTemporaryTree {
    fun delete(root: Path): Boolean {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return true
        val visitor = DeletingVisitor()
        return try {
            Files.walkFileTree(root, visitor)
            visitor.success
        } catch (_: IOException) {
            false
        }
    }

    private class DeletingVisitor : SimpleFileVisitor<Path>() {
        var success = true

        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult = remove(file)

        override fun visitFileFailed(file: Path, failure: IOException): FileVisitResult {
            success = false
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(directory: Path, failure: IOException?): FileVisitResult {
            if (failure != null) success = false
            return remove(directory)
        }

        private fun remove(path: Path): FileVisitResult {
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
                success = false
            }
            return FileVisitResult.CONTINUE
        }
    }
}
