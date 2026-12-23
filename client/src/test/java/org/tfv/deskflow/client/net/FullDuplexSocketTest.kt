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

package org.tfv.deskflow.client.net

import java.io.DataInputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

@Timeout(60, unit = TimeUnit.SECONDS)
class FullDuplexSocketTest {

  @Test
  fun tlsKeepsMessageOrder(@TempDir dir: Path) {
    // SSLEngine.wrap() takes about 16 KB per call, so 40000 bytes needs several.
    tlsServerSocket(dir).use { assertDeliveredInOrder(it, true, listOf(40_000, 100, 40_000, 100)) }
  }

  @Test
  fun plaintextKeepsMessageOrder() {
    ServerSocket().use { assertDeliveredInOrder(it, false, listOf(40_000, 100, 40_000, 100)) }
  }

  @Test
  fun plaintextKeepsMessageOrderWithSlowReader() {
    ServerSocket().use {
      // Must be set before bind. Together with the late reader this fills the
      // socket buffers, so the large writes are partial.
      it.receiveBufferSize = 8 * 1024
      assertDeliveredInOrder(it, false, listOf(8_000_000, 100, 8_000_000, 100), readDelayMs = 500)
    }
  }

  /**
   * Sends messages of [sizes] bytes, each filled with its own marker byte, and
   * checks that the server reads them whole and in order. Afterwards the socket
   * thread must be idle, not spinning on a writable socket.
   */
  private fun assertDeliveredInOrder(
    server: ServerSocket,
    useTls: Boolean,
    sizes: List<Int>,
    readDelayMs: Long = 0,
  ) {
    server.soTimeout = 10_000
    server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
    val socket = FullDuplexSocket("127.0.0.1", server.localPort, useTls)
    val connected = CountDownLatch(1)
    socket.on { if (it is FullDuplexSocket.SocketEvent.ConnectEvent) connected.countDown() }
    try {
      socket.start()
      server.accept().use { peer ->
        peer.soTimeout = 10_000
        // Reading one byte also drives the server side of the TLS handshake.
        val input = DataInputStream(peer.getInputStream())
        socket.send(byteArrayOf(0))
        assertEquals(0, input.read())
        assertTrue(connected.await(10, TimeUnit.SECONDS))

        sizes.forEachIndexed { i, size -> socket.send(ByteArray(size) { (i + 1).toByte() }) }
        Thread.sleep(readDelayMs)
        val received = ByteArray(sizes.sum()).also(input::readFully)

        assertEquals(sizes.mapIndexed { i, size -> i + 1 to size }, runs(received))
        assertSocketThreadIdle()
      }
    } finally {
      socket.dispose()
    }
  }

  /** Run-length encodes [bytes] as (value, count), so a failure is readable. */
  private fun runs(bytes: ByteArray): List<Pair<Int, Int>> {
    val runs = mutableListOf<Pair<Int, Int>>()
    var start = 0
    for (i in 1..bytes.size) {
      if (i == bytes.size || bytes[i] != bytes[start]) {
        runs += bytes[start].toInt() to i - start
        start = i
      }
    }
    return runs
  }

  private fun assertSocketThreadIdle() {
    val thread =
      Thread.getAllStackTraces().keys.single {
        it.isAlive && it.name == FullDuplexSocket::class.java.simpleName
      }
    val threads = ManagementFactory.getThreadMXBean()
    Thread.sleep(100)
    val before = threads.getThreadCpuTime(thread.id)
    Thread.sleep(500)
    val usedMs = (threads.getThreadCpuTime(thread.id) - before) / 1_000_000
    assertTrue(usedMs < 250, "idle socket thread used $usedMs ms CPU in 500 ms")
  }

  /** Unbound TLS server socket with a throwaway self-signed RSA certificate. */
  private fun tlsServerSocket(dir: Path): ServerSocket {
    val password = "password"
    val store = dir.resolve("server.p12").toFile()
    val keytool =
      ProcessBuilder(
          File(System.getProperty("java.home"), "bin/keytool").path,
          "-genkeypair", "-alias", "server", "-dname", "CN=localhost",
          "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
          "-keystore", store.path, "-storepass", password,
        )
        .redirectErrorStream(true)
        .start()
    val output = keytool.inputStream.bufferedReader().readText()
    assertEquals(0, keytool.waitFor(), output)

    val keyStore = KeyStore.getInstance("PKCS12")
    store.inputStream().use { keyStore.load(it, password.toCharArray()) }
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keyManagers.init(keyStore, password.toCharArray())
    val context = SSLContext.getInstance("TLS")
    context.init(keyManagers.keyManagers, null, null)
    return context.serverSocketFactory.createServerSocket()
  }
}
