package com.seoin.authoring.content

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 작업본(`filesDir/books/<bookId>`)을 **공개 Downloads 폴더**로 복사해 태블릿으로 옮기게 한다.
 * 결과 경로: `Download/SeoinContent/books/<bookId>/...` (본가 앱 filesDir 위에 그대로 풀면 인식).
 *
 * - API 29+ : MediaStore.Downloads (권한 불필요), 같은 경로의 기존 파일은 지우고 다시 씀.
 * - API 26~28: 레거시 외부 저장소 직접 쓰기(WRITE_EXTERNAL_STORAGE).
 */
class DownloadsExporter(
    private val context: Context,
    private val writer: ContentWriter,
) {
    /** [bookId] 책 폴더 전체를 Downloads 로 내보낸다. 반환: 사용자에게 보여줄 경로 + 파일 수. */
    fun exportBook(bookId: String): Result {
        val bookDir = writer.bookDir(bookId)
        val files = bookDir.walkTopDown().filter { it.isFile }.toList()
        if (files.isEmpty()) return Result(0, "$EXPORT_ROOT/books/$bookId", "내보낼 파일이 없습니다.")

        var count = 0
        files.forEach { file ->
            val rel = file.relativeTo(bookDir).path.replace(File.separatorChar, '/') // 예: units/u1.json
            val subDir = rel.substringBeforeLast('/', "")          // units
            val name = rel.substringAfterLast('/')                  // u1.json
            val relativePath = buildList {
                add(EXPORT_ROOT); add("books"); add(bookId)
                if (subDir.isNotBlank()) addAll(subDir.split('/'))
            }.joinToString("/")
            if (writeOne(relativePath, name, mimeOf(name), file.readBytes())) count++
        }
        return Result(count, "$EXPORT_ROOT/books/$bookId", "Downloads 로 $count 개 파일 내보냄.")
    }

    private fun writeOne(relativePath: String, name: String, mime: String, bytes: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeViaMediaStore(relativePath, name, mime, bytes)
        } else {
            writeLegacy(relativePath, name, bytes)
        }
    }

    private fun writeViaMediaStore(relativePath: String, name: String, mime: String, bytes: ByteArray): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val fullRelative = "${Environment.DIRECTORY_DOWNLOADS}/$relativePath/"

        // 같은 경로의 기존 항목 제거(재내보내기 시 중복 방지).
        runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(fullRelative, name),
                null,
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    resolver.delete(android.content.ContentUris.withAppendedId(collection, id), null, null)
                }
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, fullRelative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return false
        return runCatching {
            resolver.openOutputStream(uri)!!.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        }.getOrElse {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    private fun writeLegacy(relativePath: String, name: String, bytes: ByteArray): Boolean {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(downloads, relativePath).apply { mkdirs() }
        return runCatching { File(dir, name).writeBytes(bytes); true }.getOrDefault(false)
    }

    private fun mimeOf(name: String): String = when {
        name.endsWith(".json", true) -> "application/json"
        name.endsWith(".png", true) -> "image/png"
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) -> "image/jpeg"
        name.endsWith(".webp", true) -> "image/webp"
        else -> "application/octet-stream"
    }

    data class Result(val fileCount: Int, val path: String, val message: String)

    private companion object {
        const val EXPORT_ROOT = "SeoinContent"
    }
}
