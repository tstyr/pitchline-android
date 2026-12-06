package com.pitchline.android

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val ARCHIVE_FORMAT = "Pitchline project 1"
private const val ARCHIVE_FORMAT_FILE = "pitchline-format.txt"
private const val ARCHIVE_ENTRY_LIMIT = 192
private const val MINIMUM_FREE_SPACE = 16 * 1024 * 1024L
private val archiveName = Regex("(?:project\\.pitchline|comparison\\.json|original\\.pcm|(?:track|vocal|backing)-[a-zA-Z0-9.-]+\\.pcm|pitch-[a-zA-Z0-9.-]+\\.bin)")

suspend fun writeProjectArchive(directory: File, output: OutputStream, progress: Progress) {
    val files = directory.listFiles().orEmpty().filter { it.isFile && archiveName.matches(it.name) }.sortedBy(File::name)
    check(files.any { it.name == "project.pitchline" } && files.any { it.name == "original.pcm" }) { "プロジェクトファイルが不足しています" }
    val total = files.sumOf(File::length).coerceAtLeast(1)
    val context = currentCoroutineContext()
    ZipOutputStream(output.buffered()).use { archive ->
        archive.setLevel(1)
        archive.putNextEntry(ZipEntry(ARCHIVE_FORMAT_FILE))
        archive.write(ARCHIVE_FORMAT.toByteArray())
        archive.closeEntry()
        var written = 0L
        val buffer = ByteArray(65536)
        for (file in files) {
            context.ensureActive()
            archive.putNextEntry(ZipEntry(file.name))
            file.inputStream().buffered().use { input ->
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    archive.write(buffer, 0, count)
                    written += count
                    progress(written.toFloat() / total)
                }
            }
            archive.closeEntry()
        }
    }
}

suspend fun extractProjectArchive(input: InputStream, directory: File) {
    val context = currentCoroutineContext()
    val free = (directory.usableSpace - MINIMUM_FREE_SPACE).coerceAtLeast(0)
    val seen = HashSet<String>()
    var bytes = 0L
    ZipInputStream(input.buffered()).use { archive ->
        require(archive.nextEntry?.name == ARCHIVE_FORMAT_FILE) { "Pitchlineのバックアップを選んでください" }
        val header = ByteArray(ARCHIVE_FORMAT.length + 1)
        var size = 0
        while (size < header.size) {
            val count = archive.read(header, size, header.size - size)
            if (count < 0) break
            size += count
        }
        require(String(header, 0, size, Charsets.UTF_8) == ARCHIVE_FORMAT) { "未対応のバックアップ形式です" }
        archive.closeEntry()
        val buffer = ByteArray(65536)
        while (true) {
            context.ensureActive()
            val entry = archive.nextEntry ?: break
            require(!entry.isDirectory && archiveName.matches(entry.name) && entry.name.length <= 160 &&
                seen.add(entry.name) && seen.size <= ARCHIVE_ENTRY_LIMIT) { "バックアップ内のファイル名が不正です" }
            var entryBytes = 0L
            File(directory, entry.name).outputStream().buffered().use { output ->
                while (true) {
                    context.ensureActive()
                    val count = archive.read(buffer)
                    if (count < 0) break
                    bytes += count
                    entryBytes += count
                    require(bytes <= free) { "バックアップを展開する空き容量が不足しています" }
                    if (entry.name.endsWith(".json") || entry.name.endsWith(".pitchline")) {
                        require(entryBytes <= 64 * 1024 * 1024L) { "バックアップのメタデータが大きすぎます" }
                    }
                    output.write(buffer, 0, count)
                }
            }
            archive.closeEntry()
        }
    }
    require("project.pitchline" in seen && "original.pcm" in seen) { "バックアップにプロジェクトまたは原音がありません" }
}
