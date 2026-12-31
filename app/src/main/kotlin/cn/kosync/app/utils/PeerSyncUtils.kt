package cn.kosync.app.utils

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import cn.kosync.app.App
import cn.kosync.app.R
import cn.kosync.app.activity.MainActivity
import cn.kosync.app.core.Core
import cn.kosync.app.database.entity.Msg
import cn.kosync.app.server.model.PeerIngestResult
import cn.kosync.app.server.model.PeerMessageData
import cn.kosync.app.server.model.PeerSyncData
import cn.kosync.app.utils.sender.PeerUtils
import cn.kosync.app.workers.PeerPullWorker
import cn.kosync.app.workers.PeerRetryWorker
import com.yanzhenjie.andserver.error.HttpException
import java.util.Date
import java.util.concurrent.TimeUnit

data class PeerPullSummary(
    val ok: Boolean,
    val ingested: Int = 0,
    val duplicate: Int = 0,
    val fetched: Int = 0,
    val pages: Int = 0,
    val error: String? = null,
)

object PeerSyncUtils {
    private const val TAG = "PeerSyncUtils"
    private const val MAX_SYNC_PAGES = 50
    private const val WORK_PERIODIC_RETRY = "kosync_peer_periodic_retry"
    private const val WORK_PERIODIC_PULL = "kosync_peer_periodic_pull"
    private const val WORK_ONCE_RETRY = "kosync_peer_once_retry"
    private const val WORK_ONCE_PULL = "kosync_peer_once_pull"

    private val ingestLock = Any()
    private val syncLock = Any()

    fun ingest(data: PeerMessageData, notify: Boolean = true): PeerIngestResult {
        val peerId = data.peerId.trim()
        if (PeerSyncLogic.isBlankPeerId(peerId)) {
            throw HttpException(500, "peer_id required")
        }
        val result = synchronized(ingestLock) {
            val existing = Core.msg.findIdByPeerId(peerId)
            if (PeerSyncLogic.isDuplicate(existing)) {
                Log.i(TAG, "skip duplicate peerId=$peerId existingId=$existing")
                return@synchronized PeerIngestResult(ingested = false, duplicate = true, msgId = existing ?: 0)
            }
            val time = if (data.time > 0) Date(data.time) else Date()
            val msg = Msg(
                0,
                data.type.ifBlank { "sms" },
                data.from,
                data.content,
                data.simSlot,
                data.simInfo,
                data.subId,
                data.callType,
                time,
                peerId
            )
            val msgId = Core.msg.insertSync(msg)
            Log.i(TAG, "ingested peerId=$peerId msgId=$msgId type=${data.type} from=${data.from}")
            PeerIngestResult(ingested = true, duplicate = false, msgId = msgId)
        }
        if (notify && result.ingested) {
            notifyIngestedMessage(data, result.msgId)
        }
        return result
    }

    /**
     * 后台循环翻页拉取对端所有增量消息，仅在消息处理成功时推进游标，避免跳过失败消息。
     */
    fun syncAllFromPeer(
        address: String,
        port: Int,
        secret: String,
        limit: Int = PeerSyncLogic.DEFAULT_LIMIT
    ): PeerPullSummary = synchronized(syncLock) {
        HttpServerUtils.resetPeerCursorIfEndpointChanged(address, port)

        val normalizedLimit = PeerSyncLogic.normalizeLimit(limit)
        var sinceTime = HttpServerUtils.peerSyncSinceTime
        var sinceMsgId = HttpServerUtils.peerSyncSinceMsgId
        var totalIngested = 0
        var totalDuplicate = 0
        var totalFetched = 0
        var pages = 0
        val newlyIngested = mutableListOf<Pair<PeerMessageData, Long>>()

        for (page in 1..MAX_SYNC_PAGES) {
            val (list, err) = PeerUtils.requestSyncBlocking(
                address,
                port,
                secret,
                sinceTime,
                sinceMsgId,
                normalizedLimit
            )
            if (err != null || list == null) {
                notifyBatch(newlyIngested)
                return@synchronized PeerPullSummary(
                    ok = false,
                    ingested = totalIngested,
                    duplicate = totalDuplicate,
                    fetched = totalFetched,
                    pages = pages,
                    error = err ?: "unknown sync error"
                )
            }
            pages = page
            if (list.isEmpty()) {
                break
            }

            totalFetched += list.size
            var advanceCursor = true
            var lastGoodTime = sinceTime
            var lastGoodMsgId = sinceMsgId
            for (item in list) {
                try {
                    val res = ingest(item, notify = false)
                    if (res.ingested) {
                        totalIngested++
                        newlyIngested.add(Pair(item, res.msgId))
                    } else if (res.duplicate) {
                        totalDuplicate++
                    }
                    if (advanceCursor) {
                        lastGoodTime = item.time
                        lastGoodMsgId = item.msgId
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "ingest error during sync peerId=${item.peerId}: ${e.message}")
                    advanceCursor = false
                }
            }

            if (lastGoodTime != sinceTime || lastGoodMsgId != sinceMsgId) {
                sinceTime = lastGoodTime
                sinceMsgId = lastGoodMsgId
                HttpServerUtils.peerSyncSinceTime = sinceTime
                HttpServerUtils.peerSyncSinceMsgId = sinceMsgId
            }

            if (!advanceCursor || list.size < normalizedLimit) {
                break
            }
        }

        notifyBatch(newlyIngested)
        PeerPullSummary(
            ok = true,
            ingested = totalIngested,
            duplicate = totalDuplicate,
            fetched = totalFetched,
            pages = pages
        )
    }

    fun schedulePeriodicWorkers(context: Context) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val retryReq = PeriodicWorkRequestBuilder<PeerRetryWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            val pullReq = PeriodicWorkRequestBuilder<PeerPullWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.enqueueUniquePeriodicWork(WORK_PERIODIC_RETRY, ExistingPeriodicWorkPolicy.KEEP, retryReq)
            wm.enqueueUniquePeriodicWork(WORK_PERIODIC_PULL, ExistingPeriodicWorkPolicy.KEEP, pullReq)
        } catch (e: Exception) {
            Log.e(TAG, "schedulePeriodicWorkers failed: ${e.message}")
        }
    }

    fun enqueueSyncWorkers(context: Context) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val wm = WorkManager.getInstance(context.applicationContext)
            val retryReq = OneTimeWorkRequestBuilder<PeerRetryWorker>()
                .setConstraints(constraints)
                .build()
            wm.enqueueUniqueWork(WORK_ONCE_RETRY, ExistingWorkPolicy.KEEP, retryReq)

            if (HttpServerUtils.peerSyncAddress.isNotBlank()) {
                val pullReq = OneTimeWorkRequestBuilder<PeerPullWorker>()
                    .setConstraints(constraints)
                    .build()
                wm.enqueueUniqueWork(WORK_ONCE_PULL, ExistingWorkPolicy.KEEP, pullReq)
            }
        } catch (e: Exception) {
            Log.e(TAG, "enqueueSyncWorkers failed: ${e.message}")
        }
    }

    private fun notifyBatch(items: List<Pair<PeerMessageData, Long>>) {
        if (items.isEmpty()) return
        if (items.size <= 3) {
            for ((item, msgId) in items) {
                notifyIngestedMessage(item, msgId)
            }
        } else {
            val latest = items.last().first
            val title = "KoSync 已同步 ${items.size} 条新消息"
            val body = "${latest.from.ifBlank { latest.type }}: ${latest.content}"
            postNotification(0x2FFF, title, body)
        }
    }

    private fun notifyIngestedMessage(data: PeerMessageData, msgId: Long) {
        val typeLabel = when (data.type) {
            "call" -> "来电"
            "app" -> "通知"
            else -> "短信"
        }
        val sender = data.from.ifBlank { typeLabel }
        val mark = if (data.deviceMark.isNotBlank()) " · ${data.deviceMark}" else ""
        val title = "[$typeLabel] $sender$mark"
        val notifyId = (0x2000 + (msgId % 4000L)).toInt()
        postNotification(notifyId, title, data.content)
    }

    private fun postNotification(notifyId: Int, title: String, content: String) {
        try {
            val context = App.context
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (manager.getNotificationChannel(PEER_NOTIFY_CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        PEER_NOTIFY_CHANNEL_ID,
                        PEER_NOTIFY_CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_HIGH
                    )
                    manager.createNotificationChannel(channel)
                }
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(context, notifyId, intent, flags)
            val notification = NotificationCompat.Builder(context, PEER_NOTIFY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_forwarder)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(notifyId, notification)
        } catch (e: Exception) {
            Log.e(TAG, "postNotification failed: ${e.message}")
        }
    }

    fun listForSync(req: PeerSyncData): List<PeerMessageData> {
        val limit = PeerSyncLogic.normalizeLimit(req.limit)
        val msgs = Core.msg.listSince(req.sinceTime, req.sinceMsgId, limit)
        Log.i(TAG, "sync export sinceTime=${req.sinceTime} sinceMsgId=${req.sinceMsgId} limit=$limit count=${msgs.size}")
        val deviceMark = SettingUtils.extraDeviceMark
        return msgs.map { it.toPeerMessage(deviceMark) }
    }

    fun Msg.toPeerMessage(deviceMark: String): PeerMessageData {
        val peerId = if (this.peerId.isNotBlank()) this.peerId else PeerSyncLogic.buildPeerId(deviceMark, this.id)
        return PeerMessageData(
            peerId = peerId,
            msgId = this.id,
            type = this.type,
            from = this.from,
            content = this.content,
            simSlot = this.simSlot,
            simInfo = this.simInfo,
            subId = this.subId,
            callType = this.callType,
            time = this.time.time,
            deviceMark = deviceMark
        )
    }
}
