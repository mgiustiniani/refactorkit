package org.refactorkit.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes

/** Inspects and removes only operation-authorized directories inside the journaled destination. */
internal object RollbackEmptyDirectories {
    fun validateScope(scope: Set<Path>, created: List<Path>, images: List<FileImage>) {
        require(scope.all { path ->
            !path.isAbsolute && path == path.normalize() && path.toString().isNotBlank() &&
                !path.startsWith("..") && !path.startsWith(".refactorkit") &&
                path !in created && (path.parent in scope || path.parent in created) &&
                images.none { it.path == path || it.path.startsWith(path) }
        }) { "Rollback empty-directory authorization escapes the new destination or overlaps a file image" }
    }

    private const val RECEIPT_PREFIX = "directory-v2:"

    @Serializable
    private data class DirectoryIdentity(
        val key: String,
        val creationTime: String,
        val creationTimeMatchesModifiedTime: Boolean,
        val owner: String?,
        val group: String?,
        val permissions: List<String>?,
    ) {
        // Some providers report modification time as creation time. Allow that
        // value to advance only after an authorized removal changed this directory.
        fun matches(current: DirectoryIdentity, childRemoved: Boolean = false): Boolean =
            key == current.key && owner == current.owner && group == current.group && permissions == current.permissions &&
                (creationTime == current.creationTime ||
                    childRemoved && creationTimeMatchesModifiedTime && current.creationTimeMatchesModifiedTime)

        fun receipt(): String = RECEIPT_PREFIX + Json.encodeToString(this)

        fun legacyReceipt(): String = listOf(key, creationTime, owner, group, permissions).joinToString("|")
    }

    fun observe(root: Path, scope: Set<Path>): Map<Path, String> =
        inspect(root, scope).mapValues { (_, identity) -> identity.receipt() }

    fun verifyRecorded(root: Path, identities: Map<Path, String>) {
        verify(root, identities)
    }

    /** Upgrades only legacy receipts that still pass their original exact match. */
    fun verifiedRecoveryReceipts(root: Path, identities: Map<Path, String>): Map<Path, String> {
        val present = verify(root, identities)
        return identities.mapValues { (path, receipt) ->
            if (receipt.startsWith(RECEIPT_PREFIX)) receipt else present[path]?.receipt() ?: receipt
        }
    }

    fun remove(root: Path, identities: Map<Path, String>) {
        val present = verify(root, identities)
        val children = present.keys.groupBy { it.parent }
        val roots = present.keys.filter { it.parent !in present }.sorted()
        for (path in roots) {
            withParent(root.resolve(path)) { parent ->
                removeDirectory(parent, path, present, children)
            }
        }
    }

    private fun verify(root: Path, receipts: Map<Path, String>): Map<Path, DirectoryIdentity> {
        val present = inspect(root, receipts.keys)
        require(present.keys.none { it.parent in receipts && it.parent !in present }) {
            "A recorded rollback directory is missing its authorized parent"
        }
        val parentsOfRemovedChildren = (receipts.keys - present.keys).mapTo(hashSetOf()) { it.parent }
        for ((path, actual) in present) {
            val receipt = receipts.getValue(path)
            val matches = if (receipt.startsWith(RECEIPT_PREFIX)) {
                val expected = Json.decodeFromString<DirectoryIdentity>(receipt.removePrefix(RECEIPT_PREFIX))
                expected.matches(actual, childRemoved = path in parentsOfRemovedChildren)
            } else {
                actual.legacyReceipt() == receipt
            }
            require(matches) { "A directory authorized for rollback has changed identity or metadata: $path" }
        }
        return present
    }

    private fun inspect(root: Path, paths: Set<Path>): Map<Path, DirectoryIdentity> =
        paths.mapNotNull { path ->
            try {
                path to withParent(root.resolve(path)) { parent -> identity(parent, path.fileName) }
            } catch (_: NoSuchFileException) {
                null
            }
        }.toMap()

    private fun removeDirectory(
        parent: SecureDirectoryStream<Path>,
        path: Path,
        verified: Map<Path, DirectoryIdentity>,
        children: Map<Path?, List<Path>>,
    ) {
        val name = path.fileName
        val expected = verified.getValue(path)
        require(expected.matches(identity(parent, name))) { "Rollback directory changed: $path" }
        parent.newDirectoryStream(name, NOFOLLOW_LINKS).use { directory ->
            require(expected.matches(identity(directory))) { "Opened rollback directory changed: $path" }
            val descendants = children[path].orEmpty()
            for (child in descendants.sorted()) {
                removeDirectory(directory, child, verified, children)
            }
            val childRemoved = descendants.isNotEmpty()
            require(expected.matches(identity(directory), childRemoved) &&
                expected.matches(identity(parent, name), childRemoved)) {
                "Rollback directory changed: $path"
            }
            parent.deleteDirectory(name)
        }
    }

    private fun identity(parent: SecureDirectoryStream<Path>, name: Path): DirectoryIdentity = identity(
        parent.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes(),
        parent.getFileAttributeView(name, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)?.readAttributes(),
    )

    private fun identity(directory: SecureDirectoryStream<Path>): DirectoryIdentity = identity(
        directory.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes(),
        directory.getFileAttributeView(PosixFileAttributeView::class.java)?.readAttributes(),
    )

    private fun identity(attrs: BasicFileAttributes, posix: PosixFileAttributes?): DirectoryIdentity {
        require(attrs.isDirectory && !attrs.isSymbolicLink) { "Rollback output is not a no-follow directory" }
        val key = requireNotNull(attrs.fileKey()) { "Filesystem does not expose rollback directory identity" }
        return DirectoryIdentity(
            key.toString(),
            attrs.creationTime().toString(),
            attrs.creationTime() == attrs.lastModifiedTime(),
            posix?.owner()?.name,
            posix?.group()?.name,
            posix?.permissions()?.sorted()?.map { it.name },
        )
    }

    private fun <T> withParent(path: Path, action: (SecureDirectoryStream<Path>) -> T): T {
        val root = requireNotNull(path.root)
        Files.newDirectoryStream(root).use { directory ->
            val secure = requireNotNull(directory as? SecureDirectoryStream<Path>) {
                "Filesystem does not expose no-follow directory removal"
            }
            return descend(secure, root.relativize(requireNotNull(path.parent)), 0, action)
        }
    }

    private fun <T> descend(
        directory: SecureDirectoryStream<Path>, path: Path, index: Int,
        action: (SecureDirectoryStream<Path>) -> T,
    ): T {
        if (index == path.nameCount || path.toString().isEmpty()) return action(directory)
        return directory.newDirectoryStream(path.getName(index), NOFOLLOW_LINKS).use {
            descend(it, path, index + 1, action)
        }
    }
}
