package cn.kosync.app.workers

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import cn.kosync.app.utils.HttpServerUtils
import cn.kosync.app.utils.Log
import cn.kosync.app.utils.PeerSyncLogic
import cn.kosync.app.utils.PeerSyncUtils
import cn.kosync.app.utils.sender.PeerUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PeerPullWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val TAG: String = PeerPullWorker::class.java.simpleName

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val address = HttpServerUtils.peerSyncAddress.trim()
            val port = HttpServerUtils.peerSyncPort
            val secret = HttpServerUtils.peerSyncSignKey.trim()
            if (address.isBlank() || !PeerSyncLogic.isValidHost(address) || !PeerSyncLogic.isValidPort(port)) {
                return@withContext Result.success()
            }
            if (!PeerUtils.isReachable(address, port)) {
                Log.d(TAG, "peer not reachable for pull $address:$port")
                return@withContext Result.success()
            }
            val summary = PeerSyncUtils.syncAllFromPeer(address, port, secret)
            Log.i(
                TAG,
                "pull done ok=${summary.ok} ingested=${summary.ingested} dup=${summary.duplicate} fetched=${summary.fetched} pages=${summary.pages} err=${summary.error}"
            )
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "PeerPullWorker error: ${e.message}", e)
            Result.failure()
        }
    }
}
