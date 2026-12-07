package com.bettermifitness.sync.ui.sync

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.SleepSessionRecord
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.health.MiSleepAppendResult
import com.bettermifitness.sync.health.MiSleepDailyMergeResult
import com.bettermifitness.sync.health.MI_DAILY_MERGE_TEST_DAY
import com.bettermifitness.sync.health.MI_LIVE_DAILY_MERGE_PILOT
import com.bettermifitness.sync.health.MiSleepPreviewMatch
import com.bettermifitness.sync.health.MiSleepReportPreview
import com.bettermifitness.sync.health.MiSleepReportState
import com.bettermifitness.sync.health.SleepPreviewWindow
import com.bettermifitness.sync.health.MiSleepPilotResult
import com.bettermifitness.sync.health.PixelSleepSession
import com.bettermifitness.sync.health.cnSleepProtocol
import com.bettermifitness.sync.health.runMiSleepPilot
import com.bettermifitness.sync.health.PixelSleepArchive
import com.bettermifitness.sync.health.miSleepCnDayStart
import com.bettermifitness.sync.health.sleepDayToPickerMillis
import com.bettermifitness.sync.health.pickerMillisToSleepDay
import com.bettermifitness.sync.health.planMiSleepPilot
import com.bettermifitness.sync.health.readPixelSleepHistory
import com.bettermifitness.sync.sync.SleepOverwriteOutcome
import com.bettermifitness.sync.sync.SleepWritebackEnv
import com.bettermifitness.sync.sync.SyncLogEntry
import com.bettermifitness.sync.sync.SyncLogStore
import com.bettermifitness.sync.sync.runSleepOverwriteDay
import org.koin.compose.koinInject
import kotlin.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.mifitness.miclient.api.MiApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal actual val pixelSleepSyncAvailable: Boolean = true

@Composable
internal actual fun PixelSleepPreview(enabled: Boolean, session: MiSessionManager?) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val zh = Locale.getDefault().language == "zh"
    fun label(chinese: String, english: String) = if (zh) chinese else english
    val permission = remember { HealthPermission.getReadPermission(SleepSessionRecord::class) }
    val historyPermission = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
    var historyPrompted by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<List<String>>(emptyList()) }
    var savedSessions by remember { mutableStateOf<List<PixelSleepSession>>(emptyList()) }
    LaunchedEffect(context) {
        try {
            savedSessions = PixelSleepArchive.load(context)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            details = listOf(label("无法打开本机睡眠归档。", "The local sleep archive could not be opened."))
        }
    }
    val deniedMessage = label("未授予睡眠读取权限。", "Sleep read permission was not granted.")

    suspend fun loadPreview() {
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        if (permission !in granted) {
            details = listOf(deniedMessage)
            return
        }
        val incoming = readPixelSleepHistory(client)
        val saved = try {
            PixelSleepArchive.merge(context, incoming)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            details = listOf(label("睡眠已读取，但本机归档失败。", "Sleep was read, but saving the archive failed."))
            return
        }
        savedSessions = saved
        val summary = label(
            "本次读到 ${incoming.size} 条，已在本机归档 ${saved.size} 条。",
            "Read ${incoming.size} sessions; ${saved.size} saved on this device.",
        )
        val oldest = saved.minByOrNull { it.startMs }?.let {
            val from = formatSleepTime(it.startMs, it.startOffsetSeconds)
            label("最早记录：$from", "Oldest saved: $from")
        }
        val limited = if (historyPermission !in granted) {
            label("本次只读取了系统默认允许的范围。", "This read used Health Connect’s default access window.")
        } else null
        details = listOfNotNull(summary, oldest, limited) + saved.take(3).map { session ->
            val from = formatSleepTime(session.startMs, session.startOffsetSeconds)
            val until = formatSleepTime(session.endMs, session.endOffsetSeconds)
            label("$from 至 $until · ${session.stages.size} 个睡眠分段", "$from to $until · ${session.stages.size} stages")
        }
    }

    suspend fun loadSafely() {
        try {
            loadPreview()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            details = listOf(deniedMessage)
        } catch (_: Exception) {
            details = listOf(label("读取睡眠失败，请稍后重试。", "Sleep read failed. Try again."))
        } finally {
            busy = false
        }
    }
    val launcher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        scope.launch { loadSafely() }
    }

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label("Pixel Watch 睡眠预览", "Pixel Watch sleep preview"), style = MaterialTheme.typography.titleSmall)
            Text(
                label("读取 Health Connect 允许访问的全部历史并加密存本机。", "Reads all authorized history and stores it encrypted on this device."),
                style = MaterialTheme.typography.bodySmall,
            )
            details.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            TextButton(
                enabled = enabled && !busy,
                onClick = {
                    busy = true
                    details = emptyList()
                    scope.launch {
                        try {
                            if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
                                details = listOf(label("Health Connect 不可用。", "Health Connect is unavailable."))
                                busy = false
                            } else {
                                val client = HealthConnectClient.getOrCreate(context)
                                val granted = client.permissionController.getGrantedPermissions()
                                val supportsHistory = client.features.getFeatureStatus(
                                    HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY,
                                ) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
                                val requested = buildSet {
                                    // Providers may require an existing type grant when requesting history alone.
                                    if (permission !in granted) add(permission)
                                    if (supportsHistory && historyPermission !in granted && !historyPrompted) {
                                        add(historyPermission)
                                    }
                                }
                                if (requested.isEmpty()) {
                                    loadSafely()
                                } else {
                                    if (historyPermission in requested) historyPrompted = true
                                    launcher.launch(requested)
                                }
                            }
                        } catch (e: CancellationException) {
                            busy = false
                            throw e
                        } catch (_: Exception) {
                            details = listOf(label("无法打开 Health Connect。", "Could not open Health Connect."))
                            busy = false
                        }
                    }
                },
            ) {
                Text(if (busy) label("读取中…", "Reading…") else label("读取并保存历史", "Read and save history"))
            }
            if (session != null && savedSessions.isNotEmpty()) {
                MiSleepWriteback(session, savedSessions, enabled && !busy, zh)
            }
        }
    }
}

private fun formatSleepTime(epochMillis: Long, offsetSeconds: Int?): String {
    val zone = offsetSeconds?.let(ZoneOffset::ofTotalSeconds) ?: ZoneId.systemDefault()
    return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX")
        .withZone(zone)
        .format(Instant.ofEpochMilli(epochMillis))
}


private enum class SleepWriteAction { PREVIEW, PILOT, APPEND, DAILY_TEST, DAILY_CHECK, CONFIRM_DISPLAY, BACKFILL, OVERWRITE }

@Composable
private fun MiSleepWriteback(
    session: MiSessionManager,
    saved: List<PixelSleepSession>,
    enabled: Boolean,
    zh: Boolean,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val writebackEnv = koinInject<SleepWritebackEnv>()
    val syncLogStore = koinInject<SyncLogStore>()
    fun label(cn: String, en: String) = if (zh) cn else en
    val days = remember(saved) { saved.map { miSleepCnDayStart(it.endMs / 1_000) }.distinct().sortedDescending() }
    val plans = remember(saved, days) {
        val byDay = saved.groupBy { miSleepCnDayStart(it.endMs / 1_000) }
        days.mapNotNull { day -> planMiSleepPilot(day, byDay.getValue(day)) }
    }
    var chosenDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val selectedDay = chosenDay?.takeIf { it in days } ?: plans.firstOrNull()?.dayStartSeconds ?: days.firstOrNull()
    val selected = plans.firstOrNull { it.dayStartSeconds == selectedDay }
    var calendarOpen by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var reportPreview by remember(selectedDay) { mutableStateOf<MiSleepReportPreview?>(null) }
    var dialog by remember { mutableStateOf<SleepWriteAction?>(null) }
    var checkedAccount by remember(session) { mutableStateOf<String?>(null) }
    var hasReservation by remember { mutableStateOf(false) }
    var unlockedAccount by remember(session) { mutableStateOf<String?>(null) }
    val activeAccount = if (session.isActive) session.api.dataClient().accountId else null

    LaunchedEffect(activeAccount) {
        try {
            unlockedAccount = activeAccount?.takeIf { PixelSleepArchive.confirmedPilot(context, it) }
            val sinceDay = miSleepCnDayStart(Instant.now().epochSecond) - 14 * 86_400L
            hasReservation = activeAccount?.let {
                PixelSleepArchive.hasPilotReservation(context, it, sinceDay)
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unlockedAccount = null
            hasReservation = false
        }
    }

    fun date(day: Long): String =
        Instant.ofEpochMilli(sleepDayToPickerMillis(day)).atOffset(ZoneOffset.UTC).toLocalDate().toString()

    fun execute(action: SleepWriteAction) {
        working = true
        reportPreview = null
        scope.launch {
            try {
                if (!session.ensureActive()) {
                    message = label("请先登录小米账号。", "Sign in to Xiaomi first.")
                    return@launch
                }
                val client = session.api.dataClient()
                val account = client.accountId
                if (client.healthHost != "hlth.io.mi.com" || account.isBlank()) {
                    message = label("睡眠回写仅支持中国区小米账号。", "Sleep upload requires a Xiaomi China-region session.")
                    return@launch
                }
                if (action == SleepWriteAction.PREVIEW) {
                    val plan = selected ?: return@launch
                    message = label("正在读取原日报和会话…", "Reading the existing report and sessions…")
                    val snapshot = cnSleepProtocol(client, readOnly = true).previewDailyMerge(plan)
                    check(session.isActive && session.api.dataClient() === client)
                    reportPreview = snapshot
                    message = null
                    return@launch
                }
                if (action == SleepWriteAction.DAILY_CHECK) {
                    if (!MI_LIVE_DAILY_MERGE_PILOT) return@launch
                    val plan = plans.firstOrNull { it.dayStartSeconds == MI_DAILY_MERGE_TEST_DAY } ?: return@launch
                    val result = cnSleepProtocol(client, readOnly = true).checkDailyTest(plan)
                    check(session.isActive && session.api.dataClient() === client)
                    message = label("只读检查：", "Read-only check: ") + result
                    return@launch
                }
                if (action == SleepWriteAction.DAILY_TEST) {
                    if (!MI_LIVE_DAILY_MERGE_PILOT) return@launch
                    val plan = selected ?: return@launch
                    message = label("正在核对测试日并备份原日报…", "Checking the test day and backing up the original…")
                    message = when (cnSleepProtocol(client).replaceDailyForTest(
                        plan,
                        saveOnce = { original, candidate ->
                            PixelSleepArchive.saveDailyTestBackup(context, account, plan.dayStartSeconds, original, candidate)
                        },
                        assertSameAccount = { check(session.isActive && session.api.dataClient() === client) },
                    )) {
                        MiSleepDailyMergeResult.VERIFIED -> label(
                            "已回查确认更新后的日报，原始会话未变。请在小米运动健康核对分期和原录音。",
                            "Updated report verified; raw sessions unchanged. Check stages and recordings in Mi Fitness.",
                        )
                        MiSleepDailyMergeResult.NOT_APPLICABLE -> label(
                            "原日报或 Pixel 会话不符合这次单日测试的条件，已跳过。",
                            "The original report or Pixel session did not match this one-day test. Skipped.",
                        )
                        MiSleepDailyMergeResult.BACKUP_EXISTS -> label(
                            "本机已有该日测试备份，为避免重复写入，已停止。",
                            "A backup already exists for this test day. Stopped to avoid repeating the write.",
                        )
                        MiSleepDailyMergeResult.CHANGED -> label(
                            "核对时云端数据变化，未提交。原始快照已保存在本机。",
                            "Cloud data changed during the check; nothing was submitted. Snapshot retained on device.",
                        )
                        MiSleepDailyMergeResult.UNCONFIRMED -> label(
                            "未能回查确认更新，已停止。请先查小米运动健康，不要重复提交。",
                            "Could not confirm the update. Check Mi Fitness before taking further action.",
                        )
                    }
                    return@launch
                }
                if (action == SleepWriteAction.CONFIRM_DISPLAY) {
                    check(account == checkedAccount || hasReservation)
                    PixelSleepArchive.confirmPilot(context, account)
                    unlockedAccount = account
                    message = label("历史补推已解锁。", "Historical backfill is unlocked.")
                    return@launch
                }
                if (action == SleepWriteAction.OVERWRITE) {
                    val plan = selected ?: return@launch
                    val daySessions = saved.filter { miSleepCnDayStart(it.endMs / 1_000) == plan.dayStartSeconds }
                    message = label("正在按安全流程覆盖 ${date(plan.dayStartSeconds)}…", "Overwriting ${date(plan.dayStartSeconds)} with the safety flow…")
                    val result = runSleepOverwriteDay(writebackEnv, plan, daySessions)
                    message = result.summaryText()
                    try {
                        syncLogStore.append(
                            SyncLogEntry(
                                timestampIso = Clock.System.now().toString(),
                                trigger = "overwrite",
                                outcome = if (result.outcome == SleepOverwriteOutcome.VERIFIED || result.outcome == SleepOverwriteOutcome.ALREADY_DONE) "success" else "failed",
                                normalItems = emptyList(),
                                writeback = null,
                                summary = result.summaryText(),
                            ),
                        )
                    } catch (_: Exception) {
                        // Logging never affects the overwrite.
                    }
                    return@launch
                }
                val batch = action == SleepWriteAction.BACKFILL
                if (batch && !PixelSleepArchive.confirmedPilot(context, account)) {
                    message = label("先写入一个睡眠日，并确认它出现在小米运动健康里。", "Verify one sleep day in Mi Fitness first.")
                    return@launch
                }
                val targets = if (batch) plans.asReversed() else listOfNotNull(selected)
                val cloud = cnSleepProtocol(client)
                val ledger = PixelSleepArchive.pilotLedger(context, account)
                if (action == SleepWriteAction.APPEND) {
                    val plan = selected ?: return@launch
                    message = label("正在核对手机原日报…", "Checking the existing daily report…")
                    message = when (cloud.appendKeepingDaily(plan, ledger)) {
                        MiSleepAppendResult.VERIFIED -> label(
                            "已回查到新增会话，原日报未变。小米页面是否同时显示，仍以页面为准。",
                            "The new session is in Xiaomi Cloud and the original report is unchanged. Mi Fitness may display it differently.",
                        )
                        MiSleepAppendResult.ALREADY_PRESENT -> label(
                            "已找到相同的 Pixel 导入会话，未重复发送。",
                            "The matching Pixel import already exists; nothing was resent.",
                        )
                        MiSleepAppendResult.NO_EXISTING_REPORT -> label(
                            "这一天没有可核对的原日报。请选用「回写一晚」。",
                            "This day has no existing report to preserve. Use Upload one sleep day.",
                        )
                        MiSleepAppendResult.CONFLICT -> label(
                            "发现同一结束时间的旧导入或来源不明的记录，已保留原记录。",
                            "A legacy or unlabelled entry has the same end time. It was left untouched.",
                        )
                        MiSleepAppendResult.UNCONFIRMED -> label(
                            "没能确认新会话与原日报同时保留，已停止。再次操作会先回查。",
                            "Could not confirm both the new session and the original report. A retry checks first.",
                        )
                    }
                    return@launch
                }
                var added = 0
                var skipped = 0
                for ((index, plan) in targets.withIndex()) {
                    check(session.isActive && session.api.dataClient() === client) { "Sleep account changed" }
                    val date = date(plan.dayStartSeconds)
                    message = label("正在核对 $date（${index + 1}/${targets.size}）…", "Checking $date (${index + 1}/${targets.size})…")
                    when (runMiSleepPilot(plan, cloud, ledger)) {
                        MiSleepPilotResult.VERIFIED, MiSleepPilotResult.ALREADY_PRESENT -> {
                            if (!batch) {
                                checkedAccount = account
                                message = label(
                                    "$date 已在小米云回查匹配。请在小米运动健康查看这一天。",
                                    "$date matched in Xiaomi Cloud. Check that day in Mi Fitness.",
                                )
                            } else added++
                        }
                        MiSleepPilotResult.CONFLICT -> {
                            skipped++
                            if (!batch) message = label(
                                "$date 云端已有不同的睡眠记录，已保留原记录。",
                                "$date already contains different sleep data. It was left untouched.",
                            )
                        }
                        MiSleepPilotResult.UNCONFIRMED -> {
                            message = label(
                                "$date 尚未回查确认，已停止，重试只核对该日，不会重复发送。",
                                "$date has not been verified. Stopped; retrying checks that day without resending it.",
                            )
                            return@launch
                        }
                    }
                    if (batch && index != targets.lastIndex) delay(1_000)
                }
                if (batch) message = label(
                    "补推完成：已核对匹配 $added 天，保留云端原记录 $skipped 天。",
                    "Backfill finished: $added days matched, $skipped left unchanged.",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: MiApiException.AuthExpired) {
                message = label("小米登录已失效，请重新登录。归档仍在本机。", "Sign in to Xiaomi again. The local archive is intact.")
            } catch (_: MiApiException.RateLimited) {
                message = label("小米云限流，已停止。请稍后重试。", "Xiaomi rate-limited the requests. Try again later.")
            } catch (_: Exception) {
                message = label(
                    "小米云未确认结果，已停止。归档仍在本机，重试会先回查。",
                    "The result could not be verified. The archive is intact; retrying checks the cloud first.",
                )
            } finally {
                working = false
            }
        }
    }

    Text(
        label("本机 ${days.size} 个睡眠日，${plans.size} 个符合回写条件。", "${plans.size} of ${days.size} archived sleep days can be uploaded."),
        style = MaterialTheme.typography.bodySmall,
    )
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (selectedDay != null) {
        val displayDate = date(selectedDay)
        TextButton(enabled = enabled && !working, onClick = { calendarOpen = true }) {
            Text(label("选择日期 · $displayDate", "Choose date · $displayDate"))
        }
        if (selected == null) Text(
            label("这天有归档，但不符合回写条件。", "This date is archived but not eligible for upload."),
            style = MaterialTheme.typography.bodySmall,
        )
        if (calendarOpen) SleepArchiveDateDialog(days, selectedDay, zh, onDismiss = { calendarOpen = false }) {
            chosenDay = it
            message = null
            calendarOpen = false
        }
    }
    TextButton(enabled = enabled && !working && selected != null, onClick = { execute(SleepWriteAction.PREVIEW) }) {
        Text(label("预览日报合并（只读）", "Preview report merge (read only)"))
    }
    reportPreview?.let { SleepReportComparison(preview = it, zh = zh) }
    TextButton(enabled = enabled && !working && selected != null, onClick = { dialog = SleepWriteAction.PILOT }) {
        Text(label("回写一晚", "Upload one sleep day"))
    }
    TextButton(enabled = enabled && !working && selected != null, onClick = { dialog = SleepWriteAction.APPEND }) {
        Text(label("试追加一晚（保留原日报）", "Try adding one sleep session day"))
    }
    TextButton(enabled = enabled && !working && selected != null, onClick = { dialog = SleepWriteAction.OVERWRITE }) {
        Text(label("覆盖重写这一天（删旧数据）", "Overwrite this day (deletes old data)"))
    }
    if (MI_LIVE_DAILY_MERGE_PILOT && plans.any { it.dayStartSeconds == MI_DAILY_MERGE_TEST_DAY }) {
        TextButton(enabled = enabled && !working, onClick = { execute(SleepWriteAction.DAILY_CHECK) }) {
            Text(label("检查测试日合并条件（只读）", "Check test-day merge conditions (read only)"))
        }
    }
    if (MI_LIVE_DAILY_MERGE_PILOT && selected?.dayStartSeconds == MI_DAILY_MERGE_TEST_DAY) {
        TextButton(enabled = enabled && !working, onClick = { dialog = SleepWriteAction.DAILY_TEST }) {
            Text(label("仅测试合并选定日报", "Test merge for the selected daily report"))
        }
    }
    if ((checkedAccount != null && checkedAccount == activeAccount || hasReservation) && unlockedAccount != activeAccount) {
        TextButton(enabled = enabled && !working, onClick = { dialog = SleepWriteAction.CONFIRM_DISPLAY }) {
            Text(label("我已在小米运动健康看到", "I can see it in Mi Fitness"))
        }
    }
    if (unlockedAccount != null && unlockedAccount == activeAccount) {
        TextButton(enabled = enabled && !working && plans.isNotEmpty(), onClick = { dialog = SleepWriteAction.BACKFILL }) {
            Text(label("补推历史睡眠", "Backfill sleep history"))
        }
    }

    dialog?.let { action ->
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(when (action) {
                SleepWriteAction.PREVIEW -> label("预览日报", "Preview report")
                SleepWriteAction.PILOT -> label("回写 ${selectedDay?.let { date(it) }.orEmpty()}？", "Upload ${selectedDay?.let { date(it) }.orEmpty()}?")
                SleepWriteAction.APPEND -> label("试追加睡眠会话？", "Try appending sleep sessions?")
                SleepWriteAction.DAILY_CHECK -> label("检查合并条件", "Check merge conditions")
                SleepWriteAction.DAILY_TEST -> label("更新测试日的原日报？", "Update the original test-day report?")
                SleepWriteAction.CONFIRM_DISPLAY -> label("确认 App 中已显示？", "Confirm it is visible in the app?")
                SleepWriteAction.BACKFILL -> label("补推 ${plans.size} 个睡眠日？", "Backfill ${plans.size} sleep days?")
                SleepWriteAction.OVERWRITE -> label("覆盖重写 ${selectedDay?.let { date(it) }.orEmpty()}？", "Overwrite ${selectedDay?.let { date(it) }.orEmpty()}?")
            }) },
            text = { Text(when (action) {
                SleepWriteAction.PREVIEW -> label("只读取所选日期。", "Only reads the selected date.")
                SleepWriteAction.PILOT -> label("只把这一天的 Fitbit 睡眠分段和日报发送到当前小米账号。有不同的云端记录就跳过。", "Sends only that day’s Fitbit sleep sessions and summary to the current Xiaomi account. Existing different records are skipped.")
                SleepWriteAction.APPEND -> label(
                    "这次只发送所选日期的 Pixel 睡眠会话，不提交或替换小米原有日报。小米是否显示新增来源仍待验证。",
                    "Sends only the selected day's Pixel sleep sessions. This app does not write or replace the existing daily report. Mi Fitness display is unverified.",
                )
                SleepWriteAction.DAILY_CHECK -> label("只读取测试日。", "Reads only the test day.")
                SleepWriteAction.DAILY_TEST -> label(
                    "先在本机加密备份日报，再尝试更新当天的时段和分期，不重传原始会话。录音关联可能丢失，日报备份不能恢复录音。",
                    "Backs up the report locally before updating this day's times and stages. No raw session upload. Recordings may be disconnected; the backup cannot restore audio.",
                )
                SleepWriteAction.CONFIRM_DISPLAY -> label("确认日期和睡眠分段都正常，再开启历史补推。", "Check the date and sleep stages before enabling historical backfill.")
                SleepWriteAction.BACKFILL -> label("逐日核对后上传。处理时请留在此页；重开后可以从已核对的天数继续。", "Checks and uploads one day at a time. Stay on this screen; you can resume later without repeating verified days.")
                SleepWriteAction.OVERWRITE -> label(
                    "先删掉小米云上这一天的旧睡眠原始行、日报和心率行（墓碑标记），确认旧行失效后，再用 Health Connect 里这一天的 Pixel 睡眠和心率重写（S4 来源）。只动这一天，不批量。墓碑机制尚未在真机上验证过：删不掉旧行时会停住、不写新数据；第一次用请先核对小米运动健康。",
                    "Deletes this day's old sleep rows, daily report and heart-rate rows from Xiaomi Cloud (tombstone), confirms they are gone, then rewrites the day from Health Connect Pixel data (S4 source). Only this day; never bulk. The tombstone mechanism is not yet proven on a real device: if the old rows cannot be removed it stops without writing. Check Mi Fitness after the first use.",
                )
            }) },
            confirmButton = { TextButton(onClick = { dialog = null; execute(action) }) { Text(label("确认", "Confirm")) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(label("取消", "Cancel")) } },
        )
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepArchiveDateDialog(
    archivedDays: List<Long>,
    selectedDay: Long,
    zh: Boolean,
    onDismiss: () -> Unit,
    onDate: (Long) -> Unit,
) {
    val allowed = remember(archivedDays) { archivedDays.map(::sleepDayToPickerMillis).toSet() }
    fun year(millis: Long) = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).year
    val yearRange = year(allowed.min())..year(allowed.max())
    val selectable = remember(allowed) {
        val years = allowed.map(::year).toSet()
        object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in allowed
            override fun isSelectableYear(year: Int) = year in years
        }
    }
    val picker = rememberDatePickerState(
        initialSelectedDateMillis = sleepDayToPickerMillis(selectedDay),
        initialDisplayedMonthMillis = sleepDayToPickerMillis(selectedDay),
        yearRange = yearRange,
        selectableDates = selectable,
    )
    val target = picker.selectedDateMillis?.takeIf { it in allowed }
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = target != null, onClick = { target?.let { onDate(pickerMillisToSleepDay(it)) } }) {
                Text(if (zh) "选这一天" else "Select this day")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (zh) "取消" else "Cancel") } },
    ) {
        DatePicker(
            state = picker,
            showModeToggle = false,
            title = {
                Text(
                    if (zh) "选择睡眠日期" else "Choose a sleep date",
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
            },
        )
        Text(
            if (zh) "日历上可点选的日期有本机归档。" else "Selectable dates have locally archived sleep.",
            modifier = Modifier.padding(horizontal = 24.dp),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}


@Composable
private fun SleepReportComparison(preview: MiSleepReportPreview, zh: Boolean) {
    fun label(cn: String, en: String) = if (zh) cn else en
    fun window(value: SleepPreviewWindow): String {
        val clock = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneOffset.ofHours(8))
        return "${clock.format(Instant.ofEpochSecond(value.start))} → ${clock.format(Instant.ofEpochSecond(value.end))}"
    }
    // Keep sub-minute overlaps visible instead of reporting them as zero minutes.
    fun duration(seconds: Long): String = when {
        seconds == 0L -> label("0 分钟", "0 min")
        seconds < 60L -> label("不足 1 分钟", "<1 min")
        else -> label("${seconds / 60} 分钟", "${seconds / 60} min")
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label("日报对照 · 只读", "Report comparison · read only"), style = MaterialTheme.typography.titleSmall)
            Text(label(
                "云端日报 ${preview.dailyReportCount} 份；原始会话 ${preview.rawCloudCount} 条，其中 Pixel 导入 ${preview.bridgeCloudCount} 条。",
                "${preview.dailyReportCount} cloud reports; ${preview.rawCloudCount} raw sessions, including ${preview.bridgeCloudCount} Pixel imports.",
            ))
            when (preview.state) {
                MiSleepReportState.MISSING_REPORT -> Text(label(
                    "这天没有可对照的小米日报。", "There is no existing Xiaomi report for this date.",
                ))
                MiSleepReportState.MULTIPLE_REPORTS -> Text(label(
                    "这天有多份小米日报，无法确认页面采用哪份，暂不计算合并结果。",
                    "Multiple Xiaomi reports were found. No projection is shown because the displayed report is unknown.",
                ))
                MiSleepReportState.UNSUPPORTED -> Text(label(
                    "现有日报的睡眠时间段无法完整识别，暂不计算合并结果。",
                    "The existing report’s windows could not be verified, so no projection is shown.",
                ))
                MiSleepReportState.READY -> {
                    Text(label("原日报时段", "Original report windows"), style = MaterialTheme.typography.titleSmall)
                    preview.originalWindows.forEach { Text(window(it), style = MaterialTheme.typography.bodySmall) }
                    Text(label("Pixel 会话", "Pixel sessions"), style = MaterialTheme.typography.titleSmall)
                    preview.candidates.forEach { item ->
                        val match = when (item.match) {
                            MiSleepPreviewMatch.DISJOINT -> label("无重叠，可独立合并", "No overlap; can be added separately")
                            MiSleepPreviewMatch.SAME_WINDOW -> label("相同时间段，仅对照", "Same window; compare only")
                            MiSleepPreviewMatch.OVERLAPS -> label(
                                "重叠 ${duration(item.overlappingSeconds)}，暂保留原日报",
                                "Overlaps by ${duration(item.overlappingSeconds)}; keep the original report",
                            )
                        }
                        val cloud = if (item.alreadyInCloud) label("已在云端", "in cloud") else label("未匹配到云端导入", "no matching cloud import")
                        Text("${window(item.window)} · $cloud", style = MaterialTheme.typography.bodySmall)
                        Text(match, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(label(
                        "时段覆盖：原日报 ${duration(preview.originalCoverageSeconds)} → 预览 ${duration(preview.projectedCoverageSeconds)}（重叠不重复计，不是睡着时长）。",
                        "Window coverage: ${duration(preview.originalCoverageSeconds)} → ${duration(preview.projectedCoverageSeconds)} (overlap counted once; not time asleep).",
                    ), style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(label(
                "这一页不会写入小米云，也不读取录音。",
                "This screen does not write to Xiaomi Cloud or read audio.",
            ), style = MaterialTheme.typography.bodySmall)
        }
    }
}
