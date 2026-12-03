package com.koala.tiktok.live.live

import com.google.protobuf.ByteString
import com.koala.tiktok.live.api.DouyinApiClient
import com.koala.tiktok.live.auth.DouyinAuth
import com.koala.tiktok.live.config.DouyinLiveProperties
import com.koala.tiktok.live.model.GiftInfoModel
import com.koala.tiktok.live.proto.LiveProto
import com.koala.tiktok.live.util.Gzip
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DouyinLiveClient(
    private val liveId: String,
    private val auth: DouyinAuth,
    private val apiClient: DouyinApiClient,
    private val properties: DouyinLiveProperties,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val mysteryUserCache: MysteryUserCache,
    private val onLiveEnded: () -> Unit,
) : WebSocketListener(),
    LiveClient {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val stopped = AtomicBoolean(false)
    private var webSocket: WebSocket? = null
    private var heartbeat: ScheduledFuture<*>? = null
    private var giftInfo: GiftInfoModel? = null
    private var giftDiamondCounts: Map<Long, Long> = emptyMap()
    @Volatile
    private var currentRoomId: String = ""
    @Volatile
    private var totalFanTickets: Long = 0

    override fun start() {
        stopped.set(false)
        totalFanTickets = 0
        startWebSocket()
    }

    override fun stop() {
        stopped.set(true)
        heartbeat?.cancel(true)
        webSocket?.close(1000, "client stopped")
        scheduler.shutdownNow()
    }

    override fun totalFanTickets(): Long? = totalFanTickets.takeIf { it > 0 }

    private fun startWebSocket() {
        giftInfo =
            apiClient.getGiftList(auth).also {
                logger.info("Gift list loaded: statusCode={}, giftCount={}", it.statusCode, it.data?.gifts?.size ?: 0)
            }
        giftDiamondCounts =
            giftInfo
                ?.data
                ?.gifts
                ?.associate { it.id to it.diamondCount }
                .orEmpty()
        val roomInfo = apiClient.getLiveInfo(auth, liveId)
        currentRoomId = roomInfo.roomId
        val detail = apiClient.getWebcastDetail(auth, roomInfo.userId, roomInfo.roomId, "https://live.douyin.com/$liveId")
        val initialResponse = LiveProto.LiveResponse.parseFrom(detail)
        val wsUrl = apiClient.buildWebSocketUrl(roomInfo, initialResponse.cursor, initialResponse.internalExt)
        val request =
            Request
                .Builder()
                .url(wsUrl)
                .headers(apiClient.webSocketHeaders(auth))
                .build()

        webSocket = okHttpClient.newWebSocket(request, this)
    }

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        logger.info("### opened ### liveId={}", liveId)
        heartbeat =
            scheduler.scheduleAtFixedRate(
                {
                    try {
                        val frame =
                            LiveProto.PushFrame
                                .newBuilder()
                                .setPayloadType("hb")
                                .build()
                        webSocket.send(frame.toByteArray().toByteString())
                    } catch (e: Exception) {
                        logger.warn("Heartbeat failed, closing websocket", e)
                        webSocket.close(1001, "heartbeat failed")
                    }
                },
                0,
                properties.heartbeatSeconds,
                TimeUnit.SECONDS,
            )
    }

    override fun onMessage(
        webSocket: WebSocket,
        bytes: okio.ByteString,
    ) {
        try {
            val frame = LiveProto.PushFrame.parseFrom(bytes.toByteArray())
            if (frame.payloadType == "hb" || frame.payloadType == "ack" || frame.payload.isEmpty()) return
            val payload = frame.payload.toByteArray()
            val response =
                LiveProto.LiveResponse.parseFrom(
                    if (isGzip(frame, payload)) Gzip.decompress(payload) else payload,
                )
            if (response.needAck) {
                val ack =
                    LiveProto.PushFrame
                        .newBuilder()
                        .setPayloadType("ack")
                        .setPayload(ByteString.copyFromUtf8(response.internalExt))
                        .setLogId(frame.logId)
                        .build()
                webSocket.send(ack.toByteArray().toByteString())
            }
            response.messagesListList.forEach(::handleMessage)
        } catch (e: Exception) {
            logger.error("error", e)
        }
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        logger.error("### error ###", t)
        reconnectIfNeeded()
    }

    override fun onClosed(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        logger.warn("### closed ### status_code: {}, msg: {}", code, reason)
        reconnectIfNeeded()
    }

    private fun reconnectIfNeeded() {
        heartbeat?.cancel(true)
        if (!stopped.get() && properties.reconnectOnClose) {
            scheduler.schedule({ runCatching { startWebSocket() }.onFailure { logger.error("Reconnect failed", it) } }, 2, TimeUnit.SECONDS)
        }
    }

    private fun handleMessage(item: LiveProto.Message) {
        when (item.method) {
            "WebcastControlMessage" -> {
                val message = LiveProto.ControlMessage.parseFrom(item.payload)
                if (message.action in LIVE_ENDED_ACTIONS && stopped.compareAndSet(false, true)) {
                    logger.info("Live broadcast ended: liveId={}, roomId={}", liveId, currentRoomId)
                    heartbeat?.cancel(true)
                    webSocket?.close(1000, "live ended")
                    onLiveEnded()
                }
            }

            "WebcastGiftMessage" -> {
                val message = LiveProto.GiftMessage.parseFrom(item.payload)
                handleGift(message)
            }

            "WebcastBindingGiftMessage" -> {
                val message = LiveProto.BindingGiftMessage.parseFrom(item.payload)
                if (message.hasMsg()) handleGift(message.msg)
            }

            "WebcastUpdateFanTicketMessage" -> {
                val message = LiveProto.UpdateFanTicketMessage.parseFrom(item.payload)
                updateTotalFanTickets(message.roomFanTicketCount, "UpdateFanTicketMessage")
            }

            "WebcastChatMessage" -> {
                val message = LiveProto.ChatMessage.parseFrom(item.payload)
                mysteryUserCache.cacheIfNeeded(currentRoomId, message.user)
                logger.info("[消息] SEC_UID = {} - {} : {}", message.user.secUid, message.user.nickname, message.content)
            }

            "WebcastMemberMessage" -> {
                val message = LiveProto.MemberMessage.parseFrom(item.payload)
                logger.info("[进入] SEC_UID = {} - {} 进入直播间", message.user.secUid, message.user.nickname)
            }

            "WebcastLikeMessage" -> {
                val message = LiveProto.LikeMessage.parseFrom(item.payload)
                logger.info("[点赞] SEC_UID = {} - {} 点赞了 {} 次", message.user.secUid, message.user.nickname, message.count)
                logger.info("[点赞] 点赞总数 = {}", message.total)
            }

            "WebcastSocialMessage" -> {
                val message = LiveProto.SocialMessage.parseFrom(item.payload)
                if (message.action == 1L) {
                    logger.info("[关注] SEC_UID = {} - {} 关注主播", message.user.secUid, message.user.nickname)
                }
            }

            "WebcastRoomStatsMessage" -> {
                val message = LiveProto.RoomStatsMessage.parseFrom(item.payload)
                logger.info("[房间信息] {}", message.displayLong)
            }

            "WebcastRoomUserSeqMessage" -> {
                val message = LiveProto.RoomUserSeqMessage.parseFrom(item.payload)
                logger.info("[统计] 在线观众 {}({})，场观 {}({})",
                    message.totalStr,
                    message.total,
                    message.totalPvForAnchor,
                    message.totalUser,
                )
            }

            "WebcastFansclubMessage" -> {
                val message = LiveProto.FansclubMessage.parseFrom(item.payload)
                if (message.content.isNotBlank()) logger.info("[粉丝团] {}", message.content)
            }

            "WebcastEmojiChatMessage" -> {
                val message = LiveProto.EmojiChatMessage.parseFrom(item.payload)
                logger.info("[表情] SEC_UID = {} - {}", message.user.secUid, message.defaultContent)
            }

            "WebcastExhibitionChatMessage" -> {
                val message = LiveProto.ExhibitionChatMessage.parseFrom(item.payload)
                if (message.displayText.defaultPattern.isNotBlank()) {
                    logger.info("[展馆] {}", message.displayText.defaultPattern)
                }
            }

            "WebcastRoomRankMessage" -> {
                val message = LiveProto.RoomRankMessage.parseFrom(item.payload)
                val ranks =
                    message.audienceRanksList
                        .joinToString(" │ ") { rank ->
                            "${rank.user.nickname}(${rank.scoreStr})"
                        }
                if (ranks.isNotBlank()) logger.info("[直播间排行榜] {}", ranks)
            }

            "WebcastRoomIntroMessage" -> {
                val message = LiveProto.RoomIntroMessage.parseFrom(item.payload)
                if (message.intro.isNotBlank()) logger.info("[直播间介绍] {}", message.intro)
            }

            else -> {}
        }
    }

    private fun handleGift(message: LiveProto.GiftMessage) {
        val giftName =
            if (message.groupCount > 1) {
                "[ ${message.gift.name} * ${message.groupCount} ]"
            } else {
                message.gift.name
            }
        val diamondCount = giftDiamondCounts[message.gift.id] ?: 0
        updateTotalFanTickets(message.roomFanTicketCount, "GiftMessage")
        val extraInfo =
            "[礼物] ${message.user.nickname} " +
                "送给 ${message.toUser.nickname} $giftName x ${message.comboCount} " +
                "[ $diamondCount 钻石，本场总音浪 $totalFanTickets ]"
        mysteryUserCache.cacheIfNeeded(currentRoomId, message.user, extraInfo)
        logger.info(
            "[礼物] SEC_UID = {} - {} 送给 {} - {} {} x {} [ {} 钻石，本场总音浪 {} ]",
            message.user.secUid,
            message.user.nickname,
            message.toUser.secUid,
            message.toUser.nickname,
            giftName,
            message.comboCount,
            diamondCount,
            totalFanTickets,
        )
    }

    private fun updateTotalFanTickets(
        value: Long,
        source: String,
    ) {
        if (value <= 0 || value <= totalFanTickets) return
        totalFanTickets = value
        logger.info("[音浪] 本场直播间累计音浪 = {}（来源：{}）", value, source)
    }

    private fun isGzip(
        frame: LiveProto.PushFrame,
        payload: ByteArray,
    ): Boolean =
        frame.headersListList.any {
            it.key.equals("compress_type", ignoreCase = true) &&
                it.value.equals("gzip", ignoreCase = true)
        } || Gzip.isGzip(payload)

    private companion object {
        val LIVE_ENDED_ACTIONS = setOf(3L, 4L, 6L)
    }
}
