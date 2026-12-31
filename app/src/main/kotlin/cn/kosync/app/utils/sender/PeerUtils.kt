package cn.kosync.app.utils.sender

import cn.kosync.app.database.entity.Rule
import cn.kosync.app.entity.MsgInfo
import cn.kosync.app.entity.setting.PeerSetting
import cn.kosync.app.server.model.BaseResponse
import cn.kosync.app.server.model.PeerIngestResult
import cn.kosync.app.server.model.PeerMessageData
import cn.kosync.app.server.model.PeerSyncData
import cn.kosync.app.utils.HTTP_SUCCESS_CODE
import cn.kosync.app.utils.HttpServerUtils
import cn.kosync.app.utils.KEY_SENDER_TEST
import cn.kosync.app.utils.Log
import cn.kosync.app.utils.PeerSyncLogic
import cn.kosync.app.utils.TsnetEngine
import cn.kosync.app.utils.SendUtils
import cn.kosync.app.utils.SettingUtils
import cn.kosync.app.utils.interceptor.LoggingInterceptor
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jeremyliao.liveeventbus.LiveEventBus
import com.xuexiang.xhttp2.XHttp
import com.xuexiang.xhttp2.callback.SimpleCallBack
import com.xuexiang.xhttp2.exception.ApiException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PeerUtils {
    companion object {

        private val TAG: String = PeerUtils::class.java.simpleName

        fun sendMsg(
            setting: PeerSetting,
            msgInfo: MsgInfo,
            rule: Rule? = null,
            senderIndex: Int = 0,
            logId: Long = 0L,
            msgId: Long = 0L
        ) {
            val timestamp = System.currentTimeMillis()
            val peerId = PeerSyncLogic.buildPeerId(
                SettingUtils.extraDeviceMark,
                if (msgId > 0) msgId else timestamp
            )
            val data = PeerMessageData(
                peerId = peerId,
                type = msgInfo.type,
                from = msgInfo.from,
                content = msgInfo.content,
                simSlot = msgInfo.simSlot,
                simInfo = msgInfo.simInfo,
                subId = msgInfo.subId,
                callType = msgInfo.callType,
                time = msgInfo.date.time,
                deviceMark = SettingUtils.extraDeviceMark
            )
            val body = buildRequestJson(data, setting.secret, timestamp)
            val requestUrl = PeerSyncLogic.buildBaseUrl(setting.address, setting.port) + "/peer/ingest"
            Log.i(TAG, "ingest $requestUrl peerId=$peerId via=${tsnetVia()}")

            val request = XHttp.post(requestUrl)
                .upJson(body)
                .keepJson(true)
                .ignoreHttpsCert()
            TsnetEngine.applySocksProxy(request)
            request
                .retryCount(SettingUtils.requestRetryTimes)
                .retryDelay(SettingUtils.requestDelayTime * 1000)
                .retryIncreaseDelay(SettingUtils.requestDelayTime * 1000)
                .timeStamp(true)
                .addInterceptor(LoggingInterceptor(logId))
                .execute(object : SimpleCallBack<String>() {
                    override fun onError(e: ApiException) {
                        Log.e(TAG, e.detailMessage)
                        SendUtils.updateLogs(logId, 0, e.displayMessage)
                        SendUtils.senderLogic(0, msgInfo, rule, senderIndex, msgId)
                        if (logId == 0L) {
                            LiveEventBus.get(KEY_SENDER_TEST, String::class.java).post("finish")
                        }
                    }

                    override fun onSuccess(response: String) {
                        Log.i(TAG, response)
                        val trimmed = response.trim()
                        val (status, displayResp) = if (!trimmed.startsWith("{")) {
                            Pair(0, "对端返回非JSON（Peer 同步仅支持无校验或签名校验模式，请检查对端安全设置）")
                        } else if (isIngestSuccess(trimmed)) {
                            Pair(2, response)
                        } else {
                            Pair(0, response)
                        }
                        SendUtils.updateLogs(logId, status, displayResp)
                        SendUtils.senderLogic(status, msgInfo, rule, senderIndex, msgId)
                        if (logId == 0L) {
                            LiveEventBus.get(KEY_SENDER_TEST, String::class.java).post("finish")
                        }
                    }
                })
        }

        fun requestSync(
            address: String,
            port: Int,
            secret: String,
            sinceTime: Long,
            sinceMsgId: Long,
            limit: Int,
            onError: (String) -> Unit,
            onSuccess: (List<PeerMessageData>) -> Unit
        ) {
            val data = PeerSyncData(sinceTime, sinceMsgId, limit)
            val body = buildRequestJson(data, secret, System.currentTimeMillis())
            val requestUrl = PeerSyncLogic.buildBaseUrl(address, port) + "/peer/sync"
            Log.i(TAG, "sync $requestUrl sinceTime=$sinceTime sinceMsgId=$sinceMsgId via=${tsnetVia()}")

            val request = XHttp.post(requestUrl)
                .upJson(body)
                .keepJson(true)
                .ignoreHttpsCert()
            TsnetEngine.applySocksProxy(request)
            request
                .timeStamp(true)
                .execute(object : SimpleCallBack<String>() {
                    override fun onError(e: ApiException) {
                        Log.e(TAG, e.detailMessage)
                        onError(e.displayMessage)
                    }

                    override fun onSuccess(response: String) {
                        Log.i(TAG, response)
                        val trimmed = response.trim()
                        if (!trimmed.startsWith("{")) {
                            onError("对端返回非JSON（Peer 同步仅支持无校验或签名校验模式，请检查对端安全设置）")
                            return
                        }
                        try {
                            val resp: BaseResponse<List<PeerMessageData>> = Gson().fromJson(
                                trimmed,
                                object : TypeToken<BaseResponse<List<PeerMessageData>>>() {}.type
                            )
                            if (resp.code == HTTP_SUCCESS_CODE) {
                                onSuccess(resp.data ?: emptyList())
                            } else {
                                onError(resp.msg)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, e.message.toString())
                            onError(e.message ?: response)
                        }
                    }
                })
        }

        /**
         * 同步阻塞拉取单页数据，仅供后台线程/Worker调用，避免在主线程调用。
         */
        fun requestSyncBlocking(
            address: String,
            port: Int,
            secret: String,
            sinceTime: Long,
            sinceMsgId: Long,
            limit: Int,
            timeoutSeconds: Long = maxOf(SettingUtils.requestTimeout.toLong(), 15L)
        ): Pair<List<PeerMessageData>?, String?> {
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<List<PeerMessageData>?>(null)
            val errorRef = AtomicReference<String?>(null)
            try {
                requestSync(
                    address,
                    port,
                    secret,
                    sinceTime,
                    sinceMsgId,
                    limit,
                    onError = { err ->
                        errorRef.set(err)
                        latch.countDown()
                    },
                    onSuccess = { list ->
                        resultRef.set(list)
                        latch.countDown()
                    }
                )
            } catch (e: Exception) {
                return Pair(null, e.message ?: "request sync failed")
            }
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                return Pair(null, "request sync timeout (${timeoutSeconds}s)")
            }
            return Pair(resultRef.get(), errorRef.get())
        }

        private fun tsnetVia(): String {
            return if (HttpServerUtils.enableTsnet && TsnetEngine.isRunning()) {
                "tsnet socks=${TsnetEngine.socksPort()} self=${TsnetEngine.selfIP()}"
            } else {
                "direct enableTsnet=${HttpServerUtils.enableTsnet} running=${TsnetEngine.isRunning()}"
            }
        }

        fun isReachable(address: String, port: Int, timeoutMs: Int = PeerSyncLogic.PROBE_TIMEOUT_MS): Boolean {
            val endpoint = PeerSyncLogic.parseEndpoint(address, port) ?: return false
            val host = endpoint.host
            val targetPort = endpoint.port
            if (HttpServerUtils.enableTsnet && TsnetEngine.isRunning()) {
                val ok = TsnetEngine.probe(host, targetPort, timeoutMs)
                Log.d(TAG, "probe $host:$targetPort via=tsnet ok=$ok")
                return ok
            }
            return try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, targetPort), timeoutMs)
                    true
                }
            } catch (e: Exception) {
                Log.d(TAG, "peer unreachable $host:$targetPort ${e.message}")
                false
            }
        }

        fun isIngestSuccess(response: String): Boolean {
            return try {
                val resp: BaseResponse<PeerIngestResult> = Gson().fromJson(
                    response,
                    object : TypeToken<BaseResponse<PeerIngestResult>>() {}.type
                )
                resp.code == HTTP_SUCCESS_CODE
            } catch (_: Exception) {
                false
            }
        }

        fun buildRequestJson(data: Any, secret: String, timestamp: Long = System.currentTimeMillis()): String {
            val msgMap: MutableMap<String, Any> = mutableMapOf()
            msgMap["timestamp"] = timestamp
            if (secret.isNotEmpty()) {
                msgMap["sign"] = HttpServerUtils.calcSign(timestamp.toString(), secret)
            }
            msgMap["data"] = data
            return Gson().toJson(msgMap)
        }
    }
}
