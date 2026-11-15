// SNTP query over UDP port 123 (ports Link/NTPClient.swift, companion clock.ntp_time); the packet is built and read by
// the kit's MeterClock.  A DatagramSocket on the IO dispatcher: one request, one answer, a receive timeout of 3 s.

package io.github.zombu4.meter121.link

import io.github.zombu4.meter121.kit.MeterClock
import io.github.zombu4.meter121.kit.addingTimeInterval
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.time.Instant

object NTPClient {
    /** The answer of a server: its time now, the offset of the phone's clock and the round trip. */
    data class Answer(
        val now: Instant,        // the server's time now
        val offset: Double,      // server - phone clock, s
        val delay: Double,       // round trip, s
    )

    sealed class Failure(message: String) : Exception(message) {
        class NoAnswer(server: String) : Failure("NTP server $server does not answer")
        class Bad(server: String) : Failure("NTP server $server: not a usable answer")
    }

    /** Seconds since 1970 now, as the Swift code's Date().timeIntervalSince1970. */
    private fun nowSeconds(): Double {
        val t = Instant.now()
        return t.epochSecond.toDouble() + t.nano / 1e9
    }

    @Throws(Failure::class)
    suspend fun query(server: String, timeout: Double = 3.0): Answer = withContext(Dispatchers.IO) {
        val answer: Triple<ByteArray, Double, Double> = try {
            val address = InetAddress.getByName(server)
            DatagramSocket().use { socket ->
                socket.soTimeout = (timeout * 1000).toInt().coerceAtLeast(1)
                socket.connect(address, 123)
                val t1 = nowSeconds()
                val request = MeterClock.ntpRequest(t1)
                socket.send(DatagramPacket(request, request.size))
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val t4 = nowSeconds()
                Triple(buffer.copyOf(packet.length), t1, t4)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw Failure.NoAnswer(server)
        }
        try {
            val r = MeterClock.ntpParse(answer.first, answer.second, answer.third)
            Answer(Instant.now().addingTimeInterval(r.offset), r.offset, r.delay)
        } catch (e: MeterClock.NTPError) {
            throw Failure.Bad(server)
        }
    }
}
