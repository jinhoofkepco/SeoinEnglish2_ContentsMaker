package com.seoin.authoring

import android.app.Application
import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.seoin.authoring.content.ContentWriter
import com.seoin.authoring.content.DownloadsExporter
import com.seoin.authoring.model.LessonContent
import com.seoin.authoring.model.LessonUnit
import com.seoin.authoring.model.StepDef
import com.seoin.authoring.web.AuthoringWebGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 마스터 저작 도구(콘텐츠 만들기) — story_comic(단어만화) / passage_read(지문) 단원을 GPT로 만든다.
 *
 * 본가(SeoinEnglish) AuthoringViewModel 을 그대로 가져오되 Hilt/플레이어 의존을 제거하고,
 * 저장 후에는 작업본을 **Downloads 로 자동 내보내** 태블릿 전송에 쓰게 했다.
 */
class AuthoringViewModel(
    app: Application,
) : AndroidViewModel(app) {

    private val gateway = AuthoringWebGateway(app.applicationContext)
    private val writer = ContentWriter(app.applicationContext)
    private val exporter = DownloadsExporter(app.applicationContext, writer)

    data class State(
        val bookId: String = "book_a",
        val bookTitle: String = "Emoji English Book A",
        val unitId: String = "",
        val unitTitle: String = "",
        val source: String = "",
        val running: Boolean = false,
        val status: String = "",
        val words: List<String> = emptyList(),
        val sentences: List<String> = emptyList(),
        val unitJsonPreview: String = "",
        val savedUnit: Boolean = false,
        val error: String? = null,
        val passagePhotoCount: Int = 0,
        val wordPhotoCount: Int = 0,
        val exportPath: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var passagePhotoUris: List<Uri> = emptyList()
    private var wordPhotoUris: List<Uri> = emptyList()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = true }

    private data class PageSentences(val pageNumber: Int, val sentences: List<String>)

    fun provideView(): WebView = gateway.provideView()

    /** 렌더러가 죽어 웹뷰가 새로 만들어진 횟수 — 화면이 AndroidView 를 다시 붙이는 key. */
    val webReloads: StateFlow<Int> = gateway.reloads

    fun setPassagePhotos(uris: List<Uri>) {
        passagePhotoUris = uris
        _state.update {
            it.copy(
                passagePhotoCount = uris.size,
                status = if (uris.isNotEmpty()) "지문사진 ${uris.size}장 준비됨." else it.status,
            )
        }
    }

    fun addPassagePhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val before = passagePhotoUris.size
        val merged = mergePhotoUris(passagePhotoUris, uris)
        passagePhotoUris = merged
        val added = merged.size - before
        _state.update {
            it.copy(
                passagePhotoCount = merged.size, error = null,
                status = "지문사진 ${merged.size}장 준비됨 — 이번에 ${added.coerceAtLeast(0)}장 추가.",
            )
        }
    }

    fun addWordPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val before = wordPhotoUris.size
        val merged = mergePhotoUris(wordPhotoUris, uris)
        wordPhotoUris = merged
        val added = merged.size - before
        _state.update {
            it.copy(
                wordPhotoCount = merged.size, error = null,
                status = "단어사진 ${merged.size}장 준비됨 — 이번에 ${added.coerceAtLeast(0)}장 추가.",
            )
        }
    }

    fun setBookId(v: String) = _state.update { it.copy(bookId = slugId(v).ifBlank { "book_a" }) }
    fun setBookTitle(v: String) = _state.update { it.copy(bookTitle = v) }
    fun setUnitId(v: String) = _state.update { it.copy(unitId = slugId(v)) }
    fun setUnitTitle(v: String) = _state.update { it.copy(unitTitle = v) }
    fun setSource(v: String) = _state.update { it.copy(source = v) }

    fun extractFromSource() {
        val s = _state.value
        if (s.running) return
        if (s.source.isBlank()) { _state.update { it.copy(error = "소스 텍스트를 입력하세요.") }; return }
        runStep("extract words from source") {
            val words = extractWords(s.source)
            if (words.isEmpty()) error("단어 추출 실패(응답에서 배열을 못 찾음).")
            _state.update { it.copy(words = words, status = "단어 ${words.size}개 추출됨. 다음 ‘만화JSON’.") }
        }
    }

    fun extractWordsAuto() {
        val s = _state.value
        if (s.running) return
        when {
            s.wordPhotoCount > 0 -> extractFromPhoto()
            s.source.isNotBlank() -> extractFromSource()
            else -> _state.update { it.copy(error = "사진을 고르거나 소스 텍스트를 입력하세요.") }
        }
    }

    fun extractSentencesAuto() {
        val s = _state.value
        if (s.running) return
        when {
            s.passagePhotoCount > 0 -> extractSentencesFromPhoto()
            s.source.isNotBlank() -> extractSentencesFromSource()
            else -> _state.update { it.copy(error = "사진을 고르거나 지문 텍스트를 입력하세요.") }
        }
    }

    fun extractSentencesFromSource() {
        val s = _state.value
        if (s.running) return
        if (s.source.isBlank()) { _state.update { it.copy(error = "지문 텍스트를 입력하세요.") }; return }
        runStep("extract sentences from source") {
            val sentences = extractSentences(s.source)
            if (sentences.isEmpty()) error("문장 추출 실패(응답에서 배열을 못 찾음).")
            _state.update { it.copy(sentences = sentences, status = "문장 ${sentences.size}개 추출됨. 다음 ‘지문저장’.") }
        }
    }

    fun extractSentencesFromPhoto() {
        val s = _state.value
        if (s.running) return
        if (s.passagePhotoCount <= 0) { _state.update { it.copy(error = "먼저 지문사진을 고르세요.") }; return }
        runStep("extract sentences from photos") {
            val sentences = extractSentencesFromPhotoInternal()
            if (sentences.isEmpty()) error("사진에서 문장을 못 뽑음(사진이 첨부됐는지 확인).")
            _state.update { it.copy(sentences = sentences, status = "사진에서 문장 ${sentences.size}개 추출됨. 다음 ‘지문저장’.") }
        }
    }

    fun extractFromPhoto() {
        val s = _state.value
        if (s.running) return
        if (s.wordPhotoCount <= 0) { _state.update { it.copy(error = "먼저 단어사진을 고르세요.") }; return }
        runStep("extract words from photos") {
            val words = extractWordsFromPhotoInternal()
            if (words.isEmpty()) error("사진에서 단어를 못 뽑음(사진이 첨부됐는지 확인).")
            _state.update { it.copy(words = words, status = "사진에서 단어 ${words.size}개 추출됨. 다음 ‘만화JSON’.") }
        }
    }

    /** 입력된 묶음만 한 번에: 지문사진이면 지문, 단어사진이면 만화, 둘 다면 한 단원에 둘 다. */
    fun runAllAuto() {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        val hasPassageInput = s.passagePhotoCount > 0 || (s.wordPhotoCount <= 0 && s.source.isNotBlank())
        val hasWordInput = s.wordPhotoCount > 0
        if (!hasPassageInput && !hasWordInput) {
            _state.update { it.copy(error = "지문사진이나 단어사진을 고르세요.") }; return
        }
        runStep("run all auto") {
            var sentences: List<String> = emptyList()
            var passageParams: JsonObject? = null
            if (hasPassageInput) {
                sentences = if (s.passagePhotoCount > 0) extractSentencesFromPhotoInternal() else extractSentences(s.source)
                if (sentences.isEmpty()) error("문장 추출 실패.")
                _state.update { it.copy(sentences = sentences, status = "auto: extracted ${sentences.size} sentences; building passage JSON") }
                passageParams = generatePassageParams(sentences, s)
            }
            var words: List<String> = emptyList()
            var storyParams: JsonObject? = null
            if (hasWordInput) {
                words = extractWordsFromPhotoInternal()
                if (words.isEmpty()) error("단어 추출 실패.")
                _state.update { it.copy(words = words, status = "auto: extracted ${words.size} words; building story JSON") }
                storyParams = generateStoryParams(words, s)
            }
            val unit = saveAuthoredUnit(storyParams, passageParams, words, sentences, s)
            _state.update {
                it.copy(
                    savedUnit = true,
                    unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = if (storyParams != null) "auto JSON saved; requesting grid image" else "auto complete: passage unit saved.",
                )
            }
            if (storyParams != null) {
                val side = gridSide(words.size)
                prepareFreshChat("auto-grid-image")
                val beforeImages = gateway.largeAssistantImageCount()
                if (!gateway.sendOnly(gridPrompt(words, side))) error("그리드 그림 요청 전송 실패(로그인/작성창 확인).")
                val bytes = awaitGridImageBytes(beforeImages + 1)
                writer.writeImage(s.bookId, s.unitId, GRID_FILE, bytes)
                _state.update { it.copy(status = "자동 완료: ${unit.steps.size}개 스텝 + grid.png(${bytes.size}B) 저장됨.") }
            }
            exportAndReport(s)
        }
    }

    fun runPassageAuto() {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        if (s.passagePhotoCount <= 0 && s.source.isBlank()) {
            _state.update { it.copy(error = "사진을 고르거나 지문 텍스트를 입력하세요.") }; return
        }
        runStep("run passage auto") {
            val sentences = if (s.passagePhotoCount > 0) extractSentencesFromPhotoInternal() else extractSentences(s.source)
            if (sentences.isEmpty()) error("문장 추출 실패.")
            _state.update { it.copy(sentences = sentences, status = "auto: extracted ${sentences.size} sentences; building passage JSON") }
            val params = generatePassageParams(sentences, s)
            val unit = savePassageUnit(params, sentences, s)
            _state.update {
                it.copy(savedUnit = true, unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = "지문 자동 완료: passage_read 단원 저장됨.")
            }
            exportAndReport(s)
        }
    }

    fun runLatest10PassageAuto() {
        val initial = _state.value
        if (initial.running) return
        runStep("latest10 auto start") {
            val uris = latestImageUris(LATEST_PHOTO_LIMIT)
            Log.d(TAG, "latest10 selected count=${uris.size} sample=${uris.take(3)}")
            if (uris.isEmpty()) {
                error("latest10 failed: no readable images. Grant photo permission or add photos to the device.")
            }
            passagePhotoUris = uris
            wordPhotoUris = emptyList()
            val autoUnitId = initial.unitId.ifBlank { "latest10_${System.currentTimeMillis() / 1000}" }
            val autoUnitTitle = initial.unitTitle.ifBlank { "Latest 10 photo passage" }
            val working = initial.copy(
                unitId = autoUnitId,
                unitTitle = autoUnitTitle,
                passagePhotoCount = uris.size,
                wordPhotoCount = 0,
                error = null,
                status = "latest10: selected ${uris.size} newest photos",
            )
            _state.value = working

            val sentences = extractSentencesFromPhotoInternal()
            if (sentences.isEmpty()) error("latest10 failed: no sentences extracted from photos")
            _state.update { it.copy(sentences = sentences, status = "latest10: extracted ${sentences.size} sentences; building passage JSON") }
            val current = _state.value
            val params = generatePassageParams(sentences, current)
            val unit = savePassageUnit(params, sentences, current)
            _state.update {
                it.copy(
                    savedUnit = true,
                    unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = "latest10 complete: passage_read unit saved.",
                )
            }
            exportAndReport(current)
        }
    }

    fun buildAndSave() {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        if (s.words.isEmpty()) { _state.update { it.copy(error = "먼저 단어를 추출하세요(소스/사진).") }; return }
        runStep("② 단원 JSON 생성 요청 → 청크 수신 준비… (${s.words.size}개 단어)") {
            val params = generateStoryParams(s.words, s)
            val unit = saveStoryUnit(params, s.words, s)
            _state.update {
                it.copy(savedUnit = true, unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = "저장됨. 이제 ‘③ 그림(그리드)’.")
            }
            exportAndReport(s)
        }
    }

    fun buildPassageAndSave() {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        if (s.sentences.isEmpty()) { _state.update { it.copy(error = "먼저 문장을 추출하세요(사진/텍스트).") }; return }
        runStep("② 지문 JSON 생성 요청 → 청크 수신 준비… (${s.sentences.size}개 문장)") {
            val params = generatePassageParams(s.sentences, s)
            val unit = savePassageUnit(params, s.sentences, s)
            _state.update {
                it.copy(savedUnit = true, unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = "지문 단원 저장됨.")
            }
            exportAndReport(s)
        }
    }

    /** ③ 단어 전체를 담은 한 장의 격자 그리드를 요청(수동으로 grid.png 저장). */
    fun requestGridImage() {
        val s = _state.value
        if (s.running || s.words.isEmpty()) return
        val side = gridSide(s.words.size)
        runStep("③ 그리드 그림 생성 요청 중… (${side}×$side, grid.png)") {
            prepareFreshChat("manual-grid-image")
            if (!gateway.sendOnly(gridPrompt(s.words, side))) error(gateway.lastQueryFailureMessage("그리드 그림 요청"))
            _state.update { it.copy(status = "그리드 그림 요청 완료. 생성되면 ‘그림저장’으로 grid.png 를 받으세요.") }
        }
    }

    /** 생성된 그리드 그림을 앱이 직접 가져와 grid.png 로 저장. */
    fun captureGridImage() {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID가 필요합니다.") }; return }
        runStep("capture grid image") {
            val bytes = decodeImageDataUrl(
                gateway.captureLastImageDataUrl()
                    ?: error("그림을 못 가져옴(생성된 이미지가 없거나 읽기 실패). 그림이 화면에 보이는지 확인."),
            )
            writer.writeImage(s.bookId, s.unitId, GRID_FILE, bytes)
            _state.update { it.copy(status = "grid.png 저장됨(${bytes.size}B).") }
            exportAndReport(s)
        }
    }

    /** ChatGPT 에서 수동 다운로드한 .json 을 가져와 단원으로 저장(가장 견고한 경로). */
    fun importJson(uri: Uri) {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        runStep("import JSON") {
            val text = withContext(Dispatchers.IO) {
                getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
            }
            val jsonText = extractJson(text) ?: text
            val words = parseWordsFromParams(jsonText).ifEmpty { s.words }
            val params = enrichStoryParams(jsonText, words, s)
            val unit = LessonUnit(
                unitId = s.unitId,
                title = s.unitTitle.ifBlank { s.unitId },
                content = LessonContent(),
                steps = listOf(StepDef(id = "s_story", type = "story_comic", params = params)),
            )
            writer.writeUnit(bookId = s.bookId, bookTitle = s.bookTitle, unit = unit)
            _state.update {
                it.copy(savedUnit = true, words = words, unitJsonPreview = json.encodeToString(LessonUnit.serializer(), unit),
                    status = "가져온 JSON 저장됨. 이제 그림(grid.png)도 가져오세요.")
            }
            exportAndReport(s)
        }
    }

    /** 수동 다운로드한 그리드 이미지를 grid.png 로 저장. */
    fun importGridImage(uri: Uri) {
        val s = _state.value
        if (s.running) return
        if (s.unitId.isBlank()) { _state.update { it.copy(error = "단원 ID를 입력하세요.") }; return }
        runStep("import grid image") {
            val bytes = withContext(Dispatchers.IO) {
                getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            }
            if (bytes.isEmpty()) error("이미지가 비었습니다.")
            writer.writeImage(s.bookId, s.unitId, GRID_FILE, bytes)
            _state.update { it.copy(status = "grid.png 가져옴(${bytes.size}B).") }
            exportAndReport(s)
        }
    }

    /** 현재 책 폴더를 Downloads 로 다시 내보낸다(수동 버튼). */
    fun exportToDownloads() {
        val s = _state.value
        if (s.running) return
        runStep("export to Downloads") { exportAndReport(s) }
    }

    private suspend fun exportAndReport(s: State) {
        val result = withContext(Dispatchers.IO) { exporter.exportBook(s.bookId) }
        _state.update {
            it.copy(
                exportPath = result.path,
                status = "${it.status}\n📁 ${result.message} (Downloads/${result.path})",
            )
        }
    }

    private fun parseWordsFromParams(jsonText: String): List<String> = runCatching {
        json.parseToJsonElement(jsonText).jsonObject["words"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }?.filter { it.isNotBlank() } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun runStep(startStatus: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            Log.d(TAG, "runStep start status=$startStatus")
            _state.update { it.copy(running = true, error = null, status = startStatus) }
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "runStep error status=$startStatus message=${e.message}", e)
                _state.update { it.copy(error = e.message ?: "오류") }
            } finally {
                Log.d(TAG, "runStep finish status=$startStatus")
                _state.update { it.copy(running = false) }
            }
        }
    }

    // ----------------------------------------------------------- GPT 단계

    private suspend fun extractWords(source: String): List<String> {
        prepareFreshChat("source-word-extract")
        val prompt = buildString {
            append("아래 글에서 초등학생이 배울 핵심 영어 단어를 8~14개 골라 ")
            append("JSON 배열로만 답해줘. 설명·코드펜스 없이 [\"word\", ...] 형식만.\n\n글:\n")
            append(source)
        }
        val resp = gateway.query(prompt) ?: return emptyList()
        return parseWordArray(resp)
    }

    private suspend fun extractSentences(source: String): List<String> {
        prepareFreshChat("source-sentence-extract")
        val prompt = buildString {
            append("아래 지문에서 아이가 읽을 영어 문장만 순서대로 추출해 ")
            append("JSON 배열로만 답해줘. 설명·코드펜스 없이 [\"sentence\", ...] 형식만.\n")
            append("원문 영어 문장을 가능한 한 고치지 말고, 문제 지시문/한국어 설명/번호/빈칸은 제외해줘.\n\n")
            append(source)
        }
        val resp = gateway.query(prompt) ?: return emptyList()
        return parseSentenceArray(resp)
    }

    private suspend fun extractWordsFromPhotoInternal(): List<String> {
        val batches = wordPhotoUris.chunked(PHOTO_BATCH_SIZE)
        val words = linkedSetOf<String>()
        batches.forEachIndexed { index, batch ->
            prepareFreshChat("word-photo-batch-${index + 1}")
            gateway.armPhotos(batch)
            Log.d(TAG, "word batch ${index + 1}/${batches.size} attach start count=${batch.size}")
            val attach = gateway.attachImages()
            Log.d(TAG, "word batch ${index + 1}/${batches.size} attach result=$attach")
            ensurePhotoAttachSucceeded(attach)
            val start = index * PHOTO_BATCH_SIZE + 1
            val end = start + batch.size - 1
            _state.update { it.copy(status = "word photos ${index + 1}/${batches.size} attached ($attach); analyzing pages $start-$end") }
            val settleMs = uploadDelayMs(batch.size)
            Log.d(TAG, "word batch ${index + 1}/${batches.size} upload settle ${settleMs}ms")
            delay(settleMs)
            Log.d(TAG, "word batch ${index + 1}/${batches.size} query start pages=$start~$end")
            val resp = gateway.query(photoWordBatchPrompt(start, end, batch.size))
                ?: error(gateway.lastQueryFailureMessage("${start}~${end}쪽 단어 분석"))
            Log.d(TAG, "word batch ${index + 1}/${batches.size} query response len=${resp.length}")
            words += parseWordArray(resp)
        }
        return words.toList()
    }

    private suspend fun extractSentencesFromPhotoInternal(): List<String> {
        val batches = passagePhotoUris.chunked(PHOTO_BATCH_SIZE)
        val pages = mutableListOf<PageSentences>()
        batches.forEachIndexed { index, batch ->
            prepareFreshChat("passage-photo-batch-${index + 1}")
            gateway.armPhotos(batch)
            Log.d(TAG, "passage batch ${index + 1}/${batches.size} attach start count=${batch.size}")
            val attach = gateway.attachImages()
            Log.d(TAG, "passage batch ${index + 1}/${batches.size} attach result=$attach")
            ensurePhotoAttachSucceeded(attach)
            val start = index * PHOTO_BATCH_SIZE + 1
            val end = start + batch.size - 1
            _state.update { it.copy(status = "passage photos ${index + 1}/${batches.size} attached ($attach); extracting pages $start-$end") }
            val settleMs = uploadDelayMs(batch.size)
            Log.d(TAG, "passage batch ${index + 1}/${batches.size} upload settle ${settleMs}ms")
            delay(settleMs)
            Log.d(TAG, "passage batch ${index + 1}/${batches.size} query start pages=$start~$end")
            val resp = gateway.query(photoSentenceBatchPrompt(start, end, batch.size))
                ?: error(gateway.lastQueryFailureMessage("${start}~${end}쪽 문장 추출"))
            Log.d(TAG, "passage batch ${index + 1}/${batches.size} query response len=${resp.length}")
            pages += parsePageSentenceGroups(resp, start, batch.size)
        }
        if (pages.isEmpty()) return emptyList()
        _state.update { it.copy(status = "①b 페이지 순서 정리 요청 중… (${pages.size}쪽)") }
        return reorderSentencesWithGpt(pages)
            .ifEmpty { pages.sortedBy { it.pageNumber }.flatMap { it.sentences }.distinct() }
    }

    private fun parseWordArray(resp: String): List<String> {
        val arr = extractJson(resp) ?: return emptyList()
        return runCatching {
            json.parseToJsonElement(arr).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
        }.getOrDefault(emptyList()).filter { it.isNotBlank() }.distinct()
    }

    private fun parseSentenceArray(resp: String): List<String> {
        val arr = extractJson(resp) ?: return emptyList()
        return runCatching {
            json.parseToJsonElement(arr).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
        }.getOrDefault(emptyList())
            .map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotBlank() }.distinct()
    }

    private fun parsePageSentenceGroups(resp: String, startPage: Int, expectedCount: Int): List<PageSentences> {
        val jsonText = extractJson(resp) ?: return emptyList()
        return runCatching {
            val root = json.parseToJsonElement(jsonText)
            val pageElements = when (root) {
                is JsonObject -> root["pages"]?.jsonArray ?: JsonArray(emptyList())
                is JsonArray -> root
                else -> JsonArray(emptyList())
            }
            pageElements.mapIndexedNotNull { index, element ->
                val obj = element.jsonObject
                val pageNumber = obj["pageNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: obj["page"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    ?: (startPage + index)
                val sentences = obj["sentences"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    ?.map { it.replace(Regex("\\s+"), " ").trim() }
                    ?.filter { it.isNotBlank() }.orEmpty()
                PageSentences(pageNumber, sentences)
            }
        }.getOrDefault(emptyList())
            .ifEmpty {
                val flat = parseSentenceArray(resp)
                if (flat.isEmpty()) emptyList() else listOf(PageSentences(startPage, flat))
            }
            .filter { it.pageNumber in startPage until startPage + expectedCount || it.sentences.isNotEmpty() }
    }

    private suspend fun reorderSentencesWithGpt(pages: List<PageSentences>): List<String> {
        prepareFreshChat("page-order")
        val resp = gateway.query(pageOrderPrompt(pages)).orEmpty()
        return parseSentenceArray(resp)
    }

    private suspend fun generateStoryParams(words: List<String>, s: State): JsonObject {
        prepareFreshChat("story-json")
        val before = gateway.assistantMarker()
        if (!gateway.sendOnly(storyPrompt(words))) throw IllegalStateException("JSON 요청 전송 실패(로그인/작성창 확인).")
        val jsonText = awaitStoryJsonChunk(before)
        return enrichStoryParams(jsonText, words, s)
    }

    private suspend fun generatePassageParams(sentences: List<String>, s: State): JsonObject {
        prepareFreshChat("passage-json")
        val before = gateway.assistantMarker()
        if (!gateway.sendOnly(passagePrompt(sentences, s))) throw IllegalStateException("지문 JSON 요청 전송 실패(로그인/작성창 확인).")
        val jsonText = runCatching { awaitPassageJsonChunk(before, 24) }.getOrElse { firstError ->
            Log.w(TAG, "passage json first attempt failed; retrying JSON-only request", firstError)
            val retryBefore = gateway.assistantMarker()
            if (!gateway.sendOnly(passageRetryPrompt(sentences, s))) throw firstError
            runCatching { awaitPassageJsonChunk(retryBefore, 18) }.getOrElse { retryError ->
                Log.w(TAG, "passage json retry failed; using local fallback params", retryError)
                return fallbackPassageParams(sentences, s)
            }
        }
        return runCatching { json.parseToJsonElement(jsonText).jsonObject }
            .getOrElse { throw IllegalStateException("지문 JSON 파싱 실패: ${it.message}") }
    }

    private fun saveStoryUnit(params: JsonObject, words: List<String>, s: State): LessonUnit {
        val unit = LessonUnit(
            unitId = s.unitId, title = s.unitTitle.ifBlank { s.unitId },
            content = LessonContent(),
            steps = listOf(StepDef(id = "s_story", type = "story_comic", params = params)),
        )
        writer.writeUnit(bookId = s.bookId, bookTitle = s.bookTitle, unit = unit)
        _state.update { it.copy(words = words) }
        return unit
    }

    private fun savePassageUnit(params: JsonObject, sentences: List<String>, s: State): LessonUnit {
        val unit = LessonUnit(
            unitId = s.unitId,
            title = s.unitTitle.ifBlank { params["title"]?.jsonPrimitive?.contentOrNull ?: s.unitId },
            content = LessonContent(),
            steps = listOf(StepDef(id = "s_passage", type = "passage_read", params = params)),
        )
        writer.writeUnit(bookId = s.bookId, bookTitle = s.bookTitle, unit = unit)
        _state.update { it.copy(sentences = sentences) }
        return unit
    }

    private fun saveAuthoredUnit(
        storyParams: JsonObject?, passageParams: JsonObject?,
        words: List<String>, sentences: List<String>, s: State,
    ): LessonUnit {
        val steps = buildList {
            if (storyParams != null) add(StepDef(id = "s_story", type = "story_comic", params = storyParams))
            if (passageParams != null) add(StepDef(id = "s_passage", type = "passage_read", params = passageParams))
        }
        if (steps.isEmpty()) throw IllegalStateException("저장할 스텝이 없습니다.")
        val inferredTitle = passageParams?.get("title")?.jsonPrimitive?.contentOrNull
            ?: storyParams?.get("title")?.jsonPrimitive?.contentOrNull ?: s.unitId
        val unit = LessonUnit(
            unitId = s.unitId, title = s.unitTitle.ifBlank { inferredTitle },
            content = LessonContent(), steps = steps,
        )
        writer.writeUnit(bookId = s.bookId, bookTitle = s.bookTitle, unit = unit)
        _state.update { it.copy(words = words, sentences = sentences) }
        return unit
    }

    private suspend fun awaitGridImageBytes(minImageCount: Int): ByteArray {
        for (i in 1..60) {
            delay(if (i == 1) 6000 else 3000)
            _state.update { it.copy(status = "자동 ③ 그리드 그림 확인 중… $i/60") }
            val dataUrl = gateway.captureLastImageDataUrl(minImageCount) ?: continue
            return decodeImageDataUrl(dataUrl)
        }
        throw IllegalStateException("그리드 그림을 자동으로 못 가져옴. 화면에 그림이 보이면 ‘그림저장’으로 다시 시도하세요.")
    }

    private fun decodeImageDataUrl(dataUrl: String): ByteArray {
        val comma = dataUrl.indexOf(',')
        val b64 = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
        val bytes = runCatching { Base64.decode(b64, Base64.NO_WRAP) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) throw IllegalStateException("이미지 데이터가 비었습니다.")
        return bytes
    }

    private suspend fun awaitStoryJsonChunk(before: AuthoringWebGateway.AssistantMarker): String {
        val requiredCount = before.count + 1
        for (i in 1..45) {
            delay(if (i == 1) 2500 else 1800)
            _state.update { it.copy(status = "② JSON 청크 확인 중… $i/45") }
            val captured = gateway.captureLastAssistantJsonChunked(requiredCount, before) ?: continue
            val jsonText = extractJson(captured) ?: captured.trim()
            if (looksLikeStoryParams(jsonText)) return jsonText
            Log.d(TAG, "story json candidate rejected len=${jsonText.length} head=${jsonText.take(180)}")
        }
        throw IllegalStateException("JSON 청크를 못 받음(응답 생성이 끝났는지, 화면에 JSON이 보이는지 확인).")
    }

    private suspend fun awaitPassageJsonChunk(before: AuthoringWebGateway.AssistantMarker, attempts: Int = 45): String {
        val requiredCount = before.count + 1
        for (i in 1..attempts) {
            delay(if (i == 1) 2500 else 1800)
            _state.update { it.copy(status = "② 지문 JSON 청크 확인 중… $i/$attempts") }
            val captured = gateway.captureLastAssistantJsonChunked(requiredCount, before) ?: continue
            val jsonText = extractJson(captured) ?: captured.trim()
            if (looksLikePassageParams(jsonText)) return jsonText
            Log.d(TAG, "passage json candidate rejected len=${jsonText.length} head=${jsonText.take(180)}")
        }
        throw IllegalStateException("지문 JSON 청크를 못 받음(응답 생성이 끝났는지, 화면에 JSON이 보이는지 확인).")
    }

    private fun looksLikeStoryParams(jsonText: String): Boolean = runCatching {
        val obj = json.parseToJsonElement(jsonText).jsonObject
        obj["panels"]?.jsonArray?.isNotEmpty() == true && obj["words"]?.jsonArray?.isNotEmpty() == true
    }.getOrDefault(false)

    private fun looksLikePassageParams(jsonText: String): Boolean = runCatching {
        val obj = json.parseToJsonElement(jsonText).jsonObject
        obj["paragraphs"]?.jsonArray?.isNotEmpty() == true || obj["sentences"]?.jsonArray?.isNotEmpty() == true
    }.getOrDefault(false)

    private fun fallbackPassageParams(sentences: List<String>, s: State): JsonObject {
        val sentenceObjects = sentences.mapIndexed { index, sentence ->
            val sentenceId = "s${index + 1}"
            buildJsonObject {
                put("id", JsonPrimitive(sentenceId))
                put("text", JsonPrimitive(sentence))
                put("chunks", JsonArray(chunkSentence(sentence, sentenceId)))
            }
        }
        val paragraphs = sentenceObjects.chunked(((sentenceObjects.size + 1) / 2).coerceAtLeast(1))
            .mapIndexed { index, group ->
                buildJsonObject {
                    put("id", JsonPrimitive("p${index + 1}"))
                    put("title", JsonPrimitive(if (index == 0) "Ant Cities" else "Ant Workers"))
                    put("overlookQuestion", JsonPrimitive("What do these sentences help us understand?"))
                    put("overlookHintKo", JsonPrimitive("문장들을 청크로 나누어 주어, 행동, 장소, 이유를 찾아보세요."))
                    put("sentences", JsonArray(group))
                }
            }
        return buildJsonObject {
            put("title", JsonPrimitive(s.unitTitle.ifBlank { "Latest 10 Photo Passage" }))
            put("trackLabel", JsonPrimitive("Shared Read"))
            put("curiosityQuestion", JsonPrimitive("How do ants build and protect their cities?"))
            put("coverVisual", JsonPrimitive("🐜"))
            put("defaultChunkSetId", JsonPrimitive("short"))
            put(
                "processSteps",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", JsonPrimitive("notice"))
                            put("label", JsonPrimitive("Notice"))
                            put("caption", JsonPrimitive("Look for who does what."))
                            put("visual", JsonPrimitive("👀"))
                        },
                        buildJsonObject {
                            put("id", JsonPrimitive("chunk"))
                            put("label", JsonPrimitive("Chunk"))
                            put("caption", JsonPrimitive("Read each sentence in small parts."))
                            put("visual", JsonPrimitive("🧩"))
                        },
                    ),
                ),
            )
            put("exploreItems", JsonArray(emptyList()))
            put("paragraphs", JsonArray(paragraphs))
        }
    }

    private fun chunkSentence(sentence: String, sentenceId: String): List<JsonObject> {
        val wordMatches = Regex("\\S+").findAll(sentence).toList()
        if (wordMatches.isEmpty()) {
            return listOf(chunkObject(sentenceId, 1, sentence, 0, sentence.length, "object"))
        }
        val targetChunks = wordMatches.size.coerceIn(2, 5)
        val wordsPerChunk = ((wordMatches.size + targetChunks - 1) / targetChunks).coerceAtLeast(1)
        return wordMatches.chunked(wordsPerChunk).mapIndexed { index, group ->
            val start = group.first().range.first
            val end = group.last().range.last + 1
            val role = when (index) {
                0 -> "subject"
                1 -> "action"
                2 -> "object"
                3 -> "place"
                else -> "linker"
            }
            chunkObject(sentenceId, index + 1, sentence.substring(start, end), start, end, role)
        }
    }

    private fun chunkObject(
        sentenceId: String,
        index: Int,
        text: String,
        start: Int,
        end: Int,
        role: String,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive("${sentenceId}_c$index"))
        put("text", JsonPrimitive(text))
        put("startChar", JsonPrimitive(start))
        put("endChar", JsonPrimitive(end))
        put("role", JsonPrimitive(role))
        put("decodeHint", JsonPrimitive("이 부분이 문장에서 어떤 역할을 하는지 확인해요."))
        put("meaningKo", JsonPrimitive(text))
        put("exploreIds", JsonArray(emptyList()))
    }

    /** GPT params JSON 에 그리드 셀/이미지 경로를 채운다. */
    private fun enrichStoryParams(jsonText: String, words: List<String>, s: State): JsonObject {
        val raw = runCatching { json.parseToJsonElement(jsonText).jsonObject }
            .getOrElse { throw IllegalStateException("JSON 파싱 실패: ${it.message}") }
        val side = gridSide(words.size)
        val gridPath = writer.imageAssetPath(s.bookId, s.unitId, GRID_FILE)
        val cellOf = words.mapIndexed { i, w -> w.lowercase().trim() to i }.toMap()
        val popups = raw["wordPopups"]?.jsonObject
        val newPopups = buildJsonObject {
            popups?.forEach { (w, v) ->
                val o = v.jsonObject
                val cell = cellOf[w.lowercase().trim()] ?: -1
                put(w, buildJsonObject {
                    o.forEach { (k, vv) -> if (k !in gridKeys) put(k, vv) }
                    put("imageAsset", JsonPrimitive(gridPath))
                    put("cell", JsonPrimitive(cell))
                    put("gridCols", JsonPrimitive(side))
                    put("gridRows", JsonPrimitive(side))
                })
            }
        }
        return buildJsonObject {
            raw.forEach { (k, v) -> if (k != "wordPopups") put(k, v) }
            put("wordPopups", newPopups)
        }
    }

    private fun storyPrompt(words: List<String>): String = buildString {
        append("다음 영어 단어들을 한 이야기로 엮은 '전체만화' 한 단원의 params JSON 객체만 만들어줘")
        append("(코드펜스·설명 없이 JSON 객체로만 시작해서 끝나게).\n")
        append("단어: ${words.joinToString(", ")}\n\n")
        append("스키마:\n")
        append("{\n")
        append("  \"title\": 영어 제목,\n")
        append("  \"meaning\": 한국어 한 줄 설명,\n")
        append("  \"words\": [위 단어들],\n")
        append("  \"wordExplanations\": { 소문자단어: 아이용 쉬운 영어 설명 1문장 },\n")
        append("  \"wordPopups\": { 소문자단어: { \"definitionEn\": 쉬운 영어 정의, \"imageAlt\": 그 단어를 나타낼 그림 묘사 1문장 } },\n")
        append("  \"panels\": [ { \"bg\": $BG_LIST 중 하나, \"caption\": 그 컷 영어 문장(오늘의 단어 포함), ")
        append("\"climax\": true/false, \"sprites\": [ { \"char\": 이모지, \"x\":0~100, \"y\":0~100, \"scale\":0.5~1.6, \"anim\": $ANIM_LIST 중 하나 } ], ")
        append("\"bubble\": { \"anchor\":0, \"text\": 말풍선 영어 }, \"zoom\": { \"type\": \"pushin|pan|kenburns|static\", \"scale\":1.2~1.4, \"originX\":50, \"originY\":55 } } ],\n")
        append("}\n")
        append("규칙: 4~8컷, 모든 단어가 캡션들에 자연스럽게 등장. imageAsset은 비워둬(우리가 채움). JSON만 출력.")
    }

    private fun passagePrompt(sentences: List<String>, s: State): String = buildString {
        append("Return ONLY one valid JSON object. No markdown. No code fence. No explanation. Do not mention Python or files.\n")
        append("Create params for an Android lesson step of type passage_read.\n")
        append("Goal: help a child decode English sentences by chunks, not memorize a passage.\n")
        append("Title hint: ${s.unitTitle.ifBlank { s.unitId }}\n\n")
        append("Source sentences. Keep each sentence text exactly as written:\n")
        sentences.forEachIndexed { i, sentence -> append("${i + 1}. $sentence\n") }
        append("\nRequired JSON shape:\n")
        append("{\n")
        append("  \"title\": \"English title\",\n")
        append("  \"trackLabel\": \"Shared Read\",\n")
        append("  \"curiosityQuestion\": \"one child-friendly question\",\n")
        append("  \"coverVisual\": \"one emoji\",\n")
        append("  \"defaultChunkSetId\": \"short\",\n")
        append("  \"processSteps\": [ { \"id\": \"short_id\", \"label\": \"English label\", \"caption\": \"short caption\", \"visual\": \"emoji\" } ],\n")
        append("  \"exploreItems\": [ { \"id\": \"short_id\", \"label\": \"thing to explore\", \"sentenceIds\": [\"s1\"], \"searchContext\": \"English context\", \"parentPrompt\": \"parent discussion question\", \"visual\": \"emoji\" } ],\n")
        append("  \"paragraphs\": [ { \"id\": \"p1\", \"title\": \"paragraph title\", \"overlookQuestion\": \"question\", \"overlookHintKo\": \"Korean hint\", \"sentences\": [ sentence objects ] } ]\n")
        append("}\n\n")
        append("Sentence object rules:\n")
        append("- Use ids s1, s2, s3 in source order.\n")
        append("- text must be exactly the source sentence.\n")
        append("- chunks: 2 to 5 per sentence. Each chunk object must have id,text,startChar,endChar,role,decodeHint,meaningKo,exploreIds.\n")
        append("- startChar/endChar are zero-based and end-exclusive, so Kotlin substring(startChar, endChar) equals chunk text exactly.\n")
        append("- role is one of subject, action, object, time, place, linker.\n")
        append("- decodeHint and meaningKo must be Korean.\n")
        append("- Put sentences into 2 or 3 paragraphs if there are many sentences.\n")
        append("Output begins with { and ends with }. JSON object only.")
    }

    private fun passageRetryPrompt(sentences: List<String>, s: State): String = buildString {
        append("Your previous answer was not usable. Ignore it.\n")
        append("Now output ONLY the passage_read params JSON object. The first character must be { and the last character must be }.\n")
        append("No markdown, no commentary, no Python, no file instructions.\n\n")
        append(passagePrompt(sentences, s))
    }

    private fun photoSentenceBatchPrompt(startPage: Int, endPage: Int, count: Int): String = buildString {
        append("첨부된 이미지 ${count}장은 영어책 지문 사진이며, 사용자가 선택한 순서대로 전체 책의 ")
        append("${startPage}쪽부터 ${endPage}쪽까지야.\n")
        append("각 이미지에서 아이가 읽을 영어 지문 문장만 추출해줘. 문제 지시문, 한국어 설명, 번호, 선택지, 빈칸, 낙서는 제외해.\n")
        append("문장은 가능한 한 원문 그대로 유지하고, 줄바꿈 때문에 끊긴 문장은 자연스럽게 한 문장으로 합쳐.\n")
        append("반드시 첨부 이미지 수($count)와 같은 수의 pages 항목을 만들어. 문장이 없는 페이지는 sentences: [] 로 둬.\n")
        append("설명·코드펜스 없이 아래 JSON 객체만 출력:\n")
        append("{\"pages\":[")
        append("{\"pageNumber\":$startPage,\"sentences\":[\"...\"]}")
        if (count > 1) append(",{\"pageNumber\":${startPage + 1},\"sentences\":[\"...\"]}")
        append("]}")
    }

    private fun photoWordBatchPrompt(startPage: Int, endPage: Int, count: Int): String = buildString {
        append("첨부된 이미지 ${count}장은 영어 단어/표현 사진이며, 선택 순서상 ${startPage}~${endPage}쪽이야.\n")
        append("초등학생이 배울 핵심 영어 단어와 표현을 8~20개 골라 JSON 배열로만 답해줘. ")
        append("중복은 제거하고, 책에 나온 원형 표현을 우선해. 설명·코드펜스 없이 [\"word\", ...] 형식만.")
    }

    private fun pageOrderPrompt(pages: List<PageSentences>): String = buildString {
        append("아래는 여러 번 나눠 추출한 페이지별 영어 문장 JSON이야.\n")
        append("pageNumber는 사용자가 사진을 선택한 순서지만, 페이지끼리 순서가 엉켰을 수도 있어. ")
        append("pageNumber와 이야기/지문 흐름을 함께 보고 최종 읽기 순서의 영어 문장 배열 하나로 정리해줘.\n")
        append("규칙: 원문 문장 자체는 고치지 말 것, 중복 문장은 제거, 지시문/문제/선택지는 제외, 설명·코드펜스 없이 JSON 배열만 출력.\n\n")
        append(pageGroupsJson(pages))
    }

    private fun pageGroupsJson(pages: List<PageSentences>): String =
        JsonArray(
            pages.sortedBy { it.pageNumber }.map { page ->
                buildJsonObject {
                    put("pageNumber", JsonPrimitive(page.pageNumber))
                    put("sentences", JsonArray(page.sentences.map { JsonPrimitive(it) }))
                }
            },
        ).toString()

    private fun gridPrompt(words: List<String>, side: Int): String = buildString {
        append("Create ONE single image: a ${side}×$side grid (thin white gridlines, clean white background). ")
        append("Fill the cells LEFT-TO-RIGHT, TOP-TO-BOTTOM, one cell per English word IN THIS EXACT ORDER:\n")
        words.forEachIndexed { i, w -> append("${i + 1}. $w\n") }
        append("Leave any remaining cells empty (plain white). ")
        append("Each cell is a small, colorful flat illustration for a child that clearly shows the word's meaning, ")
        append("with little story details/props around it that hint at how the word is used. ")
        append("Do NOT put any letters or text inside the image. Same art style across all cells. ")
        append("After it's generated I'll save it as grid.png.")
    }

    private fun gridSide(n: Int): Int {
        var side = 4
        while (side * side < n) side++
        return side
    }

    private fun uploadDelayMs(count: Int): Long =
        (2500L + count.coerceAtLeast(1) * 1200L).coerceAtMost(9000L)

    /**
     * webviewtest 처럼 **한 대화를 계속 이어 쓴다** — 웹뷰를 파괴/재생성하거나 새 채팅으로
     * 초기화하지 않는다(요구사항). 늘어나는 DOM 은 게이트웨이가 최신 turn 만 읽어 처리한다.
     * 여기서는 웹뷰 인스턴스가 살아 있는지만 보장한다.
     */
    private fun prepareFreshChat(reason: String) {
        gateway.provideView()
    }

    private fun ensurePhotoAttachSucceeded(result: String) {
        if (result.startsWith("ok ")) return
        error("사진 첨부 실패($result). 다시 시도하세요.")
    }

    private suspend fun latestImageUris(limit: Int): List<Uri> = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "latest10 permission missing permission=$permission")
            return@withContext emptyList()
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DISPLAY_NAME,
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
        val result = mutableListOf<Uri>()
        app.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder,
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            while (cursor.moveToNext() && result.size < limit) {
                val id = cursor.getLong(idColumn)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                Log.d(TAG, "latest10 candidate index=${result.size} name=${cursor.getString(nameColumn)} uri=$uri")
                result += uri
            }
        }
        result
    }

    // ----------------------------------------------------------- helpers

    private fun extractJson(text: String): String? {
        val t = text.replace("```json", "```").let {
            val fenced = Regex("```(.*?)```", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1)
            (fenced ?: it).trim()
        }
        val startObj = t.indexOf('{')
        val startArr = t.indexOf('[')
        val start = listOf(startObj, startArr).filter { it >= 0 }.minOrNull() ?: return null
        val open = t[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        for (i in start until t.length) {
            when (t[i]) {
                open -> depth++
                close -> { depth--; if (depth == 0) return t.substring(start, i + 1) }
            }
        }
        return null
    }

    private fun slugId(v: String): String =
        v.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    private fun mergePhotoUris(current: List<Uri>, added: List<Uri>): List<Uri> =
        (current + added).distinctBy { it.toString() }

    private companion object {
        const val TAG = "SeoinAuthoring"
        const val BG_LIST = "(snow/sky/forest/desert/lava/ocean/night/room/sunset/plain)"
        const val ANIM_LIST = "(none/bounce/shiver/float/dash/roll/jump/sway/spin)"
        const val GRID_FILE = "grid.png"
        const val LATEST_PHOTO_LIMIT = 10
        const val PHOTO_BATCH_SIZE = 5   // webviewtest 기준: 사진 5장씩 한 번에 첨부.
        val gridKeys = setOf("imageAsset", "cell", "gridCols", "gridRows")
    }
}
