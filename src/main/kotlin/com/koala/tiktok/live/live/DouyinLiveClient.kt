package com.koala.tiktok.live.live

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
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
import java.util.Base64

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
    private val objectMapper = jacksonObjectMapper()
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
                when (message.action) {
                    1L, 2L -> message.common.displayText.defaultPattern
                        .takeIf { it.isNotBlank() }
                        ?.let { logger.info("[直播状态] {}", it) }
                    3L, 4L, 6L -> {
                        val tips = message.tips.ifBlank { "直播已结束" }
                        logger.info("[直播状态] {}", tips)
                        if (stopped.compareAndSet(false, true)) {
                            logger.info("Live broadcast ended: liveId={}, roomId={}", liveId, currentRoomId)
                            heartbeat?.cancel(true)
                            webSocket?.close(1000, "live ended")
                            onLiveEnded()
                        }
                    }
                    else -> logger.debug("[直播状态] 未知 action={}, tips={}", message.action, message.tips)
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
                val gender = when (message.user.gender) {
                    1 -> "男"
                    2 -> "女"
                    else -> "未知"
                }
                val userInfo = "${message.user.nickname}($gender,${message.user.payGrade.level},${message.user.fansClub.data.level}," +
                    "${message.user.followInfo.followingCount},${message.user.followInfo.followerCount})"
                val action = when (message.action) {
                    1L -> "进入"
                    2L -> "离开"
                    3L -> "禁言"
                    4L -> "解除禁言"
                    5L -> "设为管理员"
                    6L -> "取消管理员"
                    7L -> "踢出"
                    8L -> "分享进入"
                    9L -> "管理员禁言"
                    10L -> "管理员解除禁言"
                    11L -> "拉黑"
                    20L -> "关注"
                    else -> "action=${message.action}"
                }
                val text = message.common.displayText.defaultPattern
                logger.info("[成员] {} {}，{}{}", action, userInfo, text, if (message.memberCount > 0) "，人数=${message.memberCount}" else "")
            }

            "WebcastLikeMessage" -> {
                val message = LiveProto.LikeMessage.parseFrom(item.payload)
                logger.info("[点赞] SEC_UID = {} - {} 点赞了 {} 次", message.user.secUid, message.user.nickname, message.count)
                logger.info("[点赞] 点赞总数 = {}", message.total)
            }

            "WebcastSocialMessage" -> {
                val message = LiveProto.SocialMessage.parseFrom(item.payload)
                val text = message.common.displayText.defaultPattern
                val suffix = if (message.action == 1L && message.followCount > 0) "，主播当前粉丝 ${message.followCount}" else ""
                logger.info("[社交] {}{}", text.ifBlank { "action=${message.action}" }, suffix)
            }

            "WebcastRoomStatsMessage" -> {
                val message = LiveProto.RoomStatsMessage.parseFrom(item.payload)
                logger.info("[直播间统计] 在线观众 {}({})，短={}，长={}，显示值={}，总数={}",
                    message.displayMiddle.ifBlank { message.displayLong },
                    message.total,
                    message.displayShort,
                    message.displayLong,
                    message.displayValue,
                    message.total)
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
                logger.info("[表情包] SEC_UID = {} - {}", message.user.secUid,
                    message.emojiContent.defaultPattern.ifBlank { message.defaultContent })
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
                    redPacket.currency.replace("Diamond", "钻"),
                    readableTimestamp(redPacket.sendTime),
                    readableTimestamp(redPacket.expireTime),
                )
            }

            "WebcastLuckyBoxRewardMessage" -> {
                val message = LiveProto.LuckyBoxRewardMessage.parseFrom(item.payload)
                logger.info("[红包中奖结果] {} 人中奖：{}", message.rewardedUserIdCount, message.rewardedUserIdList.joinToString(" │ "))
            }

            "WebcastLotteryEventNewMessage" -> {
                val message = LiveProto.LotteryEventNewMessage.parseFrom(item.payload)
                val conditions = message.conditionsDetailList
                    .mapNotNull { lotteryConditionText(it) }
                    .let { values -> if (values.size > 1) values.filterNot { it == "默认参与" } else values }
                logger.info(
                    "[福袋] {} 个，{} {}，开奖时间 {}，参与条件：{}",
                    message.luckyCount,
                    message.prizeCount,
                    message.awardName,
                    readableTimestamp(message.lotteryDrawTime),
                    conditions.joinToString(" │ ").ifBlank { "未提供" },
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
                val candidateNum = parseJson(message.extra)?.path("candidate_num")?.asLong()
                logger.info("[福袋抽奖结果] {} 人中奖{}：{}",
                    message.userIdsCount,
                    candidateNum?.let { "，${it} 人参与" }.orEmpty(),
                    message.userIdsList.joinToString(" │ "))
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
                logger.info("[语音 {}s] {}：{} ({})", (message.audioDuration + 999) / 1000,
                    message.user.nickname, message.content, message.audioUrl)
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
                val text = message.textV2.displayItemsList
                    .filter { it.displayItemType == 2 }
                    .mapNotNull { it.textItem.text.defaultPattern.takeIf(String::isNotBlank) }
                    .firstOrNull()
                    ?: message.text.defaultPattern
                if (text.isNotBlank()) logger.info("[特效公告] {}", text)
            }

            "WebcastInRoomBannerMessage" -> {
                val message = LiveProto.InRoomBannerMessage.parseFrom(item.payload)
                handleInRoomBanner(message)
            }

            "WebcastRoomStreamAdaptationMessage" -> {
                val message = LiveProto.RoomStreamAdaptationMessage.parseFrom(item.payload)
                logger.info("[直播间适配] type={}, heightRatio={}", message.adaptationType, message.adaptationHeightRatio)
            }

            "WebcastTaskCenterEntranceMessage" -> {
                val message = LiveProto.TaskCenterEntranceMessage.parseFrom(item.payload)
                val extra = parseJson(message.extra)
                if (extra?.has("popularity_egg_panel") != true) {
                    logger.info("[任务中心] {}", extra?.toString() ?: message.extra)
                }
            }

            "WebcastRoomIndicatorMessage" -> {
                val message = LiveProto.RoomIndicatorMessage.parseFrom(item.payload)
                if (message.bizType == 3L || message.bizType == 9L) {
                    logger.info("[直播间加热] bizType={}, status={}", message.bizType, message.status)
                } else {
                    logger.debug("[直播间加热] 未知 bizType={}, status={}", message.bizType, message.status)
                }
            }

            "WebcastProfileViewMessage" -> {
                val message = LiveProto.ProfileViewMessage.parseFrom(item.payload)
                logger.info("[亲密度] {}{}", message.title.defaultPattern, message.subTitle.defaultPattern)
            }

            "WebcastItemShareMessage" -> {
                val message = LiveProto.ItemShareMessage.parseFrom(item.payload)
                val icon = message.itemStyle.icon.content.name
                logger.info("[分享内容] {} {}{}",
                    message.shareText.defaultPattern,
                    message.itemStyle.name,
                    icon.takeIf { it.isNotBlank() }?.let { " (icon=$it)" }.orEmpty())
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
                handleLinkMessage(message)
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
                if (message.type == 1 && message.hasReplyContent()) {
                    val rule = message.replyContent.auxiliaryData.ruleContent
                    logger.info("[PK 玩法] {} │ 规则：{}", content, rule)
                } else if (content.isNotBlank()) {
                    logger.info("[PK 玩法] type={}, {}", message.type, content)
                }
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
                val armies = message.userArmiesMapMap.entries.joinToString(" ┃ ") { (captainId, team) ->
                    val members = team.userArmiesList.joinToString(" │ ") { "${it.nickname}(${it.score})" }.ifBlank { "(空)" }
                    "$captainId：$members"
                }
                logger.info("[PK 战队] {}", armies)
            }

            "LinkMicBattleMethod", "WebcastLinkMicBattleMethod" -> {
                val message = LiveProto.LinkMicBattleMethod.parseFrom(item.payload)
                val users = message.userInfosMap.values.joinToString(" │ ") { info ->
                    val streak =
                        info.consecutiveRecord
                            .takeIf { it.consecutiveCount > 1 }
                            ?.let {
                                val result = if (it.battleResultType == 1) "连胜" else if (it.battleResultType == 2) "连败" else "连战"
                                "$result×${it.consecutiveCount}"
                            }
                    listOfNotNull(
                        info.user.nickname.takeIf { it.isNotBlank() },
                        info.userImgFlipInfo.pkStageDesc.takeIf { it.isNotBlank() },
                        streak,
                    )
                        .joinToString(" ")
                        .let { "$it(${info.user.id})" }
                }
                logger.info(
                    "[PK] battleId={}, {}，由 {} 发起",
                    message.battleSettings.battleId,
                    users,
                    message.battleSettings.initiatorId,
                )
            }

            "LinkMicBattleFinishMethod", "WebcastLinkMicBattleFinishMethod" -> {
                val message = LiveProto.LinkMicBattleFinishMethod.parseFrom(item.payload)
                val scores = message.battleScoresList.joinToString(" │ ") { "${it.userId}: ${it.score}" }
                logger.info("[PK 结束分数] {}", scores)
                parseBattleFinishData(message.battleSettings.lynxData)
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
                    if (it.type == 9) {
                        handleGroupLiveChallenge(it.containerPayload)
                    } else {
                        logger.info("[团播] container type={}, payload={}", it.type, it.containerPayload)
                    }
                }
            }

            else -> {}
        }
    }

    private fun handleLinkMessage(message: LiveProto.LinkMessage) {
        fun formatUser(user: LiveProto.LinkerListUser): String {
            val parts = mutableListOf("${user.user.nickname}(${user.user.id})")
            if (user.content.hasLinkmicContent() && user.content.linkmicContent.hostName.isNotBlank()) {
                parts += user.content.linkmicContent.hostName
            }
            if (user.linkType == 2) parts += "语音连线"
            if (user.silenceStatus == 1) parts += "静音"
            return parts.joinToString(" ")
        }

        fun logUsers(label: String, users: List<LiveProto.LinkerListUser>) {
            if (users.isNotEmpty()) logger.info("[连线 {}] {}位：{}", label, users.size, users.joinToString(" │ ") { formatUser(it) })
        }

        when (message.contentCase) {
            LiveProto.LinkMessage.ContentCase.LINKEDLISTCHANGECONTENT ->
                logUsers("变化", message.linkedListChangeContent.linkedUsersList)
            LiveProto.LinkMessage.ContentCase.SWITCHSCENECONTENT ->
                logUsers("切换场景", message.switchSceneContent.switchSceneData.linkedUsersList)
            LiveProto.LinkMessage.ContentCase.ENTERCONTENT -> {
                val entered = message.enterContent.linkerContentMapMap.values.flatMap { it.linkedUsersList }
                logUsers("入场", entered)
                logUsers("变化", message.enterContent.linkedUsersList)
            }
            LiveProto.LinkMessage.ContentCase.UPDATEUSERCONTENT ->
                logUsers("变化", message.updateUserContent.linkedUsersList)
            LiveProto.LinkMessage.ContentCase.LEAVECONTENT ->
                logUsers("离场", message.leaveContent.linkedUsersList)
            LiveProto.LinkMessage.ContentCase.AUDIENCEWAITINGLISTCHANGE ->
                logger.info("[连线 等待连线] {}位观众等待连线", message.audienceWaitingListChange.totalWaitingCnt)
            else ->
                logger.info("[连线] messageType={}, linkerId={}, scene={}, content={}", message.messageType, message.linkerId, message.scene, message.contentCase)
        }
    }

    private fun handleInRoomBanner(message: LiveProto.InRoomBannerMessage) {
        val extra = parseJson(message.extra)
        if (extra == null || !extra.isObject) {
            logger.info("[播间横幅] position={}, actionType={}, extra={}", message.position, message.actionType, message.extra)
            return
        }
        if (extra.path("unique_key").asText() == "wishList") {
            val wishes = parseJson(extra.path("wishList").asText())
                ?.path("wish_banner_data")
                ?.path("banner_wish_list")
                ?.map { wish ->
                    val items = wish.path("wish_info_list").map { item ->
                        "${item.path("wish_info_extra").path("gift_alias").asText()}(${item.path("wish_info_extra").path("diamond_count").asText()}钻) " +
                            "${item.path("current_progress").asLong(0)}/${item.path("target_progress").asLong(0)}"
                    }
                    "${wish.path("wish_name").asText()}：${items.joinToString(" │ ")}"
                }
                .orEmpty()
            if (wishes.isNotEmpty()) {
                logger.info("[横幅 心愿单] {}", wishes.joinToString(" ┃ "))
                return
            }
        }
        val known = extra.fieldNames().asSequence().filter {
            it.matches(Regex("\\d{2}v_\\d+")) ||
                it in setOf("gift_flower", "accompany_indicator", "fansclub_party", "fansclub_clublevel_banner_v2", "cube_pkweek", "giftwall_mission_group_live")
        }.toList()
        if (known.isNotEmpty()) {
            logger.info("[横幅] position={}, actionType={}, 类型={}", message.position, message.actionType, known.joinToString("、"))
        } else {
            logger.info("[播间横幅] position={}, actionType={}, extra={}", message.position, message.actionType, message.extra)
        }
    }

    private fun parseBattleFinishData(lynxData: String) {
        val root = parseJson(lynxData) ?: return
        val finishData = root.path("battle_finish_data")
        if (!finishData.isObject) return
        val values = finishData.fields().asSequence().map { (userId, data) ->
            "$userId: ${data.path("summary_value").asText("（未知）")}"
        }.toList()
        if (values.isNotEmpty()) logger.info("[PK 结束音浪] {}", values.joinToString(" │ "))
    }

    private fun handleGroupLiveChallenge(payload: String) {
        val root = parseJson(payload)
        if (root == null) {
            logger.info("[团播] container type=9, payload={}", payload)
            return
        }
        val users = root.path("challenge_user_infos").map { info ->
            "${info.path("user").path("nickname").asText()}(${info.path("score").asLong(0)})"
        }
        logger.info(
            "[团播] {} 总进度：{}/{} {}",
            root.path("title").asText(),
            root.path("total_score").asLong(0),
            root.path("target_score").asLong(0),
            users.joinToString(" │ "),
        )
    }

    private fun parseJson(value: String): JsonNode? =
        value.takeIf { it.isNotBlank() }?.let {
            runCatching { objectMapper.readTree(it) }.getOrNull()
        }

    private fun lotteryConditionText(condition: LiveProto.LotteryCondition): String? =
        when (condition.type) {
            3 -> "发送评论${condition.content.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()}"
            4 -> "赠送礼物${condition.giftName.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}"
            5 -> "加入粉丝团"
            6 -> "默认参与"
            7 -> "粉丝团等级 ${condition.minFansLevel}"
            8 -> "点亮粉丝团"
            9 -> "分享直播间"
            10 -> "助力心愿单"
            11 -> "会员"
            50 -> "自定义"
            51 -> "唱歌"
            52 -> "互动"
            else -> condition.description.takeIf { it.isNotBlank() } ?: "条件 type=${condition.type}"
        }

    private fun readableTimestamp(value: Long): String {
        if (value <= 0) return "0"
        val millis = if (value < 10_000_000_000L) value * 1000 else value
        return java.time.Instant.ofEpochMilli(millis).toString()
    }

    private fun isTimestampActive(value: Long, graceMillis: Long = 0): Boolean =
        value == 0L || readableTimestampMillis(value) + graceMillis > System.currentTimeMillis()

    private fun readableTimestampMillis(value: Long): Long =
        if (value < 10_000_000_000L) value * 1000 else value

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
                logger.info(
                    "[连线状态同步] {} 位连线用户：{}，分组={}，版本={}，占位符={}",
                    sync.linkedUsersCount,
                    users,
                    sync.linkerContentMapMap.size,
                    sync.version,
                    sync.placeholder,
                )
                logger.debug(
                    "[连线状态同步详情] 场景={}, 布局={}, 主播数上限={}, 锁定位置={}, 位置={}, UI特性={}",
                    sync.linkerBaseInfo.scene,
                    sync.linkerBaseInfo.uiLayout,
                    sync.linkerBaseInfo.maxMemberCount,
                    sync.lockedPositionsCount,
                    sync.positionsCount,
                    sync.clientUiInfo.uiFeatureListList,
                )
            }

            "LotteryInfoSyncData" -> {
                val sync = LiveProto.LotteryInfoSyncData.parseFrom(payload)
                if (sync.lotteryType == 1L) {
                    val expired = sync.drawTime > 0 && sync.drawTime * 1000 <= System.currentTimeMillis()
                    logger.info(
                        "[福袋同步] {} 个，{} 钻，{} 人参与，开始={}，开奖={}{}",
                        sync.luckyCount,
                        sync.prizeCount,
                        sync.candidateTotalCount,
                        readableTimestamp(sync.startTime),
                        readableTimestamp(sync.drawTime),
                        if (expired) "（已过期）" else "",
                    )
                } else {
                    logger.debug("[房间同步] key={}, version={}, payloadBytes={}", syncKey, message.version, payload.size())
                }
            }

            "HighlightContainerSyncData" -> {
                val sync = LiveProto.HighlightContainerSyncData.parseFrom(payload)
                sync.highlightItemsList.forEach { item ->
                    if (item.dataType != 4) {
                        logger.debug("[置顶同步] 未知 dataType={}, endTime={}", item.dataType, item.endTime)
                    } else if (isTimestampActive(item.endTime)) {
                        val comment = item.commentData
                        logger.info("[置顶评论同步] {}：{}", comment.nickName, comment.content)
                    }
                    }
            }

            "DoubleLikeSyncData" -> {
                val sync = LiveProto.DoubleLikeSyncData.parseFrom(payload)
                val text = sync.normalDisplayText.defaultPattern.ifBlank { sync.selfDisplayText.defaultPattern }
                logger.info("[双倍点赞] {}", text.ifBlank { "状态已同步" })
            }

            "PreviewPromotionSyncData" -> {
                val sync = LiveProto.PreviewPromotionSyncData.parseFrom(payload)
                val active = isTimestampActive(sync.luckyMoney.displayEndAt, 10_000)
                if (sync.type == 2L && active && sync.luckyMoney.text.isNotBlank()) {
                    logger.info("[红包信息同步] {}", sync.luckyMoney.text)
                } else if (sync.text.isNotBlank()) {
                    logger.info("[房间预告同步] {}", sync.text)
                }
            }

            else -> {
                logger.info(
                    "[房间同步] key={}, version={}, payloadBytes={}, payload={}",
                    syncKey,
                    message.version,
                    payload.size(),
                    readablePayload(payload.toByteArray()),
                )
            }
        }
    }

    private fun readablePayload(payload: ByteArray): String {
        val text = payload.toString(Charsets.UTF_8).trim()
        return if (text.isNotBlank() && text.all { it == '\n' || it == '\r' || it == '\t' || it.code in 32..126 }) {
            text
        } else {
            "base64:${Base64.getEncoder().encodeToString(payload)}"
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
            "[礼物] SEC_UID = {} - {} 送给 {} - {} {} x {}{} [ {} 钻石，本场总音浪 {} ]",
            message.user.secUid,
            message.user.nickname,
            message.toUser.secUid,
            message.toUser.nickname,
            giftName,
            message.comboCount,
            if (message.repeatEnd != 0 && message.comboCount > 1) "（连击结束）" else "",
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

}
