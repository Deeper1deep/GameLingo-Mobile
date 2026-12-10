package com.gamelingo.mobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gamelingo.mobile.R
import com.gamelingo.mobile.core.capture.CaptureHealth
import com.gamelingo.mobile.core.session.TranslationSessionBus
import com.gamelingo.mobile.core.timing.PipelineTiming
import com.gamelingo.mobile.ui.components.GlButton
import com.gamelingo.mobile.ui.components.GlButtonStyle
import com.gamelingo.mobile.ui.components.GlCard
import com.gamelingo.mobile.ui.components.HintText
import com.gamelingo.mobile.ui.components.InfoRow
import com.gamelingo.mobile.ui.components.SectionHeader
import com.gamelingo.mobile.ui.theme.GlColors
import com.gamelingo.mobile.ui.theme.GlSpacing
import kotlinx.coroutines.delay

/**
 * Live diagnostics: what the capture and translation pipeline is actually
 * doing right now. Reads the always-on liveness record ([CaptureHealth]),
 * the worker status stream and the last end-to-end timing; refreshes every
 * second while visible. Answers "is it stuck, and where" without a logcat.
 */
@Composable
fun DiagnosticsScreen(liveClock: Boolean = true) {
    val workerStatus by TranslationSessionBus.workerStatus.collectAsStateWithLifecycle()
    val lateResults by TranslationSessionBus.lateResults.collectAsStateWithLifecycle()
    val lateShown by TranslationSessionBus.lateShown.collectAsStateWithLifecycle()
    val confReadings by TranslationSessionBus.confidenceReadings.collectAsStateWithLifecycle()
    val confKnown by TranslationSessionBus.confidenceKnown.collectAsStateWithLifecycle()
    val unstableRejected by TranslationSessionBus.unstableRejected.collectAsStateWithLifecycle()
    val sessionState by TranslationSessionBus.state.collectAsStateWithLifecycle()

    // Snapshot + clock tick: ages re-render once per second while visible.
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    androidx.compose.runtime.LaunchedEffect(liveClock) {
        while (liveClock) {
            delay(1_000)
            tick = System.currentTimeMillis()
        }
    }
    val snapshot = CaptureHealth.snapshot()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(GlSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(GlSpacing.md),
    ) {
        Text(
            text = stringResource(R.string.nav_diagnostics),
            style = MaterialTheme.typography.headlineMedium,
            color = GlColors.TextPrimary,
        )

        SectionHeader(stringResource(R.string.diag_section_capture))
        GlCard {
            InfoRow(
                label = stringResource(R.string.diag_session_state),
                value = sessionState.name,
            )
            InfoRow(
                label = stringResource(R.string.diag_last_frame),
                value = ago(snapshot.lastFrameAcquiredAt, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_ocr),
                value = ago(snapshot.lastOcrRunAt, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_ocr_skipped),
                value = ago(snapshot.lastOcrSkippedAt, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_line),
                value = ago(snapshot.lastLinePublishedAt, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_rebuild),
                value = ago(snapshot.lastDisplayRebuildAt, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_stop),
                value = stopReasonText(snapshot.lastStopReason, snapshot.lastStopAt, tick),
            )
        }

        SectionHeader(stringResource(R.string.diag_section_worker))
        GlCard {
            InfoRow(
                label = stringResource(R.string.diag_worker_state),
                value = workerStatus.state.name,
            )
            InfoRow(
                label = stringResource(R.string.diag_queue_depth),
                value = workerStatus.queueDepth.toString(),
            )
            InfoRow(
                label = stringResource(R.string.diag_recovery_count),
                value = workerStatus.recoveryCount.toString(),
            )
            InfoRow(
                label = stringResource(R.string.diag_last_success),
                value = ago(workerStatus.lastSuccessAtMillis, tick),
            )
            InfoRow(
                label = stringResource(R.string.diag_cooldown),
                value = if (workerStatus.cooldownUntilMillis == Long.MAX_VALUE) {
                    stringResource(R.string.diag_cooldown_blocked)
                } else if (workerStatus.cooldownUntilMillis > tick) {
                    stringResource(
                        R.string.diag_cooldown_fmt,
                        ((workerStatus.cooldownUntilMillis - tick) / 1_000L).coerceAtLeast(0L),
                    )
                } else {
                    stringResource(R.string.diag_none)
                },
            )
            workerStatus.lastError?.let { error ->
                HintText(stringResource(R.string.diag_last_error_fmt, error))
            }
            HintText(stringResource(R.string.diag_requests_minute_fmt, workerStatus.onlineRequestsLastMinute, com.gamelingo.mobile.translate.OnlineRequestGate.DEFAULT_MAX_REQUESTS_PER_MINUTE))
            HintText(stringResource(R.string.diag_batch_fmt, workerStatus.batchesSent, workerStatus.batchedLines))
            HintText(stringResource(R.string.diag_lost_lines_fmt, workerStatus.lostLines))
            HintText(stringResource(R.string.diag_late_results_fmt, lateResults))
            HintText(stringResource(R.string.diag_late_shown_fmt, lateShown))
            HintText(stringResource(R.string.diag_confidence_fmt, confKnown, confReadings))
            HintText(stringResource(R.string.diag_unstable_fmt, unstableRejected))
            workerStatus.lastProviderLimit?.let { limit ->
                HintText(
                    stringResource(
                        R.string.diag_last_provider_limit_fmt,
                        limit,
                        ago(workerStatus.lastProviderLimitAtMillis, tick),
                    ),
                )
            }
        }

        // Why lines were lost, by reason: the answer to "a sentence was
        // never translated" without a logcat. Counts only, never text.
        SectionHeader(stringResource(R.string.diag_section_lost))
        GlCard {
            val lostSummary = com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.summary()
            val lastSession = com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics
                .lastSessionSummary()
            HintText(
                stringResource(
                    R.string.diag_lost_summary_fmt,
                    lostSummary.shown,
                    lostSummary.lost,
                    lostRateText(lostSummary.lostRate),
                ),
            )
            if (lostSummary.byReason.isEmpty()) {
                HintText(stringResource(R.string.diag_lost_none))
            } else {
                lostSummary.byReason.entries
                    .sortedByDescending { it.value }
                    .forEach { (reason, count) ->
                        HintText(
                            stringResource(
                                R.string.diag_lost_reason_fmt,
                                stringResource(lostReasonLabel(reason)),
                                count,
                            ),
                        )
                    }
            }
            lostSummary.readingLevel.entries
                .sortedByDescending { it.value }
                .forEach { (reason, count) ->
                    HintText(
                        stringResource(
                            R.string.diag_reading_fmt,
                            stringResource(lostReasonLabel(reason)),
                            count,
                        ),
                    )
                }
            lastSession?.let { last ->
                HintText(
                    stringResource(
                        R.string.diag_lost_last_session_fmt,
                        last.shown,
                        last.lost,
                        lostRateText(last.lostRate),
                    ),
                )
            }
            val diagContext = LocalContext.current
            HintText(stringResource(R.string.diag_export_hint))
            GlButton(
                text = stringResource(R.string.diag_export),
                onClick = { shareDiagnosticsReport(diagContext) },
                style = GlButtonStyle.Secondary,
            )
        }

        SectionHeader(stringResource(R.string.diag_section_timing))
        GlCard {
            val endToEnd = PipelineTiming.lastEndToEndMs()
            InfoRow(
                label = stringResource(R.string.diag_end_to_end),
                value = if (endToEnd >= 0) {
                    stringResource(R.string.diag_ms_fmt, endToEnd)
                } else {
                    stringResource(R.string.diag_none)
                },
            )
            // Per-engine latency (local vs online on one screen), recorded
            // in release builds too: engine id + timings only, never text.
            val engineLatencies = com.gamelingo.mobile.core.diagnostics.PipelineTrace
                .latencyByEngine()
            if (engineLatencies.isEmpty()) {
                HintText(stringResource(R.string.diag_engine_latency_none))
            } else {
                engineLatencies.forEach { engine ->
                    HintText(
                        stringResource(
                            R.string.diag_engine_latency_fmt,
                            engine.engineId,
                            engine.lastEngineMs,
                            engine.engineP50Ms,
                            engine.engineP95Ms,
                            engine.totalP50Ms,
                            engine.events,
                        ),
                    )
                }
            }
            HintText(stringResource(R.string.diag_timing_hint))
        }

        val context = LocalContext.current
        GlCard {
            HintText(stringResource(R.string.diag_geometry_export_hint))
            GlButton(
                text = stringResource(R.string.diag_geometry_export),
                onClick = { shareGeometryReport(context) },
                style = GlButtonStyle.Secondary,
            )
        }

        snapshot.lastError?.let { error ->
            SectionHeader(stringResource(R.string.diag_last_error))
            GlCard {
                HintText(stringResource(R.string.diag_last_error_fmt, error))
            }
        }
    }
}

/** "12 ثانية" style age for a timestamp, or the placeholder when it never happened. */
/**
 * The recorded reason the last capture session stopped (user stop button,
 * the system ending screen sharing, the system killing the service, or a
 * failure), with how long ago it happened. "لسه" when no stop was recorded.
 */
@Composable
private fun stopReasonText(reason: String?, stopAtMillis: Long, now: Long): String {
    if (reason == null || stopAtMillis <= 0L) {
        return stringResource(R.string.diag_none)
    }
    val label = when (reason) {
        CaptureHealth.StopReasons.USER_BUTTON -> stringResource(R.string.diag_stop_user)
        CaptureHealth.StopReasons.PROJECTION_ENDED -> stringResource(R.string.diag_stop_projection)
        CaptureHealth.StopReasons.SERVICE_DESTROYED -> stringResource(R.string.diag_stop_service)
        CaptureHealth.StopReasons.MISSING_CONSENT_DATA,
        CaptureHealth.StopReasons.FOREGROUND_START_FAILED,
        CaptureHealth.StopReasons.PROJECTION_REJECTED,
        CaptureHealth.StopReasons.SETTINGS_UNAVAILABLE,
        CaptureHealth.StopReasons.CAPTURE_PERSISTENT_FAILURE,
        -> stringResource(R.string.diag_stop_error)

        else -> stringResource(R.string.diag_stop_unknown)
    }
    return stringResource(R.string.diag_stop_fmt, label, ago(stopAtMillis, now))
}

@Composable
private fun ago(timestampMillis: Long, now: Long): String =
    if (timestampMillis <= 0L) {
        stringResource(R.string.diag_none)
    } else {
        val seconds = ((now - timestampMillis) / 1_000L).coerceAtLeast(0L)
        stringResource(R.string.diag_ago_fmt, seconds)
    }

@Composable
private fun lostRateText(rate: Double): String =
    if (rate < 0) {
        stringResource(R.string.diag_lost_rate_na)
    } else {
        "%.0f%%".format(java.util.Locale.ROOT, rate * 100)
    }

private fun lostReasonLabel(
    reason: com.gamelingo.mobile.core.diagnostics.LostLineReason,
): Int = when (reason) {
    com.gamelingo.mobile.core.diagnostics.LostLineReason.OCR_REJECTED -> R.string.diag_reason_ocr_rejected
    com.gamelingo.mobile.core.diagnostics.LostLineReason.OCR_UNSTABLE -> R.string.diag_reason_ocr_unstable
    com.gamelingo.mobile.core.diagnostics.LostLineReason.DEDUPED -> R.string.diag_reason_deduped
    com.gamelingo.mobile.core.diagnostics.LostLineReason.NON_DIALOGUE -> R.string.diag_reason_non_dialogue
    com.gamelingo.mobile.core.diagnostics.LostLineReason.QUEUE_EXPIRED -> R.string.diag_reason_queue_expired
    com.gamelingo.mobile.core.diagnostics.LostLineReason.QUEUE_OVERFLOW -> R.string.diag_reason_queue_overflow
    com.gamelingo.mobile.core.diagnostics.LostLineReason.RATE_LIMIT_PARKED -> R.string.diag_reason_rate_limit
    com.gamelingo.mobile.core.diagnostics.LostLineReason.ENGINE_ERROR -> R.string.diag_reason_engine_error
    com.gamelingo.mobile.core.diagnostics.LostLineReason.QUOTA -> R.string.diag_reason_quota
    com.gamelingo.mobile.core.diagnostics.LostLineReason.OFFLINE_NO_LOCAL -> R.string.diag_reason_offline
    com.gamelingo.mobile.core.diagnostics.LostLineReason.QUALITY_REJECTED -> R.string.diag_reason_quality
    com.gamelingo.mobile.core.diagnostics.LostLineReason.SUPERSEDED -> R.string.diag_reason_superseded
    com.gamelingo.mobile.core.diagnostics.LostLineReason.SESSION_STOPPED -> R.string.diag_reason_stopped
    com.gamelingo.mobile.core.diagnostics.LostLineReason.RETRIES_EXHAUSTED -> R.string.diag_reason_retries
    com.gamelingo.mobile.core.diagnostics.LostLineReason.UNKNOWN -> R.string.diag_reason_unknown
}

/** Shares the metadata-only diagnostics report (reasons, timings; no game text). */
private fun shareDiagnosticsReport(context: android.content.Context) {
    runCatching {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                android.content.Intent.EXTRA_SUBJECT,
                context.getString(R.string.diag_export_title),
            )
            putExtra(
                android.content.Intent.EXTRA_TEXT,
                com.gamelingo.mobile.core.diagnostics.PipelineTrace.export(),
            )
        }
        context.startActivity(
            android.content.Intent.createChooser(
                intent, context.getString(R.string.diag_export_title),
            ),
        )
    }.onFailure { android.util.Log.w("Diagnostics", "diagnostics export failed", it) }
}

/** Offers the geometry report through the share sheet. */
private fun shareGeometryReport(context: android.content.Context) {
    runCatching {
        context.startActivity(
            com.gamelingo.mobile.core.diagnostics.GeometryReportExporter.createShareIntent(
                context, context.getString(R.string.diag_geometry_share_title),
            ),
        )
    }.onFailure { android.util.Log.w("Diagnostics", "geometry export failed", it) }
}
