package com.xpanmode.camera.processing

import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.ColorFilter
import java.io.File

data class CaptureJob(
    val jobId: String,
    val mediaUri: String,
    val framePaths: List<String>,
    val aiLevel: AiEnhanceLevel,
    val filter: ColorFilter,
    val xpanCrop: Boolean,
    val createdAtMs: Long
)

/**
 * Pure-Kotlin FIFO persistent queue store using an escaped record format so it executes cleanly
 * on both Android runtime and JVM unit tests without org.json stubs.
 */
class CaptureJobStore(private val queueDir: File) {
    private val indexFile = File(queueDir, "pending_jobs.tsv")
    private val lock = Any()

    init {
        if (!queueDir.exists()) queueDir.mkdirs()
    }

    fun enqueue(job: CaptureJob) = synchronized(lock) {
        val jobs = readAllLocked().toMutableList()
        if (jobs.none { it.jobId == job.jobId }) {
            jobs.add(job)
            writeAllLocked(jobs)
        }
    }

    fun peek(): CaptureJob? = synchronized(lock) {
        readAllLocked().firstOrNull()
    }

    fun listAll(): List<CaptureJob> = synchronized(lock) {
        readAllLocked()
    }

    fun count(): Int = synchronized(lock) {
        readAllLocked().size
    }

    fun remove(jobId: String) = synchronized(lock) {
        val jobs = readAllLocked().filterNot { it.jobId == jobId }
        writeAllLocked(jobs)
    }

    fun deleteTempFiles(job: CaptureJob) {
        for (path in job.framePaths) {
            try {
                File(path).delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun readAllLocked(): List<CaptureJob> {
        if (!indexFile.exists()) return emptyList()
        return try {
            indexFile.readLines(Charsets.UTF_8)
                .filter { it.isNotBlank() }
                .mapNotNull { deserialize(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAllLocked(jobs: List<CaptureJob>) {
        if (!queueDir.exists()) queueDir.mkdirs()
        val content = jobs.joinToString("\n") { serialize(it) }
        val tmpFile = File(queueDir, "pending_jobs.tsv.tmp")
        tmpFile.writeText(content, Charsets.UTF_8)
        if (indexFile.exists()) indexFile.delete()
        if (!tmpFile.renameTo(indexFile)) {
            indexFile.writeText(content, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    internal fun serialize(job: CaptureJob): String {
        val escapedPaths = job.framePaths.joinToString("|") { escape(it) }
        return listOf(
            escape(job.jobId),
            escape(job.mediaUri),
            escapedPaths,
            job.aiLevel.name,
            job.filter.name,
            job.xpanCrop.toString(),
            job.createdAtMs.toString()
        ).joinToString("\t")
    }

    internal fun deserialize(line: String): CaptureJob? {
        val parts = line.split("\t")
        if (parts.size < 7) return null
        val jobId = unescape(parts[0])
        val mediaUri = unescape(parts[1])
        val framePaths = if (parts[2].isEmpty()) {
            emptyList()
        } else {
            parts[2].split("|").map { unescape(it) }.filter { it.isNotEmpty() }
        }
        val aiLevel = AiEnhanceLevel.fromName(parts[3])
        val filter = ColorFilter.fromName(parts[4])
        val xpanCrop = parts[5].toBooleanStrictOrNull() ?: true
        val createdAtMs = parts[6].toLongOrNull() ?: 0L
        if (jobId.isEmpty() || mediaUri.isEmpty()) return null
        return CaptureJob(jobId, mediaUri, framePaths, aiLevel, filter, xpanCrop, createdAtMs)
    }

    private fun escape(value: String): String =
        value.replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("|", "\\p")

    private fun unescape(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> sb.append('\\')
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'p' -> sb.append('|')
                    else -> sb.append(value[i + 1])
                }
                i += 2
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }
}
