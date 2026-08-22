package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.contract.v1.BudgetResponse
import com.fireprogram.speakloop.contract.v1.CustomPracticeTopicV1
import com.fireprogram.speakloop.contract.v1.DailyPracticeTopicV1
import com.fireprogram.speakloop.contract.v1.PracticeTopicPolicyV1
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.TurnFeedbackV1
import com.fireprogram.speakloop.data.local.PracticeSessionSummaryV1
import com.fireprogram.speakloop.session.BudgetRefreshState

sealed interface OnboardingUiState {
    data object Required : OnboardingUiState
    data object Completed : OnboardingUiState
    data class CommitFailed(val reason:String="ONBOARDING_STORAGE") : OnboardingUiState
}

object PracticeErrorCodes {
    const val MICROPHONE="SL-E001"
    const val UNSCORED="SL-E002"
    const val VAD="SL-E003"
    const val LIFECYCLE="SL-E004"
    const val NETWORK="SL-E005"
    const val SERVICE="SL-E006"
    const val PARTIAL_FEEDBACK="SL-E007"
    const val BUDGET_SAVING="SL-E009"
    const val BUDGET_BLOCKED="SL-E010"
    const val BUDGET_UNKNOWN="SL-E011"
    const val TEMP_AUDIO_CLEANUP="SL-E012"
    const val LOCAL_SAVE="SL-E013"
    const val DELETE="SL-E015"
    const val TOPIC="SL-E016"
    const val CREDENTIAL="SL-E017"
    const val OFFLINE="SL-E018"
}

object PracticeContractCopy {
    const val MICROPHONE_PERMISSION="需要麦克风权限才能开始口语练习。"
    const val UNSCORED="没听清，这一轮没有评分。"
    const val VAD_PROMPT="还没说完吗？"
    const val PAUSED="练习已暂停。回到前台后可以继续。"
    const val TOPIC_INVALID="请输入 1–200 个字符的话题。"
    const val NETWORK_FAILURE="网络中断，这一轮录音已删除。"
    const val SERVICE_FAILURE="服务暂时不可用，练习已暂停。"
    const val PARTIAL_FEEDBACK="本轮部分反馈不可用。"
    const val SAFE_SAVE_FAILURE="本轮无法安全保存。"
    const val CREDENTIAL_EXPIRED="安全连接已过期，练习已暂停。"
    const val DELETE_FAILURE="没有删除成功，请重试。"
}

data class HomeTopicUiState(
    val dailyTopicId:String=PracticeTopicPolicyV1.defaultDaily.topicId,
    val customText:String="",
    val customSelected:Boolean=false,
    val errorCode:String?=null,
) {
    fun freeze():PracticeTopicV1 = if(customSelected) {
        CustomPracticeTopicV1(PracticeTopicPolicyV1.normalizeCustom(customText))
    } else {
        PracticeTopicPolicyV1.normalize(DailyPracticeTopicV1(dailyTopicId,PracticeTopicPolicyV1.CATALOG_VERSION))
    }
}

enum class BudgetModeUi { NORMAL, SAVING, BLOCKED, UNKNOWN }
data class BudgetStatusUi(val code:String?,val copyZh:String)
data class BudgetUiState(
    val month:String?=null,
    val projectedFen:Long?=null,
    val limitFen:Long?=null,
    val mode:BudgetModeUi=BudgetModeUi.UNKNOWN,
    val canStartCloud:Boolean=false,
    val paired:Boolean=true,
) {
    companion object {
        fun from(refresh:BudgetRefreshState):BudgetUiState=when(refresh) {
            is BudgetRefreshState.Available -> from(refresh.snapshot)
            BudgetRefreshState.Unavailable -> BudgetUiState()
            BudgetRefreshState.Unpaired -> BudgetUiState(paired=false)
        }
        fun from(snapshot:BudgetResponse):BudgetUiState {
            val safe=snapshot.failClosed && snapshot.newCloudSessionsAllowed
            val mode=when {
                !safe || snapshot.projectedFen>=19_000 -> BudgetModeUi.BLOCKED
                snapshot.projectedFen>=17_500 -> BudgetModeUi.SAVING
                else -> BudgetModeUi.NORMAL
            }
            return BudgetUiState(snapshot.month,snapshot.projectedFen,snapshot.limitFen,mode,safe&&snapshot.projectedFen<19_000)
        }
    }

    fun status():BudgetStatusUi=when(mode) {
        BudgetModeUi.NORMAL -> BudgetStatusUi(null,"正常模式")
        BudgetModeUi.SAVING -> BudgetStatusUi(PracticeErrorCodes.BUDGET_SAVING,"本月已接近预算上限，已切换为节省模式。")
        BudgetModeUi.BLOCKED -> BudgetStatusUi(PracticeErrorCodes.BUDGET_BLOCKED,"本月云端练习额度已用完，仍可离线复习。")
        BudgetModeUi.UNKNOWN -> BudgetStatusUi(PracticeErrorCodes.BUDGET_UNKNOWN,"暂时无法确认本月额度，云端练习已暂停。")
    }
    fun offlineStatus():BudgetStatusUi?=if(mode==BudgetModeUi.BLOCKED||mode==BudgetModeUi.UNKNOWN)BudgetStatusUi(PracticeErrorCodes.OFFLINE,"当前无法开始云端练习，仍可离线复习。")else null
}

data class FeedbackWordUi(val word:String,val score:Double?,val phones:List<String>)

internal data class E2EvidencePresentation(
    val referenceText:String,
    val words:List<FeedbackWordUi>,
    val actionZh:String?,
)

/**
 * Fail-closed E2 boundary. Conversation turns are never pronunciation evidence,
 * and a scripted result is displayable only when every frozen/provider/acoustic
 * correlation field needed by the product contract is present and coherent.
 */
internal object E2EvidenceGate {
    fun evaluate(kind:AudioTurnKind,frozenReference:String?,recordingDurationMs:Long?,feedback:TurnFeedbackV1):E2EvidencePresentation? {
        val frozen=frozenReference ?: return null
        if(kind!=AudioTurnKind.SCRIPTED || !frozen.isPracticeReference())return null
        val duration=recordingDurationMs ?: return null
        if(duration !in 800L..12_000L)return null
        val evidence=feedback.pronunciationEvidence ?: return null
        if(evidence.status!=PronunciationEvidenceStatus.CONFIRMED || evidence.referenceText!=frozen)return null
        val provider=evidence.providerId?.takeIf { it.isNotBlank() && !it.equals("fake",true) } ?: return null
        if(feedback.providerId!=provider)return null
        val model=evidence.modelVersion?.takeIf(String::isNotBlank) ?: return null
        if(feedback.modelVersion!=model || evidence.tipId==null)return null
        val snr=evidence.snrDb?.takeIf(Double::isFinite) ?: return null
        val clip=evidence.clipRatio?.takeIf { it.isFinite() && it in 0.0..1.0 } ?: return null
        val integrity=evidence.integrity?.takeIf { it.isFinite() && it in 0.0..1.0 } ?: return null
        val alignment=evidence.alignmentRatio?.takeIf { it.isFinite() && it in .9..1.0 } ?: return null
        // Keep these locals intentional: presence and range checks above are the E2 quality claim.
        @Suppress("UNUSED_VARIABLE") val acousticFields=listOf(snr,clip,integrity,alignment)
        val referenceWords=frozen.trim().split(Regex("\\s+"))
        if(evidence.words.size!=referenceWords.size)return null
        val words=evidence.words.mapIndexed { index, word ->
            if(!word.word.equals(referenceWords[index],ignoreCase=true))return null
            val score=word.score?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: return null
            val start=word.startMs ?: return null;val end=word.endMs ?: return null
            if(start<0 || end<=start || word.phones.isEmpty())return null
            val phones=word.phones.map { phone ->
                val phoneScore=phone.score?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: return null
                if(phone.phone.isBlank() || phone.error==null)return null
                "${phone.phone} $phoneScore"
            }
            FeedbackWordUi(word.word,score,phones)
        }
        return E2EvidencePresentation(frozen,words,feedback.primaryIssue?.titleZh?.takeIf(String::isNotBlank))
    }
}

internal fun String?.isPracticeReference():Boolean {
    val words=this?.trim()?.split(Regex("\\s+"))?.filter(String::isNotBlank) ?: return false
    return words.size in 3..12 && words.all { it.matches(Regex("[A-Za-z]+(?:['-][A-Za-z]+)*")) }
}

data class FinishedPracticeUi(val summary:PracticeSessionSummaryV1,val persisted:Boolean?)

/** Session-local derived counters. No transcript, topic, reference, audio, or provider payload enters it. */
internal class PracticeSessionProgressTracker {
    private val handled=mutableSetOf<String>()
    private var turns=0;private var e2=0;private var abstained=0;private var skipped=0;private var errors=0

    fun result(sequence:Long,status:PronunciationEvidenceStatus?,validE2:Boolean) {
        if(!handled.add("result:$sequence"))return
        turns++
        if(status==PronunciationEvidenceStatus.ABSTAINED)abstained++
        if(validE2)e2++
    }
    fun error(turnId:String?,code:String) { if(turnId!=null&&handled.add("error:$turnId"))errors++ }
    fun skip(key:String) { if(handled.add("skip:$key"))skipped++ }
    fun summary(clock:PracticeClockUi):PracticeSessionSummaryV1 {
        val phases=clock.phaseDurations()
        return PracticeSessionSummaryV1(clock.elapsedMs,phases.warmupMs,phases.conversationMs,phases.reviewMs,turns,e2,abstained,skipped,errors,clock.elapsedMs==900_000L)
    }
    fun reset(){handled.clear();turns=0;e2=0;abstained=0;skipped=0;errors=0}
}

enum class PracticeErrorAction { OPEN_SETTINGS, RETRY, PAIR, OFFLINE_HISTORY, NONE }
