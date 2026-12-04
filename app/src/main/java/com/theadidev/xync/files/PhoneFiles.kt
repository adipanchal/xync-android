package com.theadidev.xync.files

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.FsEntry
import com.theadidev.xync.protocol.FsVolume
import com.theadidev.xync.protocol.FsChanged
import com.theadidev.xync.protocol.FsCopy
import com.theadidev.xync.protocol.FsDelete
import com.theadidev.xync.protocol.FsList
import com.theadidev.xync.protocol.FsListing
import com.theadidev.xync.protocol.FsMkdir
import com.theadidev.xync.protocol.FsPull
import com.theadidev.xync.protocol.FsPulling
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.crypto.hex
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLConnection
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.Executor

/** A mounted storage volume (PROTOCOL.md §6.11): internal storage, an SD card, a USB drive. */
data class Volume(val id: String, val label: String, val kind: String, val dir: File, val writable: Boolean)

/** PROTOCOL.md §6.11 paths: "/"-separated, first segment = volume id, "" = the list of volumes. */
object StoragePaths {
    /** Volume + file for "<volume id>/rest"; null for "", a bad segment or an unknown volume. */
    fun resolve(volumes: List<Volume>, path: String): Pair<Volume, File>? {
        if (path.isEmpty()) return null
        val id = path.substringBefore('/')
        val vol = volumes.firstOrNull { it.id == id } ?: return null
        if (!path.contains('/')) return vol to vol.dir
        val rest = path.substringAfter('/')
        if (rest.isEmpty()) return null // "primary/": empty segment
        return resolve(vol.dir, rest)?.let { vol to it }
    }

    /** The file for [rel] under [root], or null if [rel] has an empty, "." or ".." segment. */
    fun resolve(root: File, rel: String): File? {
        if (rel.isEmpty()) return root
        val parts = rel.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return File(root, parts.joinToString(File.separator))
    }

    fun isLink(f: File) = runCatching { Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
}

/** A file sent straight from shared storage (Mac pulled it). Unlike CachedSource, close() keeps the file. */
class PathSource(private val file: File, override val name: String, override val mime: String) : OutgoingSource {
    override val size: Long = file.length()
    private var raf: RandomAccessFile? = null
    private var hash: String? = null

    @Synchronized
    override fun read(offset: Long, len: Int): ByteArray {
        val f = raf ?: RandomAccessFile(file, "r").also { raf = it }
        f.seek(offset)
        return ByteArray(len).also { f.readFully(it) }
    }

    @Synchronized
    override fun sha256(): String = hash ?: digest(file.inputStream()).also { hash = it }

    @Synchronized
    override fun close() {
        runCatching { raf?.close() }
        raf = null
    }
}

/**
 * Phone file browser (PROTOCOL.md §6.11). Pure JVM: answers fs.list, and fs.pull by sending every
 * file under the path through the transfer engine ([offer] = FileTransfers.send with pullId/relPath).
 * fs.mkdir / fs.copy / fs.delete run on [editWorker], so a long copy doesn't hold up browsing;
 * [onAdded] gets the files a copy or move created (for the media scanner).
 */
class PhoneFilesSync(
    private val send: (Msg) -> Boolean,
    private val worker: Executor,
    private val volumes: () -> List<Volume>,
    private val hasAccess: () -> Boolean,
    private val offer: (src: OutgoingSource, pullId: String, relPath: String) -> Unit,
    private val mime: (String) -> String = { URLConnection.guessContentTypeFromName(it) ?: "application/octet-stream" },
    private val editWorker: Executor = worker,
    private val onAdded: (List<File>) -> Unit = {},
) : Feature {
    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is FsList -> { worker.execute { send(runCatching { list(msg) }.getOrElse { FsListing(msg.id, msg.path, emptyList(), "failed") }) }; FeatureResult.Handled() }
        is FsPull -> { worker.execute { runCatching { pull(msg) }.onFailure { send(FsPulling(msg.id, 0, 0, "failed")) } }; FeatureResult.Handled() }
        is FsMkdir -> edit(msg.id) { mkdir(msg) }
        is FsCopy -> edit(msg.id) { copy(msg) }
        is FsDelete -> edit(msg.id) { delete(msg) }
        else -> FeatureResult.NotMine
    }

    private class EditError(val code: String) : Exception(code)

    /** Run [work], then answer fs.changed (always exactly one). */
    private fun edit(refId: String, work: () -> Unit): FeatureResult {
        editWorker.execute {
            val error = try {
                if (!hasAccess()) throw EditError("permission_denied")
                work()
                null
            } catch (e: EditError) { e.code } catch (e: Exception) { "failed" }
            send(FsChanged(refId, error))
        }
        return FeatureResult.Handled()
    }

    /** An existing item inside a volume (never the volume itself, never a link). */
    private fun item(vols: List<Volume>, path: String): Pair<Volume, File> =
        StoragePaths.resolve(vols, path)?.takeIf { (_, f) -> path.contains('/') && f.exists() && !StoragePaths.isLink(f) } ?: throw EditError("not_found")

    private fun writable(v: Volume) { if (!v.writable) throw EditError("permission_denied") }

    private fun mkdir(m: FsMkdir) {
        val (vol, dir) = StoragePaths.resolve(volumes(), m.path)?.takeIf { m.path.contains('/') } ?: throw EditError("not_found")
        writable(vol)
        if (dir.parentFile?.isDirectory != true) throw EditError("not_found")
        if (dir.exists()) throw EditError("exists")
        if (!dir.mkdir()) throw EditError("failed")
    }

    private fun delete(m: FsDelete) {
        val vols = volumes()
        val items = m.paths.map { item(vols, it) }
        items.forEach { (v, _) -> writable(v) }
        items.forEach { (_, f) -> deleteTree(f) }
    }

    private fun copy(m: FsCopy) {
        val vols = volumes()
        val (destVol, dest) = StoragePaths.resolve(vols, m.destDir)?.takeIf { it.second.isDirectory } ?: throw EditError("not_found")
        writable(destVol)
        val items = m.paths.map { item(vols, it) }
        for ((v, f) in items) {
            if (m.move) writable(v)
            if (f.isDirectory && dest.canonicalFile.startsWith(f.canonicalFile)) throw EditError("failed") // into itself
        }
        for ((_, src) in items) {
            if (m.move && src.parentFile?.canonicalFile == dest.canonicalFile) continue // already there
            val target = freeName(dest, src)
            val renamed = m.move && runCatching { Files.move(src.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }.isSuccess
            if (!renamed) { // a copy, or a move to another volume
                if (src.walkTopDown().filter { it.isFile }.sumOf { it.length() } > dest.usableSpace) throw EditError("no_space")
                try { copyTree(src, target) } catch (e: IOException) {
                    runCatching { deleteTree(target) }
                    throw e
                }
                if (m.move) deleteTree(src)
            }
            onAdded(target.walkTopDown().filter { it.isFile }.toList())
        }
    }

    private fun freeName(dir: File, src: File): File {
        val stem = if (src.isDirectory) src.name else src.nameWithoutExtension
        val ext = if (src.isDirectory || src.extension.isEmpty()) "" else "." + src.extension
        return generateSequence(0) { it + 1 }.map { n -> File(dir, if (n == 0) src.name else "$stem ($n)$ext") }.first { !it.exists() }
    }

    private fun copyTree(src: File, target: File) {
        val from = src.toPath()
        fun to(p: Path) = target.toPath().resolve(from.relativize(p).toString()).let { if (p == from) target.toPath() else it }
        Files.walkFileTree(from, object : SimpleFileVisitor<Path>() { // doesn't follow links
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.createDirectory(to(dir))
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    Files.copy(file, to(file), LinkOption.NOFOLLOW_LINKS)
                    to(file).toFile().setLastModified(attrs.lastModifiedTime().toMillis())
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun deleteTree(f: File) {
        Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() { // a link is deleted, not what it points to
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun list(m: FsList): FsListing {
        if (m.path.isEmpty()) return FsListing(m.id, "", volumes().map { v -> // no permission needed for the list itself
            FsEntry(v.id, true, 0, runCatching { v.dir.lastModified() }.getOrDefault(0),
                FsVolume(v.label, v.kind, runCatching { v.dir.totalSpace }.getOrDefault(0), runCatching { v.dir.usableSpace }.getOrDefault(0), v.writable))
        })
        if (!hasAccess()) return FsListing(m.id, m.path, emptyList(), "permission_denied")
        val dir = StoragePaths.resolve(volumes(), m.path)?.second?.takeIf { it.isDirectory }
            ?: return FsListing(m.id, m.path, emptyList(), "not_found")
        val children = dir.listFiles() ?: return FsListing(m.id, m.path, emptyList(), "failed")
        val entries = children.filter { !StoragePaths.isLink(it) }.map {
            val d = it.isDirectory
            FsEntry(it.name, d, if (d) 0 else it.length(), it.lastModified())
        }
        return FsListing(m.id, m.path, entries)
    }

    private fun pull(m: FsPull) {
        if (!hasAccess()) { send(FsPulling(m.id, 0, 0, "permission_denied")); return }
        // inside a volume only (≥ 2 segments): never a whole SD card or the whole internal storage
        val target = StoragePaths.resolve(volumes(), m.path)?.second?.takeIf { it.exists() && m.path.contains('/') }
        if (target == null) { send(FsPulling(m.id, 0, 0, "not_found")); return }
        val files = if (target.isFile) listOf(target)
            else target.walkTopDown().onEnter { !StoragePaths.isLink(it) }.filter { it.isFile && !StoragePaths.isLink(it) }.toList()
        val base = target.parentFile ?: target
        send(FsPulling(m.id, files.size, files.sumOf { it.length() }))
        for (f in files) offer(PathSource(f, f.name, mime(f.name)), m.id, f.relativeTo(base).invariantSeparatorsPath)
    }
}

internal fun digest(input: java.io.InputStream): String = input.use {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(1 shl 16)
    while (true) {
        val n = it.read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
    }
    md.digest().hex()
}
