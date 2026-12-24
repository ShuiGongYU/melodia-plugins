package com.melodia.discordpresence

import java.io.Closeable
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path

private const val ENDPOINT_COUNT = 10
private const val READ_CHUNK_SIZE = 8192

internal interface IpcTransport : Closeable {
    // Windows 管道在对端退出后仍返回 0，断线只能靠写入发现
    fun available(): Long
    fun read(target: ByteArray)
    fun write(data: ByteArray)
}

internal fun interface IpcConnector {
    fun open(): IpcTransport?
}

internal fun platformConnector(osName: String = System.getProperty("os.name").orEmpty()): IpcConnector? = when {
    osName.startsWith("Windows", ignoreCase = true) -> WindowsPipeConnector
    // java.io.tmpdir 在 macOS 上固定是用户临时目录，不受终端里改过的 TMPDIR 影响
    osName.startsWith("Mac", ignoreCase = true) -> UnixSocketConnector(Path.of(System.getProperty("java.io.tmpdir")))
    else -> null
}

// JDK 会把官方文档的 \\?\ 前缀规范化成相对路径，这里必须用 \\.\
internal object WindowsPipeConnector : IpcConnector {
    override fun open(): IpcTransport? {
        for (index in 0 until ENDPOINT_COUNT) {
            try {
                return PipeTransport(RandomAccessFile("\\\\.\\pipe\\discord-ipc-$index", "rw"))
            } catch (e: FileNotFoundException) {
                continue
            }
        }
        return null
    }
}

// 同步句柄上的阻塞读会卡住写，所以先查可读字节，读写都放在同一线程
private class PipeTransport(private val file: RandomAccessFile) : IpcTransport {
    override fun available(): Long = file.length()
    override fun read(target: ByteArray) = file.readFully(target)
    override fun write(data: ByteArray) = file.write(data)
    override fun close() = file.close()
}

internal class UnixSocketConnector(private val directory: Path) : IpcConnector {
    override fun open(): IpcTransport? {
        for (index in 0 until ENDPOINT_COUNT) {
            try {
                val address = UnixDomainSocketAddress.of(directory.resolve("discord-ipc-$index"))
                return SocketTransport(SocketChannel.open(address))
            } catch (e: IOException) {
                continue
            }
        }
        return null
    }
}

// 通道查不到可读字节数，只能先非阻塞读进缓冲；写入仍用阻塞模式，保证整帧写完
private class SocketTransport(private val channel: SocketChannel) : IpcTransport {
    private val chunk = ByteBuffer.allocate(READ_CHUNK_SIZE)
    private var buffered = ByteArray(0)

    override fun available(): Long {
        channel.configureBlocking(false)
        var count = 0
        while (buffered.size < MAX_FRAME_SIZE) {
            count = channel.read(chunk.clear())
            if (count <= 0) break
            buffered += chunk.array().copyOf(count)
        }
        channel.configureBlocking(true)
        if (count < 0 && buffered.isEmpty()) throw EOFException("Discord 已关闭连接")
        return buffered.size.toLong()
    }

    override fun read(target: ByteArray) {
        if (target.size > buffered.size) throw EOFException("缓冲数据不足")
        buffered.copyInto(target, 0, 0, target.size)
        buffered = buffered.copyOfRange(target.size, buffered.size)
    }

    override fun write(data: ByteArray) {
        val source = ByteBuffer.wrap(data)
        while (source.hasRemaining()) channel.write(source)
    }

    override fun close() = channel.close()
}
