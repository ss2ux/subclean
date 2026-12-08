package com.ss2ux.subclean

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.Charset

/** Compose LocalContext 는 Activity 가 아니라 ContextThemeWrapper 인 경우가 많다 */
private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** 미리보기 한 줄: 다듬기 대상 줄의 전/후 */
class PreviewRow(
    val index: Int,
    val before: String,
    val after: String,
    val excluded: Boolean = false,
    val startMs: Long? = null,
    val cueNumber: Int? = null   // 자막(Cue) 번호. SRT/VTT 만 있고 LRC·TXT 는 null
) {
    /** 실제로 바뀌는 줄인가 (사용자가 제외한 줄은 바뀌지 않는 것으로 친다) */
    val changed: Boolean get() = !excluded && before != after
}

/** 폴더에서 찾은 자막(+짝 오디오) 한 항목 */
data class QueueItem(
    val name: String,
    val subUri: Uri,
    val audioUri: Uri?,
    val audioName: String? = null
)

class Preview(
    val newBodies: List<String>,   // 모든 줄의 새 본문 (편집 대상이 아닌 줄은 원래 그대로)
    val rows: List<PreviewRow>,    // 편집 대상 줄만
    val changedCount: Int,
    val excludedCount: Int,        // 사용자가 눌러서 "바꾸지 않기"로 뺀 줄 수
    val problems: List<String>,
    val totalChars: Int = 0,       // 저장·복사되는 결과 전체 글자 수 (타임스탬프·줄바꿈 포함, 제외한 줄 반영)
    val dialogueChars: Int = 0     // 대사 본문만 이어 붙인 글자 수 (줄 사이 줄바꿈 포함, 제외한 줄 반영)
)

/** 앱에 들어 있는 말투 팩의 버전. speech_pack.tsv 를 고쳐서 새로 넣어야 할 때 숫자를 올린다 */
const val SPEECH_PACK_VERSION = 3   // 2: 높임 '너 -> 당신' 규칙 추가, 3: 독백(...)에는 높임 안 붙임 + 반말 '당신 -> 너'

/** 원본 백업을 못 해서 덮어쓰기를 멈출 때 */
private class BackupFailed(message: String) : Exception(message)

/** 규칙 탭의 기본 칩 이름. 사용자 탭은 이 이름과 같게 만들 수 없다 */
val BUILTIN_TAB_NAMES = setOf("전체", "공통", "높임1", "높임2", "반말", "정규식만", "다듬기")

/** 저장해 둔 탭 목록 + 규칙에 붙어 있는 탭 이름(가져오기 등으로 생긴 것)을 순서대로 합친다 */
private fun mergeRuleTabs(saved: List<String>, rules: List<Rule>): List<String> =
    (saved + rules.map { it.tab }.filter { it.isNotEmpty() }).distinct()

class AppViewModel(private val app: Application) : AndroidViewModel(app) {
    private val ruleStore = RuleStore(app)
    private val settingsStore = SettingsStore(app)

    private val loadedRules = ruleStore.load()
    private val dedupedRules = RuleStore.dedupe(loadedRules)
    var rules by mutableStateOf(dedupedRules)
        private set
    var settings by mutableStateOf(settingsStore.load())
        private set

    // 규칙 탭에서 사용자가 만든 탭 이름들 (보기·분류 전용)
    var ruleTabs by mutableStateOf(mergeRuleTabs(settingsStore.ruleTabs, dedupedRules))
        private set

    // 규칙 탭 정렬: 0 최신순, 1 오래된순, 2 찾을 말 가나다순 (보기 전용)
    var ruleSort by mutableStateOf(settingsStore.ruleSort)
        private set

    // 덮어쓰기 직전 원본을 같은 폴더의 '원본 자막' 폴더에 한 번 백업
    var backupOriginal by mutableStateOf(settingsStore.backupOriginal)
        private set

    fun updateBackupOriginal(v: Boolean) {
        backupOriginal = v
        settingsStore.backupOriginal = v
    }

    // 열린 파일
    var fileName by mutableStateOf<String?>(null)
        private set
    var fileUri by mutableStateOf<Uri?>(null)
        private set
    /** 마지막으로 연 파일 (앱 재시작 후에도 유지). 파일 선택기 시작 위치·안내용 */
    var lastOpenUri by mutableStateOf(settingsStore.lastOpenUri?.let { runCatching { Uri.parse(it) }.getOrNull() })
        private set
    var lastOpenName by mutableStateOf(settingsStore.lastOpenName)
        private set
    var forcedCharset by mutableStateOf<Charset?>(null)   // null = 자동 감지
        private set
    var decoded by mutableStateOf<Decoded?>(null)
        private set
    var doc by mutableStateOf<Doc?>(null)
        private set
    var preview by mutableStateOf<Preview?>(null)
        private set

    // '결과 전체 보기' 창에 넣을 텍스트. null 이면 창이 닫혀 있음
    var resultText by mutableStateOf<String?>(null)
        private set

    // UI 가 클립보드에 넣을 텍스트. 넣으면 Compose 쪽에서 복사 후 clearClipboard() 호출
    var pendingClipboard by mutableStateOf<String?>(null)
        private set

    // 저장·재파싱 후에도 아직 바뀌는 줄이 있을 때 true → UI 가 '다시 적용' 확인창을 띄움
    var offerAnotherPass by mutableStateOf(false)
        private set

    // 사용자가 "이 줄은 바꾸지 않기"로 뺀 줄 번호들 (파일을 새로 열거나 다시 읽으면 비워진다)
    var excluded by mutableStateOf<Set<Int>>(emptySet())
        private set

    // ---- 폴더 큐 + 미니플레이어 ----
    /** 폴더 열기로 모은 자막 목록 (이름 순). 비어 있으면 단일 파일 모드 */
    var queue by mutableStateOf<List<QueueItem>>(emptyList())
        private set
    var queueIndex by mutableIntStateOf(-1)
        private set
    var folderName by mutableStateOf<String?>(null)
        private set
    var folderUri by mutableStateOf<Uri?>(null)
        private set
    /** 현재 자막에 짝이 되는 오디오 파일 이름 (없으면 null) */
    var currentAudioName by mutableStateOf<String?>(null)
        private set
    /** mp3 메타데이터의 트랙 제목 (없으면 null). 표시용 */
    var currentTrackTitle by mutableStateOf<String?>(null)
        private set
    val audioPlayer = AudioPlayer(app)

    // 분할 탭 (5천자 넘는 텍스트를 DeepL 에 나눠 넣기). 탭을 옮겨도 남도록 여기에 둔다
    var splitText by mutableStateOf("")
        private set
    var splitLimit by mutableIntStateOf(settingsStore.splitLimit)
        private set
    var splitChunks by mutableStateOf<List<String>>(emptyList())
        private set
    var splitCopied by mutableStateOf<Set<Int>>(emptySet())
        private set
    // true 면 마지막 조각부터 조각 1까지 거꾸로 복사한다 (클립보드 기록은 나중에 복사한 게 위에 보여서)
    var splitReverse by mutableStateOf(settingsStore.splitReverse)
        private set
    private var splitJob: Job? = null
    // 분할 입력칸의 글이 '다듬기 탭에서 복사할 때 자동으로 들어온 것'이면 true.
    // 사용자가 직접 고치거나 지우거나 파일·자막을 가져오면 false 가 되어, 파일이 바뀌어도 지우지 않는다
    private var splitAutoInserted = false

    // ---- 규칙 충돌 점검 ----
    // null = 아직 점검 안 함. 규칙·제외 단어를 바꾸면 checkStale 이 true 가 되어 '다시 점검' 안내를 띄운다
    var ruleFindings by mutableStateOf<List<Finding>?>(null)
        private set
    var checkStale by mutableStateOf(false)
        private set
    var checking by mutableStateOf(false)
        private set
    private var checkJob: Job? = null

    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set

    // ---- 1차 다듬기에서 생성된 한글 보호 (줄 단위) ----
    /** 1차 다듬기 후 원본 덮어쓰기 때: 한글이 있던 줄 번호 + 그 줄의 한글 단어들 */
    private var firstPassLineKoreans: List<FirstPassLineKorean>? = null
    /** 새로고침 후 사라진 1차 한글 목록. null 이면 다이얼로그 없음 */
    var pendingMissingKoreans by mutableStateOf<List<MissingKorean>?>(null)
        private set

    private var bytes: ByteArray? = null
    private var job: Job? = null

    init {
        // 이미 저장돼 있던 완전히 같은 규칙은 하나만 남기고 파일에도 반영한다
        if (dedupedRules.size != loadedRules.size) {
            viewModelScope.launch(Dispatchers.IO) { ruleStore.save(dedupedRules) }
        }
        // 처음 실행하거나, 앱 업데이트로 말투 팩이 새로워졌을 때 기본 말투 규칙을 자동으로 넣는다
        if (settingsStore.speechPackVersion < SPEECH_PACK_VERSION) autoInstallSpeechPack()
    }

    fun clearMessage() { message = null }

    fun closeResult() { resultText = null }

    fun clearClipboard() { pendingClipboard = null }

    fun dismissAnotherPass() { offerAnotherPass = false }

    /** 지금 미리보기 기준으로 바뀐 전체 텍스트를 만들어 보여 준다 (저장 안 해도 됨) */
    fun showResult() {
        val dc = doc ?: return
        val p = preview ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val text = dc.render(p.newBodies)
            withContext(Dispatchers.Main) { resultText = text }
        }
    }

    /** 지금 미리보기 결과(제외한 줄 반영) 전체를 클립보드에 넣도록 UI 에 넘긴다. 저장 없이도 쓸 수 있다 */
    fun copyResult() {
        val dc = doc ?: return
        val p = preview ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val text = dc.render(p.newBodies)
            withContext(Dispatchers.Main) {
                pendingClipboard = text
                insertCopiedToSplit(text)
                message = "결과를 복사했어요 (${text.length}자) · 분할 탭에도 넣었어요"
            }
        }
    }

    /** 지금 미리보기 결과 전체 텍스트를 만들어 [onReady] 로 준다 (메인 스레드에서 불림). DeepL 로 보내기 전 복사용.
     *  복사하는 글이므로 분할 입력칸에도 같이 넣는다. */
    fun withResultText(onReady: (String) -> Unit) {
        val dc = doc ?: return
        val p = preview ?: return
        viewModelScope.launch(Dispatchers.Default) {
            val text = dc.render(p.newBodies)
            withContext(Dispatchers.Main) {
                insertCopiedToSplit(text)
                onReady(text)
            }
        }
    }

    // ---------------- 파일 ----------------

    fun openFile(uri: Uri) {
        busy = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // 덮어쓰기를 위해 쓰기 권한을 유지해 둔다 (실패해도 열기는 계속)
                try {
                    app.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (e: Exception) {
                }
                var name = "자막"
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0) ?: name
                }
                val data = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (data == null) {
                    withContext(Dispatchers.Main) { message = "파일을 열 수 없어요" }
                } else if (data.size > 20_000_000) {
                    withContext(Dispatchers.Main) { message = "파일이 너무 커요 (20MB 초과)" }
                } else {
                    withContext(Dispatchers.Main) {
                        // 다른 파일로 바뀌면, 복사 때 자동으로 들어왔던 분할 입력칸의 글은 지운다
                        if (fileUri != uri && splitAutoInserted) {
                            splitText = ""
                            splitAutoInserted = false
                            resplit()
                        }
                        bytes = data
                        fileUri = uri
                        fileName = name
                        forcedCharset = null
                        // 새 파일이면 1차 한글 기억·차이 목록을 초기화
                        firstPassLineKoreans = null
                        pendingMissingKoreans = null
                        // 다음에 파일 선택기를 열 때 이 위치부터 보이도록 기억
                        lastOpenUri = uri
                        lastOpenName = name
                        settingsStore.lastOpenUri = uri.toString()
                        settingsStore.lastOpenName = name
                        reparse()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { message = "열기 실패: ${e.message ?: e}" }
            } finally {
                withContext(Dispatchers.Main) { busy = false }
            }
        }
    }

    fun setEncoding(cs: Charset?) {
        forcedCharset = cs
        reparse()
    }

    private fun reparse() {
        val b = bytes
        val n = fileName
        if (b == null || n == null) return
        val d = Encodings.decode(b, forcedCharset)
        decoded = d
        doc = Doc.parse(n, d.text)
        excluded = emptySet()   // 줄 번호가 달라질 수 있으니 제외 목록은 비운다
        recompute()
    }

    /** 다듬기 탭에서 줄을 누르면: 바뀌는 줄은 제외(원래대로 둠), 이미 제외한 줄은 다시 포함 */
    fun toggleExclude(index: Int) {
        excluded = if (index in excluded) excluded - index else excluded + index
        recompute()
    }

    fun clearExcluded() {
        if (excluded.isEmpty()) return
        excluded = emptySet()
        recompute()
    }

    /** 해당 줄의 시작 시각으로 오디오 재생 (미니플레이어) */
    fun playLine(index: Int) {
        val ms = doc?.lines?.getOrNull(index)?.startMs
        if (ms == null) {
            message = "이 줄에 타임스탬프가 없어요"
            return
        }
        if (currentAudioName == null && audioPlayer.durationMs == 0L) {
            message = "짝이 되는 mp3가 없어요. 폴더 열기로 자막·오디오를 함께 불러오세요"
            return
        }
        audioPlayer.playFrom(ms, index)
    }

    /**
     * 큐 번호(1부터)로 이동해 재생.
     * SRT 번호 줄이 있으면 그 번호, 없으면 타임스탬프 등장 순서.
     */
    fun playCue(cueNumber: Int) {
        if (cueNumber < 1) {
            message = "큐 번호는 1 이상이어야 해요"
            return
        }
        val lines = doc?.lines ?: run {
            message = "열린 자막이 없어요"
            return
        }
        val idx = lines.indexOfFirst { it.cueNumber == cueNumber && it.startMs != null }
        if (idx < 0) {
            val maxCue = lines.mapNotNull { it.cueNumber }.maxOrNull()
            message = if (maxCue != null) "큐 $cueNumber 을(를) 찾지 못했어요 (1~$maxCue)"
            else "이 파일에 큐 번호가 없어요"
            return
        }
        playLine(idx)
    }

    /**
     * 폴더(디렉터리)를 열어 자막 파일 목록과 같은 이름 줄기(basename)의 오디오를 짝지운다.
     * 하위 폴더까지 전부 훑고, 짝은 **같은 폴더 안**에서만 맞춘다.
     * (예: disc1/dd.mp3 + disc1/dd.vtt 는 짝, 다른 폴더의 dd.txt 는 음원이 없으면 큐에 넣지 않음)
     * 음원과 짝이 맞는 자막만 큐에 넣고, 첫 번째 자막을 바로 연다.
     */
    fun openFolder(treeUri: Uri) {
        busy = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                try {
                    app.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
                val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(app, treeUri)
                if (tree == null || !tree.isDirectory) {
                    withContext(Dispatchers.Main) {
                        message = "폴더를 열 수 없어요"
                        busy = false
                    }
                    return@launch
                }
                val subExt = setOf("srt", "vtt", "lrc", "txt")
                val audioExt = setOf("mp3", "m4a", "flac", "wav", "ogg", "aac", "opus")

                // 하위 폴더까지 파일 수집: (부모 URI 문자열, 표시용 상대경로, DocumentFile)
                data class Found(
                    val parentKey: String,
                    val relativePath: String,
                    val file: androidx.documentfile.provider.DocumentFile
                )
                val found = ArrayList<Found>()
                fun walk(dir: androidx.documentfile.provider.DocumentFile, prefix: String) {
                    val parentKey = dir.uri.toString()
                    val children = try {
                        dir.listFiles()
                    } catch (_: Exception) {
                        return
                    }
                    for (f in children) {
                        val name = f.name ?: continue
                        if (name.startsWith(".")) continue
                        if (f.isDirectory) {
                            val next = if (prefix.isEmpty()) name else "$prefix/$name"
                            walk(f, next)
                        } else if (f.isFile) {
                            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                            found.add(Found(parentKey, rel, f))
                        }
                    }
                }
                walk(tree, "")

                // 짝 예시
                //   song.vtt / song.txt / song.srt     ↔ song.mp3
                //   song.mp3.vtt / song.mp3.txt        ↔ song.mp3
                fun stem(name: String) = name.substringBeforeLast('.').lowercase()
                fun subMatchKeys(name: String): List<String> {
                    val lower = name.lowercase()
                    val keys = linkedSetOf<String>()
                    if ('.' !in lower) return listOf(lower)
                    var cur = lower.substringBeforeLast('.')
                    keys.add(cur)
                    while ('.' in cur) {
                        val ext = cur.substringAfterLast('.')
                        if (ext in audioExt) {
                            keys.add(cur)
                            cur = cur.substringBeforeLast('.')
                            keys.add(cur)
                        } else {
                            break
                        }
                    }
                    return keys.toList()
                }

                // 부모 폴더별로 묶어서, 같은 폴더 안에서만 자막↔음원 짝을 맞춘다
                val byParent = found.groupBy { it.parentKey }
                val items = ArrayList<QueueItem>()
                for ((_, files) in byParent) {
                    val subs = files.filter {
                        it.file.name!!.substringAfterLast('.', "").lowercase() in subExt
                    }
                    val audios = files.filter {
                        it.file.name!!.substringAfterLast('.', "").lowercase() in audioExt
                    }
                    if (subs.isEmpty() || audios.isEmpty()) continue
                    val audioByStem = audios.groupBy { stem(it.file.name!!) }
                    val audioByFullName = audios.associateBy { it.file.name!!.lowercase() }
                    for (sub in subs) {
                        val keys = subMatchKeys(sub.file.name!!)
                        val audio = keys.firstNotNullOfOrNull { k ->
                            audioByStem[k]?.firstOrNull()
                                ?: audioByFullName[k]
                                ?: audioExt.firstNotNullOfOrNull { ext -> audioByFullName["$k.$ext"] }
                        } ?: continue // 같은 폴더에 짝 음원이 없으면 큐에 넣지 않음
                        items.add(
                            QueueItem(
                                name = sub.relativePath,
                                subUri = sub.file.uri,
                                audioUri = audio.file.uri,
                                audioName = audio.relativePath
                            )
                        )
                    }
                }
                items.sortBy { it.name.lowercase() }

                withContext(Dispatchers.Main) {
                    folderUri = treeUri
                    folderName = tree.name ?: "폴더"
                    queue = items
                    queueIndex = -1
                    if (items.isEmpty()) {
                        message = "짝이 맞는 자막·음원이 없어요 (같은 폴더에 이름 줄기가 같은 파일)"
                        busy = false
                    } else {
                        message = "자막 ${items.size}개 · 오디오 짝 ${items.size}개 (하위 폴더 포함)"
                        openQueueItem(0)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    message = "폴더 열기 실패: ${e.message ?: e}"
                    busy = false
                }
            }
        }
    }

    /** 큐에서 n번째 자막을 연다 (0-based). 짝 오디오도 미니플레이어에 올린다. */
    fun openQueueItem(index: Int) {
        val items = queue
        if (index !in items.indices) return
        queueIndex = index
        val item = items[index]
        currentAudioName = item.audioName
        currentTrackTitle = null
        audioPlayer.pause()
        audioPlayer.load(item.audioUri)
        // mp3 메타데이터에서 트랙 제목 읽기
        if (item.audioUri != null) {
            viewModelScope.launch(Dispatchers.IO) {
                val title = readAudioTitle(item.audioUri)
                withContext(Dispatchers.Main) {
                    // 아직 같은 트랙일 때만 반영
                    if (currentAudioName == item.audioName) currentTrackTitle = title
                }
            }
        }
        openFile(item.subUri)
    }

    private fun readAudioTitle(uri: Uri): String? {
        return try {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(app, uri)
                r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } finally {
                try { r.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 저장·작업 완료 후 다음 자막으로. 마지막이면 false */
    fun openNextInQueue(): Boolean {
        val next = queueIndex + 1
        if (next !in queue.indices) {
            message = "마지막 자막이에요"
            return false
        }
        openQueueItem(next)
        return true
    }

    fun openPrevInQueue(): Boolean {
        val prev = queueIndex - 1
        if (prev !in queue.indices) return false
        openQueueItem(prev)
        return true
    }

    val hasNextInQueue: Boolean get() = queue.isNotEmpty() && queueIndex in 0 until queue.lastIndex
    val hasPrevInQueue: Boolean get() = queue.isNotEmpty() && queueIndex > 0

    override fun onCleared() {
        audioPlayer.release()
        super.onCleared()
    }

    /** 열어 둔 파일을 다시 읽는다 (다른 앱에서 고치고 돌아왔을 때). 수동으로 고른 인코딩은 유지한다.
     *  DeepL로 보낸 뒤 돌아온 경우에는 한글이 바뀌었는지 검사해서 복원 확인 창을 띄운다. */
    fun reloadFile(onDone: () -> Unit = {}) {
        val uri = fileUri
        if (uri == null) {
            onDone()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            var msg: String? = null
            var data: ByteArray? = null
            try {
                data = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (data == null) msg = "파일을 열 수 없어요"
                else if (data.size > 20_000_000) { msg = "파일이 너무 커요 (20MB 초과)"; data = null }
            } catch (e: Exception) {
                msg = "다시 불러오기 실패: ${e.message ?: e}"
                data = null
            }
            withContext(Dispatchers.Main) {
                if (data != null) {
                    bytes = data
                    reparse()
                    msg = "다시 불러왔어요"
                    // DeepL 보내기 때 기억해 둔 한글이 있으면 차이 검사
                    checkKoreanAfterReload()
                }
                message = msg
                onDone()
            }
        }
    }

    /** 새로고침 직후: 1차 때 한글이 있던 줄에서 그 단어가 사라졌는지 검사.
     *  다듬기 모드가 꺼져 있으면 줄 변경 확인을 하지 않는다. */
    private fun checkKoreanAfterReload() {
        if (!settings.polishMode) {
            firstPassLineKoreans = null
            pendingMissingKoreans = null
            return
        }
        val firstPass = firstPassLineKoreans ?: return
        if (firstPass.isEmpty()) return
        val dc = doc ?: return
        val currentBodies = dc.lines.mapIndexed { i, ln -> i to ln.body }.toMap()
        val missing = findMissingKoreans(firstPass, currentBodies, settings.polishExclude)
        pendingMissingKoreans = if (missing.isNotEmpty()) missing else null
    }

    /**
     * 사용자가 고른 항목을 반영한다.
     * replacements: MissingKorean.id → 그 줄에 넣을 최종 본문 문자열
     * (같은 줄에 여러 단어가 있으면 UI에서 줄 단위로 합쳐서 넘겨준다)
     */
    fun applyMissingKoreanFixes(lineReplacements: Map<Int, String>) {
        val dc = doc
        if (dc == null || lineReplacements.isEmpty()) {
            pendingMissingKoreans = null
            return
        }
        val newBodies = dc.lines.mapIndexed { i, ln ->
            if (ln.editable && i in lineReplacements) lineReplacements[i]!! else ln.body
        }
        viewModelScope.launch(Dispatchers.Default) {
            val s = settings
            // 다듬기 전용(polish) 규칙은 한글 복구 예시 추천에만 쓰고, 실제 다듬기에는 넣지 않는다
            val r = rules.filter { !it.polish && (it.speech == Speech.ALL || it.speech == s.speech) }
            val cleaner = Cleaner(r, s)
            val commonCleaner = if (s.speech == Speech.ALL) cleaner else Cleaner(r.filter { it.speech == Speech.ALL }, s)
            val monologue = Regex("\\.\\.|…")
            val bodies = ArrayList<String>(dc.lines.size)
            val rows = ArrayList<PreviewRow>()
            var changed = 0
            var excludedCount = 0
            var total = 0
            var dialogue = 0
            var dialogueLines = 0
            val ex = excluded
            for ((i, ln) in dc.lines.withIndex()) {
                val body = newBodies[i]
                if (!ln.editable) {
                    bodies.add(body)
                    total += ln.prefix.length + body.length + ln.eol.length
                } else {
                    val after = (if (monologue.containsMatchIn(body)) commonCleaner else cleaner).clean(body)
                    val skip = i in ex && after != body
                    val finalBody = if (skip) body else after
                    bodies.add(finalBody)
                    total += ln.prefix.length + finalBody.length + ln.eol.length
                    dialogue += finalBody.length
                    dialogueLines++
                    rows.add(PreviewRow(i, body, after, skip, ln.startMs, ln.cueNumber))
                    if (skip) excludedCount++ else if (after != body) changed++
                }
            }
            val p = Preview(
                bodies, rows, changed, excludedCount,
                (cleaner.problems + commonCleaner.problems).distinct(),
                totalChars = total,
                dialogueChars = dialogue + (dialogueLines - 1).coerceAtLeast(0)
            )
            withContext(Dispatchers.Main) {
                val restoredLines = dc.lines.mapIndexed { i, ln ->
                    Line(ln.prefix, newBodies[i], ln.eol, ln.editable, ln.startMs, ln.cueNumber)
                }
                doc = Doc(dc.kind, restoredLines)
                preview = p
                pendingMissingKoreans = null
                firstPassLineKoreans = null
                message = "선택한 ${lineReplacements.size}개 줄을 수정했어요"
            }
        }
    }

    fun dismissMissingKoreans() {
        pendingMissingKoreans = null
        firstPassLineKoreans = null
    }

    // ---------------- 다듬기 미리보기 ----------------

    fun recompute() {
        val d = doc
        if (d == null) {
            preview = null
            return
        }
        val s = settings
        val ex = excluded
        // 공통 규칙 + 지금 고른 말투의 규칙만 쓴다. 다듬기 전용(polish)은 한글 복구 예시용이라 제외
        val r = rules.filter { !it.polish && (it.speech == Speech.ALL || it.speech == s.speech) }
        job?.cancel()
        job = viewModelScope.launch(Dispatchers.Default) {
            val cleaner = Cleaner(r, s)
            // '...' 이나 '…' 가 들어 있는 줄은 독백으로 보고 높임/반말 규칙을 빼고 공통 규칙만 적용한다
            val commonCleaner = if (s.speech == Speech.ALL) cleaner else Cleaner(r.filter { it.speech == Speech.ALL }, s)
            val monologue = Regex("\\.\\.|…")
            val bodies = ArrayList<String>(d.lines.size)
            val rows = ArrayList<PreviewRow>()
            var changed = 0
            var excludedCount = 0
            var total = 0
            var dialogue = 0
            var dialogueLines = 0
            for ((i, ln) in d.lines.withIndex()) {
                if (!ln.editable) {
                    bodies.add(ln.body)
                    total += ln.prefix.length + ln.body.length + ln.eol.length
                } else {
                    val after = (if (monologue.containsMatchIn(ln.body)) commonCleaner else cleaner).clean(ln.body)
                    val skip = i in ex && after != ln.body
                    val finalBody = if (skip) ln.body else after
                    bodies.add(finalBody)   // 제외한 줄은 원래 그대로 둔다
                    total += ln.prefix.length + finalBody.length + ln.eol.length
                    dialogue += finalBody.length
                    dialogueLines++
                    rows.add(PreviewRow(i, ln.body, after, skip, ln.startMs, ln.cueNumber))
                    if (skip) excludedCount++ else if (after != ln.body) changed++
                }
            }
            val p = Preview(
                bodies, rows, changed, excludedCount,
                (cleaner.problems + commonCleaner.problems).distinct(),
                totalChars = total,
                dialogueChars = dialogue + (dialogueLines - 1).coerceAtLeast(0)
            )
            withContext(Dispatchers.Main) { preview = p }
        }
    }

    // ---------------- 저장 ----------------

    /** 덮어쓰기 성공 후 폴더 큐의 다음 자막을 연다 */
    fun saveThenNext() {
        save(null, overwrite = true, openNextAfter = true)
    }

    /** 외부 편집 앱을 연 뒤, 다음 ON_RESUME 때 자막을 1회만 다시 읽는다 */
    @Volatile
    private var reloadOnceOnResume = false

    /**
     * 화면이 다시 보일 때 호출. 외부 편집에서 돌아오면 파일을 한 번만 새로고침한다.
     */
    fun onCleanScreenResume() {
        if (!reloadOnceOnResume) return
        reloadOnceOnResume = false
        if (fileUri == null) return
        reloadFile()
    }

    /**
     * 지금 연 자막을 외부 텍스트 편집기(자막 메모장 등)로 연다.
     * 읽기+쓰기 URI 권한을 넘겨 편집·저장이 되게 한다.
     *
     * 보안폴더에서 파일 앱 → 다른 앱으로 열기는 되는데 여기만 실패하는 경우:
     *  - Compose LocalContext 가 Activity 가 아닌 래퍼라 NEW_TASK 가 붙었거나
     *  - PREFIX 권한 / Application 으로 실행해 content URI 권한이 상대 앱에 안 넘어감.
     * 파일 앱과 같이 **Activity 로 VIEW/EDIT + GRANT_READ/WRITE 만** 넘긴다.
     *
     * [forcePick] = true 이면 기억한 편집 앱을 지우고 다시 고른다 (버튼 길게 누르기).
     * @param startContext 화면 Context (LocalContext.current). Activity 로 풀어서 사용한다.
     */
    fun openSubtitleInEditor(forcePick: Boolean = false, startContext: Context? = null) {
        val uri = fileUri
        if (uri == null) {
            message = "먼저 자막 파일을 열어 주세요"
            return
        }
        if (forcePick) {
            settingsStore.lastEditorPackage = null
            settingsStore.lastEditorActivity = null
        }
        val name = fileName ?: ""
        val mime = when (name.substringAfterLast('.', "").lowercase()) {
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "lrc" -> "text/plain"
            "txt" -> "text/plain"
            else -> "text/plain"
        }
        // ContextThemeWrapper 등에서 실제 Activity 를 찾는다. 못 찾으면 권한 전달이 불안정.
        val activity = startContext?.findActivity()
        val ctx: Context = activity ?: startContext ?: app
        val fromActivity = activity != null
        val grantFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // 파일 앱과 맞춤: 구체 MIME + text/plain. */* 는 보안폴더 밖 앱을 부름
        val mimeCandidates = listOf(mime, "text/plain").distinct()
        val actions = listOf(Intent.ACTION_VIEW, Intent.ACTION_EDIT) // 파일 앱은 VIEW 우선
        val notepadPkg = "com.ss2ux.notepad"

        try {
            fun build(action: String, type: String): Intent {
                return Intent(action).apply {
                    setDataAndType(uri, type)
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addFlags(grantFlags)
                    if (!fromActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    // 권한 전달용 (Android 7+)
                    clipData = android.content.ClipData.newUri(app.contentResolver, "subtitle", uri)
                }
            }
            fun launch(intent: Intent, targetPkg: String? = null): Boolean {
                if (intent.resolveActivity(app.packageManager) == null) return false
                val pkg = targetPkg
                    ?: intent.component?.packageName
                    ?: intent.`package`
                if (pkg != null) {
                    try {
                        // tree 하위 문서면 실패할 수 있음 — 그래도 Intent 플래그로 넘어가는 경우가 있음
                        app.grantUriPermission(pkg, uri, grantFlags)
                    } catch (_: Exception) {
                    }
                }
                reloadOnceOnResume = true
                try {
                    ctx.startActivity(intent)
                    return true
                } catch (e: Exception) {
                    reloadOnceOnResume = false
                    return false
                }
            }

            val pm = app.packageManager

            // 0) 자막 메모장 직접 (파일 앱에서 되는 경로와 동일하게 패키지 지정)
            if (!forcePick) {
                for (t in mimeCandidates) {
                    for (action in actions) {
                        val intent = build(action, t).apply { `package` = notepadPkg }
                        if (launch(intent, notepadPkg)) {
                            settingsStore.lastEditorPackage = notepadPkg
                            settingsStore.lastEditorActivity = null
                            return
                        }
                    }
                }
            }

            // 1) 기억한 앱
            val savedPkg = settingsStore.lastEditorPackage
            val savedAct = settingsStore.lastEditorActivity
            if (!forcePick && savedPkg != null) {
                for (t in mimeCandidates) {
                    for (action in actions) {
                        val intent = build(action, t)
                        if (savedAct != null) {
                            intent.component = android.content.ComponentName(savedPkg, savedAct)
                        } else {
                            intent.`package` = savedPkg
                        }
                        if (launch(intent, savedPkg)) return
                    }
                }
                settingsStore.lastEditorPackage = null
                settingsStore.lastEditorActivity = null
            }

            // 2) 시스템 선택 — 파일 앱처럼 chooser 사용 (권한 전달에 유리한 기종 있음)
            var base: Intent? = null
            for (t in mimeCandidates) {
                for (action in actions) {
                    val intent = build(action, t)
                    if (intent.resolveActivity(pm) != null) {
                        base = intent
                        break
                    }
                }
                if (base != null) break
            }
            if (base == null) {
                message = "이 파일을 열 수 있는 앱이 없어요"
                return
            }
            val chooser = Intent.createChooser(base, "자막 편집 앱 선택").apply {
                addFlags(grantFlags)
                if (!fromActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reloadOnceOnResume = true
            ctx.startActivity(chooser)
        } catch (e: Exception) {
            reloadOnceOnResume = false
            message = "파일을 열지 못했어요: ${e.message ?: e}"
        }
    }

    /** 자막 편집 앱 기본값 지우기 (다음에 다시 선택) */
    fun clearSubtitleEditorPreference() {
        settingsStore.lastEditorPackage = null
        settingsStore.lastEditorActivity = null
        message = "편집 앱 기본값을 지웠어요. 다음에 다시 고를 수 있어요"
    }

    /** overwrite = true 면 열었던 원본 파일에 덮어쓰고, false 면 target 에 새로 저장.
     *  성공 시 결과를 클립보드와 분할 입력칸에 넣는다. 치환 연쇄(A→B→C)는 Cleaner 가 한 번에 처리한다.
     *  openNextAfter = true 이면 덮어쓰기 성공 후 큐의 다음 자막으로 넘어간다. */
    fun save(target: Uri?, overwrite: Boolean, openNextAfter: Boolean = false) {
        val d = decoded ?: return
        val dc = doc ?: return
        val p = preview ?: return
        val uri = if (overwrite) fileUri else target
        if (uri == null) return
        busy = true
        offerAnotherPass = false
        val doBackup = overwrite && backupOriginal
        viewModelScope.launch(Dispatchers.IO) {
            var msg = ""
            var newBytes: ByteArray? = null
            var savedText: String? = null
            var backupNote: String? = null
            val changed = p.changedCount
            try {
                // 덮어쓰기 전에 원본을 '원본 자막' 폴더에 한 번만 저장. 못 하면 원본을 지키려고 덮어쓰지 않는다
                if (doBackup) {
                    val r = OriginalBackup.backupOnce(app, uri) {
                        app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                    if (!r.ok) throw BackupFailed(r.error ?: "원본 백업에 실패해서 덮어쓰지 않았어요")
                    backupNote = r.note
                }
                val text = dc.render(p.newBodies)
                val (out, note) = Encodings.encode(text, d)
                val stream = app.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("파일에 쓸 수 없어요")
                stream.use { it.write(out) }
                msg = "저장·복사했어요 (${changed}줄 바뀜)" + (if (note != null) " · $note" else "") +
                    (if (backupNote != null) " · $backupNote" else "")
                newBytes = out
                savedText = text
            } catch (e: BackupFailed) {
                msg = e.message ?: "원본 백업에 실패해서 덮어쓰지 않았어요"
            } catch (e: SecurityException) {
                msg = "저장 권한이 없어요. 폴더 열기나 파일 열기로 쓰기 권한을 다시 받아 주세요"
            } catch (e: Exception) {
                msg = "저장 실패: ${e.message ?: e}"
            }
            withContext(Dispatchers.Main) {
                if (savedText != null) {
                    pendingClipboard = savedText
                    insertCopiedToSplit(savedText)   // 저장하면서 복사된 글도 분할 입력칸에 넣는다
                    // 다듬기 모드 + 1차 다듬기 후 원본 덮어쓰기일 때만: 한글이 있는 줄을 기억한다
                    if (settings.polishMode && overwrite && firstPassLineKoreans == null) {
                        val list = ArrayList<FirstPassLineKorean>()
                        for ((i, ln) in dc.lines.withIndex()) {
                            if (!ln.editable) continue
                            val body = p.newBodies[i]
                            val words = extractHangulRuns(body)
                            if (words.isNotEmpty()) {
                                list.add(FirstPassLineKorean(i, words))
                            }
                        }
                        firstPassLineKoreans = list
                    }
                }
                message = if (savedText != null) "$msg · 분할 탭에도 넣었어요" else msg
                if (overwrite && newBytes != null) {
                    bytes = newBytes
                    forcedCharset = null
                    reparse()
                }
                busy = false
                // 덮어쓰기 성공 후 다음 자막으로 (폴더 작업 흐름)
                if (openNextAfter && savedText != null) {
                    openNextInQueue()
                }
            }
        }
    }

    // ---------------- 분할 ----------------

    /** 사용자가 직접 넣거나 고친 글 (붙여 넣기, 파일 열기, 자막 가져오기, 지우기) */
    fun updateSplitText(t: String) {
        splitAutoInserted = false
        splitText = t
        resplit()
    }

    /** 다듬기 탭에서 결과를 복사하면 같은 글을 분할 입력칸에도 넣는다. 파일이 바뀌면 자동으로 지워진다 */
    fun insertCopiedToSplit(text: String) {
        splitText = text
        splitAutoInserted = true
        resplit()
    }

    fun updateSplitReverse(v: Boolean) {
        splitReverse = v
        settingsStore.splitReverse = v
    }

    fun updateSplitLimit(v: Int) {
        val c = v.coerceIn(1000, Splitter.MAX_LIMIT)
        splitLimit = c
        settingsStore.splitLimit = c
        resplit()
    }

    /** 글이나 제한이 바뀔 때마다 다시 나눈다. 복사 표시는 새로 시작 */
    private fun resplit() {
        val t = splitText
        val lim = splitLimit
        splitCopied = emptySet()
        splitJob?.cancel()
        splitJob = viewModelScope.launch(Dispatchers.Default) {
            val r = Splitter.split(t, lim)
            withContext(Dispatchers.Main) { splitChunks = r }
        }
    }

    fun markSplitCopied(i: Int) {
        splitCopied = splitCopied + i
    }

    fun resetSplitCopied() {
        splitCopied = emptySet()
    }

    /** 다듬기 탭에 열어 둔 자막의 대사만(타임스탬프·번호 제외, 다듬기 전 원문) 분할 입력칸에 넣는다 */
    fun importOpenSubtitleToSplit() {
        val d = doc
        if (d == null) {
            message = "다듬기 탭에서 자막 파일을 먼저 열어 주세요"
            return
        }
        updateSplitText(d.lines.filter { it.editable }.joinToString("\n") { it.body })
        message = "대사 ${d.editableCount}줄을 가져왔어요"
    }

    /** 분할 탭에서 파일을 직접 연다. 자막(.srt .vtt .lrc)이면 대사만, 일반 텍스트면 전부 넣는다 */
    fun loadSplitFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            var msg: String? = null
            var body: String? = null
            try {
                var name = ""
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0) ?: ""
                }
                val raw = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (raw == null) {
                    msg = "파일을 열 수 없어요"
                } else if (raw.size > 20_000_000) {
                    msg = "파일이 너무 커요 (20MB 초과)"
                } else {
                    val text = Encodings.decode(raw, null).text
                    val d = Doc.parse(name, text)
                    body = if (d.kind == Kind.TXT) text.removePrefix("\uFEFF")
                    else d.lines.filter { it.editable }.joinToString("\n") { it.body }
                    msg = if (d.kind == Kind.TXT) "파일을 불러왔어요" else "자막 대사 ${d.editableCount}줄을 불러왔어요"
                }
            } catch (e: Exception) {
                msg = "열기 실패: ${e.message ?: e}"
            }
            withContext(Dispatchers.Main) {
                if (body != null) updateSplitText(body)
                message = msg
            }
        }
    }

    // ---------------- 규칙 ----------------

    private fun commitRules(list: List<Rule>) {
        rules = list
        checkStale = true
        viewModelScope.launch(Dispatchers.IO) { ruleStore.save(list) }
        recompute()
    }

    private fun nextId(): Long = (rules.maxOfOrNull { it.id } ?: 0L) + 1

    private fun saveTabs(list: List<String>) {
        ruleTabs = list
        settingsStore.ruleTabs = list
    }

    /** 새 탭 이름에 문제가 있으면 이유를, 괜찮으면 null 을 돌려준다 */
    fun checkTabName(raw: String): String? {
        val n = raw.trim()
        return when {
            n.isEmpty() -> "탭 이름을 적어 주세요"
            n.length > 20 -> "탭 이름은 20글자까지예요"
            n.any { it == '\t' || it == '\n' || it == '\r' } -> "탭 이름에는 줄바꿈이나 탭 글자를 쓸 수 없어요"
            n in BUILTIN_TAB_NAMES -> "기본 탭에 이미 있는 이름이에요"
            n in ruleTabs -> "같은 이름의 탭이 이미 있어요"
            else -> null
        }
    }

    fun addRuleTab(raw: String): Boolean {
        val err = checkTabName(raw)
        if (err != null) {
            message = err
            return false
        }
        saveTabs(ruleTabs + raw.trim())
        return true
    }

    /** 탭을 지운다. deleteRules = false 면 그 탭의 규칙은 남기고 탭 표시만 뺀다 */
    fun removeRuleTab(name: String, deleteRules: Boolean = false) {
        saveTabs(ruleTabs.filter { it != name })
        if (rules.any { it.tab == name }) {
            commitRules(
                if (deleteRules) rules.filter { it.tab != name }
                else rules.map { if (it.tab == name) it.copy(tab = "") else it }
            )
        }
    }

    fun addRule(find: String, replace: String, regex: Boolean, speech: Speech = Speech.ALL, polish: Boolean = false, tab: String = "") {
        // 바꿀 말 앞뒤 공백 제거. 비우거나 공백만이면 "" → 삭제 규칙
        val repl = replace.trim()
        // 찾을 말·바꿀 말·정규식 여부·말투가 전부 같은 규칙은 다시 등록하지 않는다
        if (rules.any { RuleStore.sameRule(it, find, repl, regex, speech) }) {
            message = "똑같은 규칙이 이미 있어요"
            return
        }
        commitRules(rules + Rule(nextId(), find, repl, regex, true, speech, polish, tab))
        if (tab.isNotEmpty() && tab !in ruleTabs) saveTabs(ruleTabs + tab)
    }

    /**
     * 말투 팩(res/raw/speech_pack.tsv)을 읽어 규칙 목록 끝에 없는 것만 추가한다. 이미 있는 규칙은 건드리지 않는다.
     * 반환: 새로 추가한 개수. 팩을 읽지 못하면 예외.
     */
    private fun mergeSpeechPack(): Int {
        val text = app.resources.openRawResource(R.raw.speech_pack).use { String(it.readBytes(), Charsets.UTF_8) }
        val incoming = RuleStore.fromTsv(text, nextId())
        var list = rules
        var added = 0
        // 팩 버전 3 이전에 설치된 옛 높임 규칙은 '...' 독백에도 요를 붙였다. 옛 문장 끝 패턴이 든 높임 규칙과
        // 새 팩의 높임 규칙은 한 번 지우고, 새 팩이 올바른 순서로 다시 넣게 한다.
        fun isHonorific(s: Speech) = s == Speech.HONORIFIC1 || s == Speech.HONORIFIC2
        if (settingsStore.speechPackVersion < 3) {
            val hFinds = incoming.filter { isHonorific(it.speech) && it.regex }.map { it.find }.toSet()
            list = list.filterNot {
                isHonorific(it.speech) && it.regex && (it.find in hFinds || it.find.contains("(?=[.!?…~]+"))
            }
        }
        val removed = rules.size - list.size
        for (r in incoming) {
            val exists = list.any { it.find == r.find && it.regex == r.regex && it.speech == r.speech }
            if (!exists) {
                list = list + r.copy(id = (list.maxOfOrNull { it.id } ?: 0L) + 1)
                added++
            }
        }
        if (added > 0 || removed > 0) commitRules(list)
        return added
    }

    /** 앱을 처음 켤 때(또는 팩이 갱신된 뒤 처음 켤 때) 조용히 팩을 넣는다. 실패하면 다음 실행 때 다시 시도한다 */
    private fun autoInstallSpeechPack() {
        viewModelScope.launch(Dispatchers.Main) {
            try {
                mergeSpeechPack()
                settingsStore.speechPackVersion = SPEECH_PACK_VERSION
            } catch (e: Exception) {
                message = "기본 말투 규칙을 불러오지 못했어요: ${e.message ?: e}"
            }
        }
    }

    fun changeRuleSort(v: Int) {
        ruleSort = v
        settingsStore.ruleSort = v
    }

    fun updateRule(r: Rule) {
        val fixed = r.copy(replace = r.replace.trim()) // 공백만 있으면 삭제 규칙
        if (rules.any { it.id != fixed.id && RuleStore.sameRule(it, fixed.find, fixed.replace, fixed.regex, fixed.speech) }) {
            message = "똑같은 규칙이 이미 있어요"
            return
        }
        commitRules(rules.map { if (it.id == fixed.id) fixed else it })
        if (fixed.tab.isNotEmpty() && fixed.tab !in ruleTabs) saveTabs(ruleTabs + fixed.tab)
    }

    fun deleteRule(id: Long) {
        commitRules(rules.filter { it.id != id })
    }

    /** 가져오기: 같은 (찾을 말, 정규식 여부) 규칙은 바꿀 말만 갱신하고, 없는 것은 추가한다 */
    fun importRules(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val raw = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("파일을 열 수 없어요")
                val text = Encodings.decode(raw, null).text
                withContext(Dispatchers.Main) {
                    val incoming = RuleStore.fromTsv(text, nextId())
                    var added = 0
                    var updated = 0
                    var list = rules
                    for (r in incoming) {
                        val same = list.firstOrNull { it.find == r.find && it.regex == r.regex && it.speech == r.speech }
                        if (same == null) {
                            list = list + r.copy(id = (list.maxOfOrNull { it.id } ?: 0L) + 1)
                            added++
                        } else {
                            list = list.map {
                                if (it.id == same.id) it.copy(
                                    replace = r.replace,
                                    enabled = r.enabled,
                                    tab = if (r.tab.isNotEmpty()) r.tab else it.tab
                                ) else it
                            }
                            updated++
                        }
                    }
                    val finalList = RuleStore.dedupe(list)
                    commitRules(finalList)
                    val mergedTabs = mergeRuleTabs(ruleTabs, finalList)
                    if (mergedTabs != ruleTabs) saveTabs(mergedTabs)
                    message = "규칙 가져오기: ${added}개 추가, ${updated}개 갱신"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { message = "가져오기 실패: ${e.message ?: e}" }
            }
        }
    }

    fun exportRules(uri: Uri, regexOnly: Boolean = false) {
        val snapshot = if (regexOnly) rules.filter { it.regex } else rules
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                app.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(RuleStore.toTsv(snapshot).toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("파일에 쓸 수 없어요")
                if (regexOnly) "정규식 규칙 ${snapshot.size}개를 내보냈어요" else "규칙 ${snapshot.size}개를 내보냈어요"
            } catch (e: Exception) {
                "내보내기 실패: ${e.message ?: e}"
            }
            withContext(Dispatchers.Main) { message = msg }
        }
    }

    // ---------------- 설정 ----------------

    fun updateSettings(o: CleanOptions) {
        if (o.protect != settings.protect) checkStale = true
        settings = o
        settingsStore.save(o)
        recompute()
    }

    /** 제외 단어 파일: 한 줄에 하나. # 주석·빈 줄 무시. 쉼표로도 나눔. 메모장과 동일 형식. */
    fun exportProtectText(list: List<String> = settings.protect): String =
        list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")

    fun parseProtectText(text: String): List<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .flatMap { line -> line.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
            .distinct()
            .toList()

    fun importProtect(uri: Uri, merge: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val raw = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("파일을 열 수 없어요")
                val text = Encodings.decode(raw, null).text
                withContext(Dispatchers.Main) {
                    val incoming = parseProtectText(text)
                    if (incoming.isEmpty()) {
                        message = "가져올 제외 단어가 없어요"
                        return@withContext
                    }
                    val next = if (merge) (settings.protect + incoming).distinct() else incoming
                    updateSettings(settings.copy(protect = next))
                    message = "제외 단어 ${next.size}개로 맞춰 두었어요"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { message = "제외 단어 가져오기 실패: ${e.message ?: e}" }
            }
        }
    }

    fun exportProtect(uri: Uri) {
        val body = exportProtectText()
        val count = settings.protect.size
        viewModelScope.launch(Dispatchers.IO) {
            val msg = try {
                app.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("파일에 쓸 수 없어요")
                "제외 단어 ${count}개를 내보냈어요"
            } catch (e: Exception) {
                "제외 단어 내보내기 실패: ${e.message ?: e}"
            }
            withContext(Dispatchers.Main) { message = msg }
        }
    }

    // ---------------- 규칙 충돌 점검 ----------------

    /** 켜진 규칙 전부(말투별)와 제외 단어를 서로 맞춰 보고 결과를 ruleFindings 에 넣는다.
     *  다듬기 전용(polish) 규칙은 실제 다듬기에 안 쓰이므로 점검에서도 제외한다. */
    fun runRuleCheck() {
        checkJob?.cancel()
        checking = true
        val rs = rules.filter { !it.polish }
        val s = settings
        checkJob = viewModelScope.launch(Dispatchers.Default) {
            val res = try {
                RuleCheck.check(rs, s)
            } catch (e: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Main) {
                ruleFindings = res
                checkStale = false
                checking = false
            }
        }
    }

    /**
     * 규칙을 저장하기 전에, 이 규칙과 관련된 오류·경고만 빠르게 찾아 [onResult] 로 넘긴다.
     * editId 가 null 이면 새 규칙. 참고 단계는 저장 때마다 띄우면 번거로워서 뺀다.
     * 다듬기 전용으로 저장하는 경우는 실제 다듬기에 안 쓰이므로 점검을 건너뛴다.
     */
    fun precheckRule(
        editId: Long?, find: String, replace: String, regex: Boolean, speech: Speech,
        onResult: (List<Finding>) -> Unit
    ) {
        val id = editId ?: nextId()
        val enabled = editId?.let { eid -> rules.firstOrNull { it.id == eid }?.enabled } ?: true
        val cand = Rule(id, find, replace, regex, enabled, speech)
        // 기존 규칙이 polish 이거나, 후보만 놓고 볼 때는 실제 다듬기 규칙끼리만 점검
        val list = (if (editId == null) rules + cand else rules.map { if (it.id == editId) cand else it })
            .filter { !it.polish }
        val s = settings
        viewModelScope.launch(Dispatchers.Default) {
            val res = try {
                RuleCheck.check(list, s, focusRule = id, includeInfo = false).filter { it.severity != Severity.INFO }
            } catch (e: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    /** 제외 단어를 넣기 전에: 이 단어가 가려서 안 먹게 되는 규칙을 찾는다 (가벼운 정적 검사라 바로 돌려준다) */
    fun checkProtectWords(words: List<String>): List<Finding> =
        try {
            RuleCheck.checkProtectWords(rules.filter { !it.polish }, settings, words).filter { it.severity != Severity.INFO }
        } catch (e: Exception) {
            emptyList()
        }
}
