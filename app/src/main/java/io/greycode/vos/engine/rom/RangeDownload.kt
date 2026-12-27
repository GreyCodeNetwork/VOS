package io.greycode.vos.engine.rom

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import kotlin.coroutines.coroutineContext

/**
 * Downloads one large file as [SEGMENTS] byte ranges at once (from NestBox 0.8.3): file hosts cap
 * each connection, so several are much faster than one. Each range's progress is kept in
 * <part>.seg, so a stopped download resumes where every range left off.
 *
 * [open] connects for the bytes from..to (both included) and throws an IOException when it can't.
 */
internal class RangeDownload(
    private val part: File,
    private val total: Long,
    private val retryDelayMs: Long = 2_000,
    private val open: (from: Long, to: Long) -> HttpURLConnection,
) {
    /** The bytes [start]..[end], of which the first [done] are written. */
    private class Segment(val start: Long, val end: Long, @Volatile var done: Long) {
        val next get() = start + done
        val complete get() = next > end
    }

    private val segFile = segFile(part)
    private val lock = Any()

    /**
     * Fills [part]. Returns false, with nothing left on disk, when the server does not answer range
     * requests. [progress] gets the bytes written so far.
     */
    suspend fun run(progress: (Long) -> Unit): Boolean {
        val segs = saved(part, total)?.map { Segment(it[0], it[1], it[2]) } ?: start() ?: return false
        save(segs)
        var shown = 0L
        fun report() = synchronized(lock) {
            val done = segs.sumOf { it.done }
            if (done - shown > REPORT_BYTES) {
                shown = done
                progress(done)
            }
        }
        coroutineScope {
            for (seg in segs) launch(Dispatchers.IO) { fetch(seg, segs, ::report) }
        }
        segFile.delete()
        return true
    }

    /** New segments over a file of the full size, or null when the server has no ranges. */
    private fun start(): List<Segment>? {
        segFile.delete()
        val probe = open(0, 0)
        val ranges = probe.responseCode == HttpURLConnection.HTTP_PARTIAL
        probe.disconnect()
        if (!ranges) {
            // One stream would resume from the length of what is there
            if (part.length() >= total) part.delete()
            return null
        }
        // The mark first: a full-size file without it would look like a finished download
        val size = (total + SEGMENTS - 1) / SEGMENTS
        val segs = (0 until SEGMENTS).map { i -> Segment(i * size, minOf(total, (i + 1) * size) - 1, 0) }
        save(segs)
        RandomAccessFile(part, "rw").use { it.setLength(total) }
        return segs
    }

    private suspend fun fetch(seg: Segment, segs: List<Segment>, report: () -> Unit) {
        var failures = 0
        while (!seg.complete) {
            val before = seg.done
            val error = try {
                val conn = open(seg.next, seg.end)
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL) throw IOException("Download failed (no range support)")
                    copy(conn, seg, segs, report)
                } finally {
                    conn.disconnect()
                }
                if (seg.complete) null else IOException("The download broke off")
            } catch (e: IOException) {
                e
            }
            save(segs)
            if (error == null) return
            // Only tries that got nothing count: a long download on a shaky network still finishes
            failures = if (seg.done > before) 1 else failures + 1
            if (failures >= MAX_FAILURES) throw error
            delay(retryDelayMs * failures)
        }
    }

    private suspend fun copy(conn: HttpURLConnection, seg: Segment, segs: List<Segment>, report: () -> Unit) {
        RandomAccessFile(part, "rw").use { file ->
            file.seek(seg.next)
            conn.inputStream.use { input ->
                val buf = ByteArray(1 shl 16)
                var unsaved = 0L
                while (!seg.complete) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), seg.end - seg.next + 1).toInt())
                    if (n < 0) return
                    file.write(buf, 0, n)
                    seg.done += n
                    unsaved += n
                    if (unsaved > SAVE_BYTES) {
                        unsaved = 0
                        save(segs)
                    }
                    report()
                }
            }
        }
    }

    private fun save(segs: List<Segment>) = synchronized(lock) {
        segFile.writeText(segs.joinToString("\n") { "${it.start} ${it.end} ${it.done}" })
    }

    companion object {
        const val SEGMENTS = 6
        private const val MAX_FAILURES = 5
        private const val SAVE_BYTES = 8_000_000L
        private const val REPORT_BYTES = 4_000_000L

        fun segFile(part: File) = File(part.path + ".seg")

        /** The saved segments (start, end, done) of an unfinished download, or null when there is none to resume. */
        private fun saved(part: File, total: Long): List<LongArray>? = runCatching {
            segFile(part).readLines().filter { it.isNotBlank() }.map { l -> l.trim().split(' ').map { it.toLong() }.toLongArray() }
        }.getOrNull()?.takeIf { s ->
            // They must cover the file exactly; a mark that was cut off while it was written does not
            var next = 0L
            part.length() == total && s.isNotEmpty() && s.all { seg ->
                val ok = seg.size == 3 && seg[0] == next && seg[1] >= seg[0] && seg[2] in 0..(seg[1] - seg[0] + 1)
                if (ok) next = seg[1] + 1
                ok
            } && next == total
        }

        /** Bytes already on disk for this download, in one piece or in ranges. */
        fun bytesOnDisk(part: File, total: Long): Long =
            if (segFile(part).exists()) saved(part, total)?.sumOf { it[2] } ?: 0L else part.length()
    }
}
