/*
 * MIT License
 *
 * Copyright (c) 2025 Jonathan Glanz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.tfv.deskflow.client.manager

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.tfv.deskflow.client.ClientEventBus
import org.tfv.deskflow.client.events.MessagesEvent
import org.tfv.deskflow.client.io.msgs.ClipboardDataMessage
import org.tfv.deskflow.client.io.msgs.ClipboardMessage
import org.tfv.deskflow.client.io.msgs.EnterMessage
import org.tfv.deskflow.client.io.msgs.LeaveMessage
import org.tfv.deskflow.client.io.msgs.Message
import org.tfv.deskflow.client.models.ClipboardData
import org.tfv.deskflow.client.models.ServerTarget
import org.tfv.deskflow.client.net.FullDuplexSocket

class ClipboardSendManagerTest {

  private val clip =
    ClipboardData(
      0,
      0,
      mapOf(
        ClipboardData.Format.Text to
          ClipboardData.Variant(ClipboardData.Format.Text, "hello".toByteArray())
      ),
    )

  @AfterEach fun clearPending() = ClipboardSendManager.clearPendingClipboardDataMessages()

  @Test
  fun activeScreenHoldsDataUntilLeave() {
    val sent = mutableListOf<Message>()
    ClipboardSendManager.sendClipboard(clip, 420, { true }, sent::add)

    assertEquals(listOf(420, 420), sent.map { (it as ClipboardMessage).sequenceNumber })
    val pending = ClipboardSendManager.popPendingClipboardDataMessages()!!
    assertTrue(pending.isNotEmpty() && pending.all { it.sequenceNumber == 420 })
  }

  @Test
  fun inactiveScreenSendsDataAfterGrab() {
    val sent = mutableListOf<Message>()
    ClipboardSendManager.sendClipboard(clip, 7, { false }, sent::add)

    assertTrue(sent.take(2).all { it is ClipboardMessage })
    assertTrue(sent.size > 2 && sent.drop(2).all { it is ClipboardDataMessage })
    assertNull(ClipboardSendManager.popPendingClipboardDataMessages())
  }

  /** A restarted app must use the server's number, or the server ignores its clipboard. */
  @Test
  @Timeout(20, unit = TimeUnit.SECONDS)
  fun newConnectionUsesSequenceNumberFromEnter() {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
      val socket = FullDuplexSocket("127.0.0.1", server.localPort, false)
      val handler = MessageHandler(socket, ServerTarget("test", "127.0.0.1", server.localPort))
      try {
        socket.start()
        server.accept().use { peer ->
          while (!socket.isConnected) Thread.sleep(5)
          ClientEventBus.emit(MessagesEvent(listOf(EnterMessage(sequenceNumber = 420))))
          while (!handler.isScreenActive) Thread.sleep(5)
          ClipboardSendManager.sendClipboard(handler, clip)
          ClientEventBus.emit(MessagesEvent(listOf(LeaveMessage())))

          // Two grabs, then start/data/end for each of the two clipboards.
          val input = DataInputStream(peer.getInputStream())
          val received =
            List(8) {
              val frame = ByteArray(input.readInt()).also(input::readFully)
              val body = DataInputStream(frame.inputStream(4, frame.size - 4))
              body.readByte()
              String(frame, 0, 4) to body.readInt()
            }
          assertEquals(List(2) { "CCLP" to 420 } + List(6) { "DCLP" to 420 }, received)
        }
      } finally {
        handler.dispose()
        socket.dispose()
      }
    }
  }
}
