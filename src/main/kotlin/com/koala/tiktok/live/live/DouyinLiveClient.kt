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

            "WebcastLuckyBoxMessage" -> {
                val message = LiveProto.LuckyBoxMessage.parseFrom(item.payload)
                logger.info("[红包] {} 送出红包，价值 {}，标题：{}", message.user.nickname, message.diamondCount, message.title)
            }

            "WebcastPreviewCjRpMessage" -> {
                val message = LiveProto.PreviewCjRpMessage.parseFrom(item.payload)
                val redPacket = message.cjrp
                logger.info(
                    "[红包] {} 剩余 {}/{} 个，价值 {}/{}({})，有效期 {}~{}",
                    redPacket.text,
                    redPacket.leftNum,
                    redPacket.totalNum,
                    redPacket.leftAmount,
                    redPacket.totalAmount,
                    redPacket.currency,
                    redPacket.sendTime,
                    redPacket.expireTime,
                )
            }

            "WebcastLuckyBoxRewardMessage" -> {
                val message = LiveProto.LuckyBoxRewardMessage.parseFrom(item.payload)
                logger.info("[红包中奖结果] {} 人中奖：{}", message.rewardedUserIdCount, message.rewardedUserIdList.joinToString(" │ "))
            }

            "WebcastLotteryEventNewMessage" -> {
                val message = LiveProto.LotteryEventNewMessage.parseFrom(item.payload)
                logger.info(
                    "[福袋] {} 个，{} {}，开奖时间 {}，参与条件数 {}",
                    message.luckyCount,
                    message.prizeCount,
                    message.awardName,
                    message.lotteryDrawTime,
                    message.conditionsDetailCount,
                )
            }

            "WebcastLotteryCandidateEventMessage" -> {
                val message = LiveProto.LotteryCandidateEventMessage.parseFrom(item.payload)
                if (message.participateSuccess) {
                    logger.info("[福袋] 成功参与福袋 {}", message.lotteryId)
                }
            }

            "WebcastLotteryDrawResultEventMessage" -> {
                val message = LiveProto.LotteryDrawResultEventMessage.parseFrom(item.payload)
                logger.info("[福袋抽奖结果] {} 人中奖：{}", message.userIdsCount, message.userIdsList.joinToString(" │ "))
            }

            "WebcastScreenChatMessage" -> {
                val message = LiveProto.ScreenChatMessage.parseFrom(item.payload)
                logger.info("[飘屏 {}] {}：{}", message.screenChatType, message.user.nickname, message.content)
            }

            "WebcastPrivilegeScreenChatMessage" -> {
                val message = LiveProto.PrivilegeScreenChatMessage.parseFrom(item.payload)
                logger.info("[高级飘屏 样式{}] {}：{}", message.style, message.user.nickname, message.content)
            }

            "WebcastAudioChatMessage" -> {
                val message = LiveProto.AudioChatMessage.parseFrom(item.payload)
                logger.info("[语音 {}ms] {}：{} ({})", message.audioDuration, message.user.nickname, message.content, message.audioUrl)
            }

            "WebcastToastMessage" -> {
                val message = LiveProto.ToastMessage.parseFrom(item.payload)
                logger.info("[弹出提示] {}", message.content)
            }

            "WebcastCommonToastMessage" -> {
                val message = LiveProto.CommonToastMessage.parseFrom(item.payload)
                logger.info("[弹出提示] {}", message.common.displayText.defaultPattern.ifBlank { message.content })
            }

            "WebcastRoomCommentTopicMessage" -> {
                val message = LiveProto.RoomCommentTopicMessage.parseFrom(item.payload)
                val topics = message.commentTopicChatListList
                    .joinToString(" │ ") { "${it.guideText}：${it.featuredChat}" }
                if (topics.isNotBlank()) logger.info("[话题] {}", topics)
            }

            "WebcastHotChatMessage" -> {
                val message = LiveProto.HotChatMessage.parseFrom(item.payload)
                val count = message.numList.lastOrNull()?.toString().orEmpty()
                logger.info("[热聊话题] {}：\"{}\" ×{}", message.title, message.content, count)
            }

            "WebcastRoomNotifyMessage" -> {
                val message = LiveProto.RoomNotifyMessage.parseFrom(item.payload)
                logger.info("[直播间公告] {}", message.common.displayText.defaultPattern)
            }

            "WebcastRoomMessage" -> {
                val message = LiveProto.RoomMessage.parseFrom(item.payload)
                val text = message.common.displayText.defaultPattern.ifBlank { message.content }
                if (text.isNotBlank()) logger.info("[直播间消息] {}", text)
            }

            "WebcastNotifyEffectMessage" -> {
                val message = LiveProto.NotifyEffectMessage.parseFrom(item.payload)
                if (message.text.defaultPattern.isNotBlank()) {
                    logger.info("[特效公告] {}", message.text.defaultPattern)
                }
            }

            "WebcastInRoomBannerMessage" -> {
                val message = LiveProto.InRoomBannerMessage.parseFrom(item.payload)
                logger.info("[播间横幅] position={}, actionType={}, extra={}", message.position, message.actionType, message.extra)
            }

            "WebcastRoomStreamAdaptationMessage" -> {
                val message = LiveProto.RoomStreamAdaptationMessage.parseFrom(item.payload)
                logger.info("[直播间适配] type={}, heightRatio={}", message.adaptationType, message.adaptationHeightRatio)
            }

            "WebcastTaskCenterEntranceMessage" -> {
                val message = LiveProto.TaskCenterEntranceMessage.parseFrom(item.payload)
                logger.info("[任务中心] {}", message.extra)
            }

            "WebcastRoomIndicatorMessage" -> {
                val message = LiveProto.RoomIndicatorMessage.parseFrom(item.payload)
                logger.info("[直播间加热] bizType={}, status={}", message.bizType, message.status)
            }

            "WebcastProfileViewMessage" -> {
                val message = LiveProto.ProfileViewMessage.parseFrom(item.payload)
                logger.info("[亲密度] {}{}", message.title.defaultPattern, message.subTitle.defaultPattern)
            }

            "WebcastItemShareMessage" -> {
                val message = LiveProto.ItemShareMessage.parseFrom(item.payload)
                logger.info("[分享内容] {}", message.shareText.defaultPattern)
            }

            "WebcastHighlightComment" -> {
                val message = LiveProto.HighlightComment.parseFrom(item.payload)
                when (message.actionType) {
                    1 -> logger.info("[置顶评论] {}：{}", message.operatorNickname, message.content)
                    2 -> logger.info("[置顶评论] {} 取消了置顶评论", message.operatorNickname)
                    else -> logger.info("[置顶评论] actionType={}, content={}", message.actionType, message.content)
                }
            }

            "WebcastAnchorLinkmicSilenceMessage" -> {
                val message = LiveProto.AnchorLinkmicSilenceMessage.parseFrom(item.payload)
                val action = when (message.silenceAction) {
                    1 -> "静音"
                    2 -> "取消静音"
                    else -> "更新静音状态"
                }
                logger.info("[静音] {} 将 {} {}", message.fromUserId, message.toUserId, action)
            }

            "WebcastRoomDataSyncMessage" -> {
                val message = LiveProto.RoomDataSyncMessage.parseFrom(item.payload)
                handleRoomDataSync(message)
            }

            "WebcastLinkMessage" -> {
                val message = LiveProto.LinkMessage.parseFrom(item.payload)
                logger.info("[连线] messageType={}, linkerId={}, scene={}", message.messageType, message.linkerId, message.scene)
            }

            "WebcastBattleStatusMessage" -> {
                val message = LiveProto.BattleStatusMessage.parseFrom(item.payload)
                val status = when (message.status) {
                    1 -> "开始"
                    2 -> "惩罚"
                    3 -> "结束"
                    else -> "状态 ${message.status}"
                }
                logger.info("[PK {}] battleId={}, duration={}s, punishDuration={}s", status, message.battleId, message.duration, message.punishDuration)
            }

            "WebcastBattleAuxiliaryMessage" -> {
                val message = LiveProto.BattleAuxiliaryMessage.parseFrom(item.payload)
                val content =
                    when {
                        message.hasReplyContent() -> message.replyContent.replyString
                        message.hasCloseContent() -> message.closeContent.closeContent
                        message.hasInviteContent() -> message.inviteContent.inviteString
                        message.hasSwitchContent() -> message.switchContent.switchString
                        else -> message.lynxData
                    }
                if (content.isNotBlank()) logger.info("[PK 玩法] type={}, {}", message.type, content)
            }

            "LinkMicMethod", "WebcastLinkMicMethod" -> {
                val message = LiveProto.LinkMicMethod.parseFrom(item.payload)
                if (message.messageType !in setOf(100L, 202L)) {
                    logger.info(
                        "[连麦] messageType={}, fanTicket={}, totalFanTicket={}, duration={}s",
                        message.messageType,
                        message.fanTicket,
                        message.totalLinkmicFanTicket,
                        message.duration,
                    )
                }
            }

            "LinkMicArmiesMethod", "WebcastLinkMicArmiesMethod" -> {
                val message = LiveProto.LinkMicArmiesMethod.parseFrom(item.payload)
                logger.info("[PK 战队] {} 个主播战队", message.userArmiesMapMap.size)
            }

            "LinkMicBattleMethod", "WebcastLinkMicBattleMethod" -> {
                val message = LiveProto.LinkMicBattleMethod.parseFrom(item.payload)
                logger.info(
                    "[PK] battleId={}, {} 位参战主播，由 {} 发起",
                    message.battleSettings.battleId,
                    message.userInfosMap.size,
                    message.battleSettings.initiatorId,
                )
            }

            "LinkMicBattleFinishMethod", "WebcastLinkMicBattleFinishMethod" -> {
                val message = LiveProto.LinkMicBattleFinishMethod.parseFrom(item.payload)
                val scores = message.battleScoresList.joinToString(" │ ") { "${it.userId}: ${it.score}" }
                logger.info("[PK 结束分数] {}", scores)
                if (message.battleSettings.lynxData.isNotBlank()) {
                    logger.info("[PK 结束信息] {}", message.battleSettings.lynxData)
                }
            }

            "WebcastGroupLiveMemberChangeMessage" -> {
                val message = LiveProto.GroupLiveMemberChangeMessage.parseFrom(item.payload)
                val members = message.membersList.joinToString(" │ ") { "${it.user.nickname}(${it.user.id}) ${it.score}" }
                logger.info("[团播] 主播成员 {}", members)
            }

            "WebcastGroupLiveGiftRecipientRecommendMessage" -> {
                val message = LiveProto.GroupLiveGiftRecipientRecommendMessage.parseFrom(item.payload)
                logger.info("[团播] 赠礼建议主播 {}", message.recipientUserId)
            }

            "WebcastGroupLiveContainerChangeMessage" -> {
                val message = LiveProto.GroupLiveContainerChangeMessage.parseFrom(item.payload)
                message.dataList.forEach {
                    logger.info("[团播] container type={}, payload={}", it.type, it.containerPayload)
                }
            }

            else -> {}
        }
    }

    private fun handleRoomDataSync(message: LiveProto.RoomDataSyncMessage) {
        val syncKey = message.syncKey
        val payload = message.payload
        when (syncKey) {
            "InteractEffectSyncData", "RoomLinkmicMicDisplayInfoSyncData" -> {
                logger.debug("[房间同步] 忽略同步数据 key={}, version={}", syncKey, message.version)
            }

            "RoomLinkMicSyncData" -> {
                val sync = LiveProto.RoomLinkMicSyncData.parseFrom(payload)
                val users = sync.linkedUsersList.joinToString(" │ ") { user ->
                    buildString {
                        append(user.user.nickname)
                        append("(")
                        append(user.user.id)
                        append(")")
                        when (user.linkType) {
                            1 -> append(" 视频连线")
                            2 -> append(" 语音连线")
                        }
                        if (user.content.hasLinkmicContent() && user.content.linkmicContent.hostName.isNotBlank()) {
                            append(" ")
                            append(user.content.linkmicContent.hostName)
                        }
                        if (user.silenceStatus == 1) append(" 静音")
                    }
                }
                logger.info("[连线状态同步] {} 位连线用户：{}", sync.linkedUsersCount, users)
            }

            "LotteryInfoSyncData" -> {
                val sync = LiveProto.LotteryInfoSyncData.parseFrom(payload)
                if (sync.lotteryType == 1L) {
                    logger.info(
                        "[福袋同步] {} 个，{} 钻，{} 人参与，开始={}，开奖={}",
                        sync.luckyCount,
                        sync.prizeCount,
                        sync.candidateTotalCount,
                        sync.startTime,
                        sync.drawTime,
                    )
                } else {
                    logger.debug("[房间同步] key={}, version={}, payloadBytes={}", syncKey, message.version, payload.size())
                }
            }

            "HighlightContainerSyncData" -> {
                val sync = LiveProto.HighlightContainerSyncData.parseFrom(payload)
                sync.highlightItemsList
                    .filter { it.dataType == 4 }
                    .forEach { item ->
                        val comment = item.commentData
                        logger.info("[置顶评论同步] {}：{}", comment.nickName, comment.content)
                    }
            }

            "DoubleLikeSyncData" -> {
                val sync = LiveProto.DoubleLikeSyncData.parseFrom(payload)
                val text = sync.normalDisplayText.defaultPattern.ifBlank { sync.selfDisplayText.defaultPattern }
                if (text.isNotBlank()) logger.info("[双倍点赞] {}", text)
            }

            "PreviewPromotionSyncData" -> {
                val sync = LiveProto.PreviewPromotionSyncData.parseFrom(payload)
                if (sync.type == 2L && sync.luckyMoney.text.isNotBlank()) {
                    logger.info("[红包信息同步] {}", sync.luckyMoney.text)
                } else if (sync.text.isNotBlank()) {
                    logger.info("[房间预告同步] {}", sync.text)
                }
            }

            else -> {
                logger.info("[房间同步] key={}, version={}, payloadBytes={}", syncKey, message.version, payload.size())
            }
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
