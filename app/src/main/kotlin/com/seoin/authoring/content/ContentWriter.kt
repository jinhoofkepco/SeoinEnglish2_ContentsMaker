package com.seoin.authoring.content

import android.content.Context
import com.seoin.authoring.model.BookManifest
import com.seoin.authoring.model.LessonUnit
import com.seoin.authoring.model.UnitRef
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 본가(SeoinEnglish)의 ContentWriter 와 동일한 레이아웃으로 `filesDir/books/<bookId>/` 에 쓴다.
 * 이 앱은 플레이어가 없으므로 이 폴더는 **작업본**이고, 실제 전달은 [DownloadsExporter] 가
 * 이 트리를 Downloads 로 복사한다.
 *
 * 레이아웃:
 * ```
 * filesDir/books/<bookId>/book.json                 (매니페스트, units[] 머지)
 * filesDir/books/<bookId>/units/<unitId>.json       (단원)
 * filesDir/books/<bookId>/images/<unitId>/<file>    (단어/장면 이미지)
 * ```
 */
class ContentWriter(
    private val context: Context,
) {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    fun bookDir(bookId: String): File =
        File(context.filesDir, "books/$bookId").apply { mkdirs() }

    /** 단원 이미지의 asset 상대 경로 (본가 로더가 읽는 형식). */
    fun imageAssetPath(bookId: String, unitId: String, fileName: String): String =
        "books/$bookId/images/$unitId/$fileName"

    fun imageFile(bookId: String, unitId: String, fileName: String): File {
        val dir = File(bookDir(bookId), "images/$unitId").apply { mkdirs() }
        return File(dir, fileName)
    }

    fun writeImage(bookId: String, unitId: String, fileName: String, bytes: ByteArray): File =
        imageFile(bookId, unitId, fileName).apply { writeBytes(bytes) }

    /** [unit] 을 [bookId] 아래에 쓰고 book.json 에 머지(없으면 생성). */
    fun writeUnit(
        bookId: String,
        bookTitle: String,
        unit: LessonUnit,
        level: String = "",
        coverEmoji: String = "📘",
    ): File {
        val dir = bookDir(bookId)
        File(dir, "units").mkdirs()
        val unitFileRel = "units/${unit.unitId}.json"
        File(dir, unitFileRel).writeText(json.encodeToString(LessonUnit.serializer(), unit))

        val manifestFile = File(dir, "book.json")
        val existing = manifestFile.takeIf { it.isFile }
            ?.let { runCatching { json.decodeFromString(BookManifest.serializer(), it.readText()) }.getOrNull() }
        val ref = UnitRef(unitId = unit.unitId, title = unit.title, file = unitFileRel)
        val manifest = if (existing == null) {
            BookManifest(
                bookId = bookId,
                title = bookTitle.ifBlank { bookId },
                level = level,
                coverEmoji = coverEmoji,
                units = listOf(ref),
            )
        } else {
            val units = existing.units.filterNot { it.unitId == unit.unitId } + ref
            existing.copy(title = existing.title.ifBlank { bookTitle }, units = units)
        }
        manifestFile.writeText(json.encodeToString(BookManifest.serializer(), manifest))
        return File(dir, unitFileRel)
    }
}
