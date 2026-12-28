package com.dropit.core

import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLHandshakeException

/**
 * Converts technical network/TLS/bind exceptions into plain-language messages
 * safe to display on main UI screens (raw details go to logs only).
 */
object PlainError {
    fun forReceiverStart(t: Throwable, port: Int = Protocol.DEFAULT_PORT): String {
        val msg = (t.message ?: "").lowercase(Locale.ROOT)
        return when {
            t is BindException || "eaddrinuse" in msg || "address already in use" in msg ->
                "Another sharing app is using port $port. Close it and reopen CircleDrop."
            "permission" in msg || "eacces" in msg ->
                "Local network access is blocked. Allow nearby/local network permission and reopen CircleDrop."
            else ->
                "Could not start receiving on Wi-Fi. Check your connection and try again."
        }
    }

    fun forPairing(t: Throwable): String {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is FingerprintMismatchException) {
                return "Security warning: this device's identity changed. Nothing was sent."
            }
            cur = cur.cause
        }
        return when (t) {
            is UnknownHostException,
            is ConnectException,
            is NoRouteToHostException,
            is SocketTimeoutException,
            -> "Could not reach that device. Make sure CircleDrop is open on both devices on the same Wi-Fi."
            is SSLHandshakeException ->
                "Could not verify the device's secure connection. Make sure both apps are up to date."
            else ->
                "Could not connect to that device. Make sure it is open on the same Wi-Fi and try again."
        }
    }
}
