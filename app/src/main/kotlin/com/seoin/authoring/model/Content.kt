package com.seoin.authoring.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 출력 JSON 계약 — 본가(SeoinEnglish) `book.json` / 단원 JSON 과 1:1 로 동일하다.
 * 이 앱이 만든 파일을 본가 앱 `filesDir/books/` 위에 풀면 그대로 인식된다.
 */

@Serializable
data class BookManifest(
    val schemaVersion: Int = 2,
    val bookId: String,
    val title: String,
    val level: String = "",
    val coverEmoji: String = "📘",
    val units: List<UnitRef> = emptyList(),
)

@Serializable
data class UnitRef(
    val unitId: String,
    val title: String,
    val file: String,
)

@Serializable
data class LessonUnit(
    val schemaVersion: Int = 2,
    val unitId: String,
    val title: String,
    val level: String = "",
    val content: LessonContent,
    val steps: List<StepDef> = emptyList(),
)

/** 단원의 공유 "재료". 스텝이 id 로 참조한다. story_comic/passage_read 는 params 자급자족. */
@Serializable
data class LessonContent(
    val words: List<Word> = emptyList(),
    val comic: Comic = Comic(),
    val passage: Passage? = null,
)

@Serializable
data class Word(
    val id: String,
    val text: String,
    val meaningKo: String = "",
    val emoji: String = "",
    val example: String = "",
    val similarWords: List<String> = emptyList(),
)

@Serializable
data class Comic(
    val panels: List<ComicPanel> = emptyList(),
)

@Serializable
data class ComicPanel(
    val id: String,
    val speaker: String = "",
    val text: String = "",
    val emojiScene: String = "",
    val focusWordIds: List<String> = emptyList(),
)

@Serializable
data class Passage(
    val id: String,
    val title: String = "",
    val text: String = "",
    val sentences: List<String> = emptyList(),
    val chunks: List<Chunk> = emptyList(),
    val questions: List<Question> = emptyList(),
)

@Serializable
data class Chunk(
    val id: String,
    val text: String,
    val meaningKo: String = "",
)

@Serializable
data class Question(
    val id: String,
    val type: String = "multiple_choice",
    val question: String,
    val choices: List<String> = emptyList(),
    val answer: String,
)

/**
 * 단원 `steps` 배열의 한 항목.
 * [params] 는 원본 [JsonObject] 그대로 둔다 — 각 스텝이 자기 스키마를 파싱한다.
 */
@Serializable
data class StepDef(
    val id: String,
    val type: String,
    val params: JsonObject = JsonObject(emptyMap()),
)
