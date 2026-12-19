package cn.vectory.syncplayer.domain.io

import java.io.Closeable

/** 随机读句柄（seek/read 串行性由调用方持锁保证）。 */
interface SeekableReadHandle : Closeable {
    fun seek(position: Long)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun size(): Long
}
