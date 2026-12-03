package com.koala.tiktok.live.live

interface LiveClient {
    fun start()

    fun stop()

    fun totalFanTickets(): Long? = null
}
