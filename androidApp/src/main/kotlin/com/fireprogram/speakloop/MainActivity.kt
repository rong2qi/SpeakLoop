package com.fireprogram.speakloop

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fireprogram.speakloop.audio.AndroidAudioFocusGate
import com.fireprogram.speakloop.BuildConfig
import com.fireprogram.speakloop.ui.SpeakLoopTheme
import com.fireprogram.speakloop.ui.practice.*
import com.fireprogram.speakloop.ui.weekly.*
import com.fireprogram.speakloop.reminder.*
import java.time.DayOfWeek
import com.fireprogram.speakloop.contract.v1.PracticeTopicPolicyV1

/** Foreground-only UI. Capture and any output are owned by the half-duplex coordinator. */
class MainActivity : ComponentActivity() {
    private val viewModel: PracticeViewModel by viewModels { (application as SpeakLoopApplication).container.practiceViewModelFactory() }
    private val weeklyViewModel: WeeklyAssessmentViewModel by viewModels { (application as SpeakLoopApplication).container.weeklyViewModelFactory() }
    private val reminderViewModel: ReminderViewModel by viewModels { (application as SpeakLoopApplication).container.reminderViewModelFactory() }
    private lateinit var audioFocus: AndroidAudioFocusGate
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioFocus = AndroidAudioFocusGate(this) { viewModel.emergencyStopNow(); weeklyViewModel.emergencyStopNow() }
        viewModel.setAudioFocusPort(audioFocus)
        weeklyViewModel.setAudioFocusPort(audioFocus)
        setContent { SpeakLoopTheme { SpeakLoopApp(viewModel, weeklyViewModel, reminderViewModel, ::requestCapture) { granted -> weeklyViewModel.begin(granted, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), hasWindowFocus()) } } }
    }
    private fun requestCapture(scripted: Boolean = false) {
        val permission = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val focused = hasWindowFocus()
        if(scripted) viewModel.startScriptedRetry(permission, foreground, focused, permission && foreground && focused)
        else viewModel.startRecording(permission, foreground, focused, permission && foreground && focused)
    }
    override fun onPause() { viewModel.emergencyStopNow(); weeklyViewModel.emergencyStopNow(); super.onPause() }
    override fun onResume() { super.onResume(); reminderViewModel.refresh(); viewModel.refreshBudget() }
    override fun onStop() { viewModel.emergencyStopNow(); weeklyViewModel.emergencyStopNow(); super.onStop() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (!hasFocus) { viewModel.emergencyStopNow(); weeklyViewModel.emergencyStopNow() } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeakLoopApp(viewModel:PracticeViewModel,weeklyViewModel:WeeklyAssessmentViewModel,reminderViewModel:ReminderViewModel,requestCapture:(Boolean)->Unit,beginWeekly:(Boolean)->Unit){
    val context=LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle();val audioState by viewModel.audioState.collectAsStateWithLifecycle();val retryBusy by viewModel.retryBusy.collectAsStateWithLifecycle();val rawAudio by viewModel.rawAudio.collectAsStateWithLifecycle();val clock by viewModel.clock.collectAsStateWithLifecycle()
    val onboarding by viewModel.onboarding.collectAsStateWithLifecycle();val pairingExpired by viewModel.pairingExpired.collectAsStateWithLifecycle();val topic by viewModel.topic.collectAsStateWithLifecycle();val budget by viewModel.budget.collectAsStateWithLifecycle();val finished by viewModel.finishedSummary.collectAsStateWithLifecycle()
    var pairingCode by remember{mutableStateOf("")};var showHistory by rememberSaveable{mutableStateOf(false)};var confirmFinish by remember{mutableStateOf(false)};var weeklyPermissionRequest by remember{mutableStateOf(false)};var notificationEnableRequest by remember{mutableStateOf(false)}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted->if(weeklyPermissionRequest)beginWeekly(granted)else viewModel.beginConfiguredSession(granted);weeklyPermissionRequest=false}
    val notifications=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted->if(notificationEnableRequest)reminderViewModel.enable(granted);notificationEnableRequest=false}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("practice_scroll").padding(24.dp),verticalArrangement=Arrangement.spacedBy(14.dp)){
        Text("SpeakLoop 美音教练",style=MaterialTheme.typography.headlineMedium)
        if(onboarding !is OnboardingUiState.Completed){OnboardingPanel(onboarding,viewModel::completeOnboarding);return@Column}
        Text("${clock.phaseLabelZh} · 剩余 ${clock.remainingMs/60_000}:${((clock.remainingMs/1_000)%60).toString().padStart(2,'0')}",modifier=Modifier.semantics{contentDescription="练习阶段和剩余时间"})
        BudgetPanel(budget,viewModel::refreshBudget)
        WeeklyPanel(weeklyViewModel,state==PracticeScreenState.HomeReady&&budget.canStartCloud){weeklyPermissionRequest=true;permission.launch(Manifest.permission.RECORD_AUDIO)}
        ReminderPanel(reminderViewModel){notificationEnableRequest=true;notifications.launch(Manifest.permission.POST_NOTIFICATIONS)}
        val playing=audioState is com.fireprogram.speakloop.audio.HalfDuplexState.Playing;if(playing)Text("正在播放…")
        TextButton(onClick={showHistory=!showHistory}){Text(if(showHistory)"返回练习" else "离线历史")};if(showHistory){OfflineHistory(viewModel);return@Column}
        when(state){
            PracticeScreenState.PairingRequired,PracticeScreenState.Pairing->{if(pairingExpired){Text("${PracticeErrorCodes.CREDENTIAL} · ${PracticeContractCopy.CREDENTIAL_EXPIRED}",color=MaterialTheme.colorScheme.error);Text("配对已过期，请重新配对。")};OutlinedTextField(pairingCode,{pairingCode=it},label={Text("一次性配对码")},modifier=Modifier.fillMaxWidth());Button(onClick={viewModel.pairConfigured("Personal Android",pairingCode)},modifier=Modifier.fillMaxWidth()){Text("完成配对")};Text("配对码只用于本次请求，不会保存。")}
            PracticeScreenState.HomeReady->HomeTopicPanel(topic,budget.canStartCloud,viewModel::selectDailyTopic,viewModel::editCustomTopic,viewModel::selectCustomTopic){if(viewModel.preparePracticeStart())permission.launch(Manifest.permission.RECORD_AUDIO)}
            PracticeScreenState.PermissionRequired->Column(verticalArrangement=Arrangement.spacedBy(8.dp)){Text("${PracticeErrorCodes.MICROPHONE} · ${PracticeContractCopy.MICROPHONE_PERMISSION}");Button(onClick={permission.launch(Manifest.permission.RECORD_AUDIO)},modifier=Modifier.fillMaxWidth()){Text("授予麦克风权限")};TextButton(onClick={context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}")))}){Text("打开系统设置")}}
            PracticeScreenState.ReadyToSpeak->Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text("准备好说话");Button(enabled=!playing,onClick={requestCapture(false)},modifier=Modifier.fillMaxWidth().semantics{contentDescription="开始录音"}){Text("开始录音")};OutlinedButton(onClick=viewModel::pausePractice,modifier=Modifier.fillMaxWidth().testTag("practice_pause")){Text("暂停")}}}
            PracticeScreenState.Recording->Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text("${PracticeErrorCodes.VAD} · ${PracticeContractCopy.VAD_PROMPT}");Button(onClick=viewModel::continueSpeaking,modifier=Modifier.fillMaxWidth().semantics{contentDescription="继续说，保持当前录音轮次"}){Text("继续说")};Button(onClick=viewModel::stopRecording,modifier=Modifier.fillMaxWidth().semantics{contentDescription="我说完了，提交一次录音"}){Text("我说完了")};OutlinedButton(onClick=viewModel::pausePractice,modifier=Modifier.fillMaxWidth()){Text("暂停")}}}
            PracticeScreenState.Awaiting->{Text("正在等待结果…");FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){OutlinedButton(onClick=viewModel::pausePractice){Text("暂停")};Button(onClick=viewModel::saveFavorite){Text("在 20 秒内收藏原音")}}}
            is PracticeScreenState.Feedback->FeedbackCard(state as PracticeScreenState.Feedback,audioState,rawAudio,retryBusy,playing,requestCapture,viewModel)
            PracticeScreenState.Paused->{Text("${PracticeErrorCodes.LIFECYCLE} · ${PracticeContractCopy.PAUSED}");Text("暂停时间不计入 15 分钟，也不会自动恢复录音。");Button(onClick=viewModel::resumeAfterPause){Text("手动恢复")}}
            is PracticeScreenState.Error->ErrorPanel(state as PracticeScreenState.Error,{viewModel.refreshBudget()},viewModel::returnToPairing,{showHistory=true})
            PracticeScreenState.Connecting->Text("正在建立前台会话…")
            PracticeScreenState.Finished->FinishedPanel(finished)
        }
        if(state==PracticeScreenState.ReadyToSpeak||state==PracticeScreenState.Recording||state==PracticeScreenState.Awaiting||state==PracticeScreenState.Paused||state is PracticeScreenState.Feedback)OutlinedButton(onClick={confirmFinish=true},modifier=Modifier.fillMaxWidth()){Text("提前结束练习")}
        if(confirmFinish)AlertDialog(onDismissRequest={confirmFinish=false},title={Text("提前结束？")},text={Text("将保存当前活动时长与计数；未满 15 分钟会标记为未完成。")},confirmButton={TextButton(onClick={confirmFinish=false;viewModel.finishSession()}){Text("确认结束")}},dismissButton={TextButton(onClick={confirmFinish=false}){Text("继续练习")}})
    }
}

@Composable internal fun OnboardingPanel(state:OnboardingUiState,complete:()->Unit){Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text("开始前请确认",style=MaterialTheme.typography.titleLarge);listOf("仅供你个人使用；建议英语 B1–B2。","练习通用美式发音；英语对话配中文解释。","原音最多保留 20 秒供你收藏；没有云同步。","练习提醒默认关闭，只有你主动开启才会在本机安排。").forEach{Text("• $it")};if(state is OnboardingUiState.CommitFailed)Text("首次说明未能保存，请重试。",color=MaterialTheme.colorScheme.error);Button(onClick=complete,modifier=Modifier.fillMaxWidth().testTag("onboarding_continue").semantics{contentDescription="确认说明并进入主页"}){Text("我已了解，进入主页")}}}}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun HomeTopicPanel(topic:HomeTopicUiState,enabled:Boolean,selectDaily:(String)->Unit,editCustom:(String)->Unit,selectCustom:()->Unit,start:()->Unit){Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text("选择今天的话题",style=MaterialTheme.typography.titleLarge);FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){PracticeTopicPolicyV1.dailyCatalog.forEach{item->FilterChip(selected=!topic.customSelected&&topic.dailyTopicId==item.topicId,onClick={selectDaily(item.topicId)},label={Text(item.titleZh)})}};OutlinedTextField(topic.customText,editCustom,label={Text("自定义话题（1–200 个 Unicode 字符）")},modifier=Modifier.fillMaxWidth());FilterChip(selected=topic.customSelected,onClick=selectCustom,label={Text("使用自定义话题")});topic.errorCode?.let{Text("$it · ${PracticeContractCopy.TOPIC_INVALID}",color=MaterialTheme.colorScheme.error)};Button(enabled=enabled,onClick=start,modifier=Modifier.fillMaxWidth().testTag("practice_start").semantics{contentDescription="开始十五分钟练习"}){Text("开始 15 分钟练习")};if(!enabled)Text("预算未知或已到保护线，云练习与周测暂不可用；离线历史仍可查看。")}}}

@Composable internal fun BudgetPanel(budget:BudgetUiState,refresh:()->Unit){Card{Column(Modifier.fillMaxWidth().padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){Text("本月云预算",style=MaterialTheme.typography.titleMedium);if(budget.projectedFen!=null)Text("${budget.month} · 预计 ¥${"%.2f".format(budget.projectedFen/100.0)} / ¥${"%.2f".format((budget.limitFen?:20_000)/100.0)}");val status=budget.status();Text(listOfNotNull(status.code,status.copyZh).joinToString(" · "));budget.offlineStatus()?.let{Text("${it.code} · ${it.copyZh}")};TextButton(onClick=refresh,modifier=Modifier.testTag("budget_refresh")){Text("刷新预算")}}}}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun FeedbackCard(feedback:PracticeScreenState.Feedback,audioState:com.fireprogram.speakloop.audio.HalfDuplexState,rawAudio:RawAudioUi,retryBusy:Boolean,playing:Boolean,requestCapture:(Boolean)->Unit,viewModel:PracticeViewModel){Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text("短反馈卡",style=MaterialTheme.typography.titleLarge);feedback.referenceText?.let{Text("跟读参考：$it")};Text("转写：${feedback.transcript?:"暂无"}");Text("证据状态：${feedback.evidence}");Text(if(feedback.evidence=="ABSTAINED")"${PracticeErrorCodes.UNSCORED} · ${feedback.explanationZh}" else feedback.explanationZh);feedback.words.forEach{word->Text("${word.word}${word.score?.let{" · $it"}.orEmpty()}${if(word.phones.isEmpty())"" else " · ${word.phones.joinToString()}"}")};feedback.actionZh?.let{Text("本轮动作：$it")};if(rawAudio.available){if(BuildConfig.RAW_SELF_PLAYBACK_ENABLED){Text("本人原音可用 · 剩余 ${rawAudio.remainingMs/1000} 秒");FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){OutlinedButton(onClick=if(rawAudio.playing)viewModel::stopSelfRecording else viewModel::playRawRecording){Text(if(rawAudio.playing)"停止原音" else "播放本人原音")};Button(enabled=!playing,onClick=viewModel::saveFavorite){Text("收藏原音")}}}else{Text("原音不会即时播放；收藏后可播放。")}}else if(rawAudio.expired)Text("原录音已按隐私设置删除",color=MaterialTheme.colorScheme.error);if(BuildConfig.IS_LOCAL_QA&&feedback.referenceText!=null){Text("设备系统 en-US 示范仅供跟读，不是供应商标准音，也不用于发音评分。",color=MaterialTheme.colorScheme.error);OutlinedButton(enabled=!playing,onClick=viewModel::playLocalReferenceDemo){Text("播放设备参考示范")}};feedback.retryCard?.let{card->Text("剩余 ${card.policy.remaining} 次");if(card.policy.budgetMode==com.fireprogram.speakloop.contract.v1.ScriptedRetryBudgetMode.DEGRADED)Text(if(card.policy.remaining>0)"节省模式：剩余 ${card.policy.remaining} 次" else "节省模式：本卡次数已用完")};val canRetry=feedback.retryCard?.let{it.policy.canRetry&&it.policy.remaining>0}==true&&!playing&&!retryBusy&&audioState is com.fireprogram.speakloop.audio.HalfDuplexState.Idle;FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){OutlinedButton(onClick=viewModel::pausePractice,modifier=Modifier.testTag("practice_pause")){Text("暂停")};if(feedback.retryCard!=null)Button(enabled=canRetry,onClick={requestCapture(true)},modifier=Modifier.testTag("practice_retry").semantics{contentDescription="按冻结参考脚本重说"}){Text(if(retryBusy)"正在开始…" else "脚本重说")};OutlinedButton(enabled=!playing&&!retryBusy,onClick=viewModel::skipFeedback,modifier=Modifier.testTag("practice_skip")){Text("跳过")};Button(enabled=!playing&&!retryBusy,onClick=viewModel::continueAfterFeedback){Text("继续")}};if(feedback.retryCard!=null&&!canRetry)Text("当前正在播放、录音未空闲，或本卡次数已用完。")}}}

@Composable private fun ErrorPanel(error:PracticeScreenState.Error,retry:()->Unit,pair:()->Unit,offline:()->Unit){Card{Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){Text(error.code,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.error);Text(error.copyZh);if(error.code==PracticeErrorCodes.BUDGET_UNKNOWN)Text("${PracticeErrorCodes.OFFLINE} · 当前无法开始云端练习，仍可离线复习。");when(error.primaryAction){PracticeErrorAction.OPEN_SETTINGS->Text("请在系统设置中开启所需权限。");PracticeErrorAction.PAIR->Button(onClick=pair){Text("重新配对")};PracticeErrorAction.RETRY->Button(onClick=retry){Text("重试")};PracticeErrorAction.OFFLINE_HISTORY->Button(onClick=offline){Text("查看离线历史")};PracticeErrorAction.NONE->Unit};if(error.secondaryAction==PracticeErrorAction.OFFLINE_HISTORY)TextButton(onClick=offline){Text("离线复习")}}}}

@Composable private fun FinishedPanel(value:FinishedPracticeUi?){Text("本次练习总结",style=MaterialTheme.typography.titleLarge);if(value==null){Text("正在生成本地总结…");return};val s=value.summary;Text("活动时长 ${s.activePracticeMs/1000} 秒 · 有效轮数 ${s.confirmedTurns}");Text("E2 ${s.e2Count} · 弃权 ${s.abstainedCount} · 跳过 ${s.skippedCount}");Text(if(s.completed15Min)"已完成 15 分钟" else "提前结束，未完成 15 分钟");Text(when(value.persisted){true->"总结已原子保存到本机加密历史";false->"${PracticeErrorCodes.LOCAL_SAVE} · ${PracticeContractCopy.SAFE_SAVE_FAILURE}";null->"正在安全保存…"})}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ReminderPanel(viewModel: ReminderViewModel, requestNotification: () -> Unit) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val c = state.config
    val hour = c.minutesOfDay / 60; val minute = c.minutesOfDay % 60
    Card { Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text("本机练习提醒", style=MaterialTheme.typography.titleMedium)
        Text("默认关闭；仅在本机保存时间和工作日，不会上传或自动开始练习。")
        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) { DayOfWeek.entries.forEach { day -> FilterChip(selected=c.weekdayMask and day.reminderBit()!=0, onClick={viewModel.setDay(day,c.weekdayMask and day.reminderBit()==0)}, label={Text(listOf("一","二","三","四","五","六","日")[day.value-1])}) } }
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(hour.toString().padStart(2,'0'), { it.toIntOrNull()?.let { n -> viewModel.setTime(n,minute) } }, label={Text("时")}, modifier=Modifier.widthIn(min=88.dp,max=140.dp))
            OutlinedTextField(minute.toString().padStart(2,'0'), { it.toIntOrNull()?.let { n -> viewModel.setTime(hour,n) } }, label={Text("分")}, modifier=Modifier.widthIn(min=88.dp,max=140.dp))
            if(c.enabled) OutlinedButton(onClick=viewModel::disable){Text("关闭")} else Button(onClick=requestNotification){Text("启用")}
        }
        if(state.notificationDenied) { Text("通知权限未授予，提醒未安排；可在系统设置中重新开启通知后再启用。", color=MaterialTheme.colorScheme.error); TextButton(onClick={ context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }) { Text("打开系统通知设置") } }
        if(state.configurationInvalid) Text("请至少选择一个工作日并填写有效时间后再启用。", color=MaterialTheme.colorScheme.error)
        if(state.schedulingFailed) Text("本机闹钟未能安排，提醒已关闭；请稍后重试。", color=MaterialTheme.colorScheme.error)
    } }
}

@Composable private fun WeeklyPanel(viewModel:WeeklyAssessmentViewModel,practiceReady:Boolean,onStart:()->Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val trend by viewModel.trend.collectAsStateWithLifecycle()
    Card { Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text("每周美音测评",style=MaterialTheme.typography.titleMedium)
        when(state) {
            WeeklyScreenState.Home -> { Text("连续 3 分钟：1 分钟朗读 + 2 分钟自由表达。中断即作废，不会实时纠错。"); Button(enabled=practiceReady,onClick=onStart){Text("开始周测")}; if(!practiceReady)Text("请先完成配对并结束当前练习会话后再开始周测。") }
            WeeklyScreenState.Preparing -> Text("正在准备前台采音…")
            is WeeklyScreenState.Reading -> { val s=state as WeeklyScreenState.Reading; Text("朗读第 ${s.chunk}/5 段 · ${s.text}"); Text("已采 ${s.capturedFrames}/1800 帧") }
            is WeeklyScreenState.Free -> { val s=state as WeeklyScreenState.Free; Text("自由表达第 ${s.chunk}/10 段 · ${s.prompt}"); Text("已采 ${s.capturedFrames}/1800 帧") }
            WeeklyScreenState.Finalizing -> Text("采集完成，正在核验结果…")
            is WeeklyScreenState.Valid -> { val e=(state as WeeklyScreenState.Valid).evaluation; Text("周测完成：发音 ${e.pronunciationScore} · 流利度 ${e.fluencyScore} · 总分 ${e.totalScore}") }
            WeeklyScreenState.Abstained -> Text("本地 QA 不生成评分或趋势。")
            is WeeklyScreenState.Invalid -> Text("周测无效：${(state as WeeklyScreenState.Invalid).reason}；请从头重新开始。",color=MaterialTheme.colorScheme.error)
        }
        if(trend.isNotEmpty()) { Text("离线周测趋势（仅同评分版本可比较）"); trend.takeLast(4).forEach { p -> Text("发音 ${p.pronunciation} · 流利度 ${p.fluency} · 总分 ${p.score} · ${p.fingerprint.providerId}/${p.fingerprint.modelMajor}/${p.fingerprint.parameterVersion}" + if(p.baselineStart) " · 新基线" else "") } }
    } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun OfflineHistory(viewModel: PracticeViewModel) {
    val rows by viewModel.historySummaries.collectAsStateWithLifecycle(initialValue = emptyList())
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var deletion by remember { mutableStateOf<(() -> Unit)?>(null) }
    if(detail!=null) { HistoryDetail(viewModel,detail!!,{detail=null}); return }
    Text("历史记录（仅本机加密保存）", style=MaterialTheme.typography.titleLarge)
    Text("删除不可撤销且无云端副本。")
    Button(onClick={deletion={viewModel.deleteAllHistory()}},modifier=Modifier.testTag("history_delete")) { Text("删除全部学习数据") }
    if(rows.isEmpty()) Text("暂无练习记录")
    rows.forEach { row -> when(row) {
        is com.fireprogram.speakloop.data.local.HistoryRead.Available -> Card { Column(Modifier.padding(12.dp)) { Text(if (row.value.kind == com.fireprogram.speakloop.data.local.HistoryKind.WEEKLY) "每周测评" else "练习会话"); Text("${row.value.startedAtMs} · 状态 ${row.value.lifecycleState}"); FlowRow { TextButton(onClick={detail=row.value.id}){Text("查看")}; TextButton(onClick={deletion={viewModel.deleteHistorySession(row.value.id)}}){Text("删除")}; if(row.value.deleteState==com.fireprogram.speakloop.data.local.HistoryState.DELETE_FAILED) TextButton(onClick={viewModel.deleteHistorySession(row.value.id)}){Text("重试删除")}} } }
        is com.fireprogram.speakloop.data.local.HistoryRead.StorageUnavailable -> Text("一条历史无法解密，未被删除", color=MaterialTheme.colorScheme.error)
    } }
    if(deletion!=null) AlertDialog(onDismissRequest={deletion=null}, title={Text("确认不可撤销删除？")}, text={Text("删除后无法恢复，且不会影响云端数据。")}, confirmButton={TextButton(onClick={deletion?.invoke();deletion=null}){Text("确认删除")}}, dismissButton={TextButton(onClick={deletion=null}){Text("取消")}})
}

/** Deterministic accessibility surface used by the 200% font instrumentation contract. */
@Composable
internal fun Gate3AccessibilityFixture() {
    val viewModel=remember { PracticeViewModel() }
    val retryCard=remember { RetryCard("accessibility-card","I enjoy visiting the park",1,1,com.fireprogram.speakloop.contract.v1.ScriptedRetryPolicy("accessibility-card",com.fireprogram.speakloop.contract.v1.ScriptedRetryBudgetMode.NORMAL,3,0,3,null,true)) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("practice_scroll").padding(24.dp),
        verticalArrangement=Arrangement.spacedBy(16.dp),
    ) {
        OnboardingPanel(OnboardingUiState.Required,{})
        BudgetPanel(BudgetUiState(month="2026-08",projectedFen=1_000,limitFen=20_000,mode=BudgetModeUi.NORMAL,canStartCloud=true),{})
        HomeTopicPanel(HomeTopicUiState(),true,{},{},{},{})
        FeedbackCard(PracticeScreenState.Feedback("ABSTAINED",retryCard=retryCard),com.fireprogram.speakloop.audio.HalfDuplexState.Idle,RawAudioUi(),false,false,{},viewModel)
        OfflineHistory(viewModel)
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun HistoryDetail(viewModel: PracticeViewModel,id:String,back:()->Unit){
    val turns by viewModel.historyTurns(id).collectAsStateWithLifecycle(initialValue=emptyList())
    val favorites by viewModel.historyFavorites(id).collectAsStateWithLifecycle(initialValue=emptyList())
    val audioState by viewModel.audioState.collectAsStateWithLifecycle()
    val activeFavoriteId by viewModel.activeFavoriteId.collectAsStateWithLifecycle()
    var deleteFavoriteId by remember { mutableStateOf<String?>(null) }
    TextButton(onClick=back){Text("返回历史")}; Text("会话详情",style=MaterialTheme.typography.titleLarge)
    turns.forEach { row -> when(row) {
        is com.fireprogram.speakloop.data.local.HistoryRead.Available -> Card { Column(Modifier.padding(12.dp)) {
            Text("第 ${row.value.sequence} 轮"); Text("转写：${row.value.transcript.orEmpty()}"); Text("反馈：${row.value.feedback.orEmpty()}")
            row.value.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
        } }
        is com.fireprogram.speakloop.data.local.HistoryRead.StorageUnavailable -> Text("一轮内容不可读取",color=MaterialTheme.colorScheme.error)
    } }
    favorites.forEach { row -> if(row is com.fireprogram.speakloop.data.local.HistoryRead.Available) FlowRow {
        Text("收藏 ${row.value.state}"); if(row.value.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_READY) { val playingThis=activeFavoriteId==row.value.id && (audioState as? com.fireprogram.speakloop.audio.HalfDuplexState.Playing)?.source==com.fireprogram.speakloop.audio.HalfDuplexState.Source.FAVORITE; val anotherPlaying=audioState is com.fireprogram.speakloop.audio.HalfDuplexState.Playing && !playingThis; TextButton(enabled=!anotherPlaying,onClick=if(playingThis) { { viewModel.stopPlayingFavorite(row.value.id) } } else { { viewModel.playFavorite(row.value.id) } }) { Text(if(playingThis) "停止" else "播放") } }; TextButton(onClick={deleteFavoriteId=row.value.id}) { Text("删除") }; if(row.value.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_DELETE_FAILED) TextButton(onClick={viewModel.deleteHistoryFavorite(row.value.id)}) { Text("重试删除") }
    } }
    deleteFavoriteId?.let { favoriteId -> AlertDialog(onDismissRequest={deleteFavoriteId=null}, title={Text("确认删除收藏？")}, text={Text("删除不可撤销。")}, confirmButton={TextButton(onClick={viewModel.deleteHistoryFavorite(favoriteId);deleteFavoriteId=null}){Text("确认删除")}}, dismissButton={TextButton(onClick={deleteFavoriteId=null}){Text("取消")}}) }
}
