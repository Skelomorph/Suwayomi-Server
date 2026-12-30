package suwayomi.tachidesk.graphql.queries

import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.DownloadQueueSummary
import suwayomi.tachidesk.graphql.types.DownloadState
import suwayomi.tachidesk.graphql.types.DownloadStatus
import suwayomi.tachidesk.graphql.types.ParkedSourceState
import suwayomi.tachidesk.graphql.types.PausedSourceState
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.download.model.DownloadState as OtherDownloadState
import suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull
import suwayomi.tachidesk.mod.SourcePause
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.server.JavalinSetup.future
import java.time.Instant
import java.util.concurrent.CompletableFuture

class DownloadQuery {
    @RequireAuth
    fun downloadStatus(): CompletableFuture<DownloadStatus> =
        future {
            DownloadStatus(DownloadManager.getStatus())
        }

    @RequireAuth
    fun downloadQueueSummary(): CompletableFuture<DownloadQueueSummary> =
        future {
            DownloadManager.resumeExpiredPauses()
            val raw = DownloadManager.getStatus()
            val graph = DownloadStatus(raw)
            val pausedSources =
                SourcePause.snapshot().map { record ->
                    PausedSourceState(
                        sourceId = record.sourceId.toString(),
                        sourceName = runCatching { getSourceOrNull(record.sourceId)?.name }.getOrNull(),
                        pausedAt = Instant.ofEpochMilli(record.pausedAtMs).toString(),
                        pausedUntil = Instant.ofEpochMilli(record.pausedUntilMs).toString(),
                        pendingCount = DownloadManager.pendingCountForSource(record.sourceId),
                        setBy = record.setBy,
                        reason = record.reason,
                    )
                }
            val parkedSources =
                SourceRateLimit.snapshot().map { park ->
                    ParkedSourceState(
                        sourceId = park.sourceId.toString(),
                        sourceName = runCatching { getSourceOrNull(park.sourceId)?.name }.getOrNull(),
                        status = park.status,
                        kind = park.kind,
                        errorCode = park.errorCode,
                        message = park.message,
                        until = Instant.ofEpochMilli(park.untilMs).toString(),
                        untilMs = park.untilMs,
                    )
                }
            DownloadQueueSummary(
                state = graph.state,
                totalCount = graph.queue.size,
                active = graph.queue.filter { it.state == DownloadState.DOWNLOADING },
                pendingCount = raw.queue.count { it.state == OtherDownloadState.Pending },
                pausedSources = pausedSources,
                parkedSources = parkedSources,
            )
        }
}
