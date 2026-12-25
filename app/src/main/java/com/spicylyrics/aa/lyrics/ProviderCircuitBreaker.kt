package com.spicylyrics.aa.lyrics

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight per-host circuit breaker: if a mirror/endpoint times out or fails to connect,
 * skips it for 10 minutes so dead hosts never stall lyrics loading by 4-8s on every song.
 */
object ProviderCircuitBreaker {

    private val COOLDOWN_MS = TimeUnit.MINUTES.toMillis(10)
    private val unhealthyUntilMs = ConcurrentHashMap<String, Long>()

    fun isHealthy(host: String): Boolean {
        val until = unhealthyUntilMs[host] ?: return true
        if (System.currentTimeMillis() >= until) {
            unhealthyUntilMs.remove(host)
            return true
        }
        return false
    }

    fun markUnhealthy(host: String) {
        unhealthyUntilMs[host] = System.currentTimeMillis() + COOLDOWN_MS
    }

    fun markHealthy(host: String) {
        unhealthyUntilMs.remove(host)
    }
}
