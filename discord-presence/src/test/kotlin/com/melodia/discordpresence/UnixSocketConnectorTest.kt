package com.melodia.discordpresence

import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Timeout

@Timeout(10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UnixSocketConnectorTest {
    private val directory: Path = Files.createTempDirectory("ipc")
    private val connector = UnixSocketConnector(directory)

    @AfterTest
    fun cleanUp() {
        directory.toFile().deleteRecursively()
    }

    private fun listen(index: Int): ServerSocketChannel =
        ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            .bind(UnixDomainSocketAddress.of(directory.resolve("discord-ipc-$index")))

    private fun SocketChannel.readFrame(): Pair<Int, String> {
        val header = readExactly(8).order(ByteOrder.LITTLE_ENDIAN)
        val op = header.getInt()
        return op to readExactly(header.getInt()).array().toString(Charsets.UTF_8)
    }

    private fun SocketChannel.readExactly(size: Int): ByteBuffer {
        val target = ByteBuffer.allocate(size)
        while (target.hasRemaining()) {
            if (read(target) < 0) throw IOException("连接提前关闭")
        }
        return target.flip()
    }

    @Test
    fun picksConnectorByPlatform() {
        assertIs<WindowsPipeConnector>(platformConnector("Windows 11"))
        assertIs<UnixSocketConnector>(platformConnector("Mac OS X"))
        assertNull(platformConnector("Linux"))
    }

    @Test
    fun returnsNullWithoutCreatingFiles() {
        assertNull(connector.open())
        assertEquals(0, Files.list(directory).use { it.count() })
    }

    @Test
    fun skipsStaleSocket() {
        listen(0).close()
        listen(1).use { assertNotNull(connector.open()).close() }
    }

    @Test
    fun buffersIncomingDataAndReportsPeerExit() {
        listen(0).use { server ->
            assertNotNull(connector.open()).use { link ->
                val peer = server.accept()
                assertEquals(0, link.available())

                val sent = ByteArray(20_000) { it.toByte() }
                peer.write(ByteBuffer.wrap(sent))
                peer.close()
                assertEquals(20_000, link.available())
                val head = ByteArray(8).also(link::read)
                val rest = ByteArray(19_992).also(link::read)
                assertContentEquals(sent, head + rest)
                assertFailsWith<IOException> { link.available() }
            }
        }
    }

    @Test
    fun clearsActivityWhenClosed() {
        listen(0).use { server ->
            val client = DiscordIpcClient("123", 42, SilentLogger, connector)
            client.update("""{"details":"歌"}""")
            client.start()
            server.accept().use { peer ->
                assertEquals(0, peer.readFrame().first)
                peer.write(ByteBuffer.wrap(encodeFrame(1, READY)))
                assertContains(peer.readFrame().second, """"activity":{"details":"歌"}""")

                client.close()
                assertContains(peer.readFrame().second, """"activity":null""")
            }
        }
    }
}
