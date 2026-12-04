package com.example.btswitch

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * NetFrame —— TCP 报文的帧编解码（收发）。
 *
 * 职责：只做"字节 ↔ JSON 字符串"这一层，管住帧格式，不管 JSON 里有什么字段。
 * 帧格式（与电脑端 computer/net/protocol.py 严格对齐）：
 *   ┌────────────────────┬──────────────────────────┐
 *   │ 4 字节长度（大端）  │  N 字节 UTF-8 JSON 正文    │
 *   └────────────────────┴──────────────────────────┘
 *
 * 为什么带长度前缀：TCP 是字节流，没有"一条消息"的边界——两次 send 可能被合并成一次收到
 * （粘包），一次 send 也可能分几次收到（拆包）。先读 4 字节拿到正文长度，才知道该读多少字节，
 * 这就是解决粘包 / 拆包的标准做法。
 *
 * 依赖：无（纯 Java 标准库，不依赖 Shizuku）。
 * 副作用：send 会真实写入网络流，read 会阻塞地从流里读数据。
 *
 * 线程安全：send 本身不是线程安全的——多个线程同时往同一个 OutputStream 写会把帧交错写坏。
 *          并发写由上层 NetClient 加锁串行化，本类不处理。
 */
object NetFrame {

    /** 单帧正文最大字节数，与电脑端 protocol.py 的 MAX_FRAME_BYTES 对齐，超过视为畸形包。 */
    private const val MAX_FRAME_BYTES = 65535

    /**
     * 发送：把一条 JSON 字符串编码成帧后写入输出流。
     *
     * 作用：算 UTF-8 字节数 N → 先写 4 字节大端 N → 再写 N 字节正文。
     * 入参：
     *   out (OutputStream)：已连接的 socket 输出流。
     *   json (String)：要发送的 JSON 字符串（调用方保证是合法的 JSON 对象）。
     * 返回：无。
     * 异常：IllegalArgumentException——正文超过 65535 字节（正常消息不可能这么长，属编程错误）。
     * 依赖：无。
     * 副作用：写入网络流；flush 把数据立刻推进底层发送缓冲。
     * 注意：多线程并发调用本方法需调用方先加锁（见类头注释）。
     */
    fun send(out: OutputStream, json: String) {
        // UTF-8 字节数才是"正文长度"，不能拿字符数算——中文一个字符占 3 字节。
        val body = json.toByteArray(Charsets.UTF_8)
        require(body.size <= MAX_FRAME_BYTES) { "帧过大：${body.size} 字节，超过上限 $MAX_FRAME_BYTES" }

        // 4 字节大端无符号整数表示长度（与 Python 的 struct.pack(">I", n) 一致）。
        val lenBytes = ByteBuffer.allocate(4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(body.size)
            .array()

        out.write(lenBytes)
        out.write(body)
        out.flush()
    }

    /**
     * 接收：从输入流读出一帧完整消息，返回 JSON 字符串。
     *
     * 作用：先循环读满 4 字节拿长度 N，再循环读满 N 字节正文，解码成字符串。
     * 入参：input (InputStream)：已连接的 socket 输入流。
     * 返回 (String)：这一帧的 JSON 字符串（未解析，解析交给 NetClient）。
     * 异常：
     *   EOFException——读长度或正文时对端关闭了连接（read 返回 -1）。
     *   IllegalArgumentException——长度字段非法（负数或超过 65535），视为畸形包。
     * 依赖：readFully()。
     * 副作用：阻塞读网络流，直到读满一帧。
     */
    fun read(input: InputStream): String {
        // 先读 4 字节长度头
        val lenBuf = readFully(input, 4)
        // 按大端解析成 Int；in 0..MAX 同时挡掉了负数（恶意长度字段）和超长帧
        val n = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int
        require(n in 0..MAX_FRAME_BYTES) { "帧长度非法：$n" }

        // 再按长度读正文，UTF-8 解码（中文原样保留，与 Python ensure_ascii=False 一致）
        return String(readFully(input, n), Charsets.UTF_8)
    }

    /**
     * 从流里精确读满 n 字节才返回（处理 TCP 拆包的核心）。
     *
     * 作用：InputStream.read(buf, off, len) 单次不一定读满 len 字节（网络数据是分段到的），
     *       所以必须循环累加，直到正好凑齐 n 字节。
     * 入参：
     *   input (InputStream)：socket 输入流。
     *   n (Int)：要读满的字节数。
     * 返回 (ByteArray)：恰好 n 字节。
     * 异常：EOFException——还没读满 n 字节对端就关闭了（read 返回 -1）。
     * 依赖：无。
     * 副作用：阻塞读网络流。
     */
    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0  // 已经读到的字节数
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) {
                // read 返回 -1 = 对端正常关闭连接（close / 断网），不是"暂时没数据"
                throw EOFException("对端关闭了连接")
            }
            off += r
        }
        return buf
    }
}
