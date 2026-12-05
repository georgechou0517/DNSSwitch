package com.dnsswitch.vpn.forward

import android.util.Log
import com.dnsswitch.vpn.PacketParser
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * TCP 透明转发（精简用户态 TCP 终结点）。
 *
 * 我们扮演"服务器"与客户端（本机 App 或下游设备）完成握手，同时用一条 `protect()` 过的
 * 真实 socket 连到原始目的地址，在两段之间做双向转发。因为两段的序号空间独立，
 * 必须自己维护一套序号：对客户端用 [iss] 起始的发送序号，对上游则完全交给内核 socket。
 *
 * 覆盖范围：SYN/SYN-ACK、数据搬运与 ACK、接收窗口限速、重复 ACK / RTO 重传、
 * 半关闭（FIN）与 RST、空闲回收。不做的：窗口缩放、SACK、拥塞控制、乱序重排
 * （乱序包直接丢弃，由客户端重传）——这些对"本机 + 一两个下游设备"的场景收益很低。
 */
internal class TcpRelay(
    private val writeToTun: (ByteArray) -> Unit,
    private val protector: (Socket) -> Boolean,
    /** 向 UI 日志层报告值得记录的事件（已限流，不会刷屏） */
    private val onEvent: (String) -> Unit = {}
) {

    private companion object {
        const val TAG = "DNSSwitch"

        /** 单段最大载荷：1500 MTU − 20 IP − 20 TCP = 1460，留余量避免分片 */
        const val MSS = 1400
        const val WINDOW = 65535

        /**
         * 并发连接上限。
         *
         * 抖音 / 哔哩哔哩这类 App 的长连接 + keep-alive 极易累积上百条；用满后若直接 RST 新连接，
         * 表现就是「整个 App 上不了网」。所以用满时不再拒绝，而是淘汰最久未活动的那条。
         */
        const val MAX_CONN = 192

        /** 淘汰时优先挑空闲超过这个时长的连接——keep-alive 被断开是无害的 */
        const val EVICT_IDLE_MS = 30_000L
        const val MAX_PENDING_BYTES = 256 * 1024
        const val CONNECT_TIMEOUT_MS = 8000
        const val IDLE_TIMEOUT_MS = 300_000L
        const val RTO_INITIAL_MS = 300L
        const val RTO_MAX_MS = 5000L
        const val SYN_RTO_MS = 1000L
        const val GRACE_MS = 2000L

        /** 同类事件的最小上报间隔，避免日志被刷爆 */
        const val EVENT_INTERVAL_MS = 15_000L
    }

    private data class Key(val srcIp: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int)

    private class Chunk(val seq: Int, val data: ByteArray)

    private val conns = ConcurrentHashMap<Key, Conn>()
    private val io = Executors.newCachedThreadPool { r ->
        Thread(r, "tcp-relay").apply { isDaemon = true }
    }
    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "tcp-tick").apply { isDaemon = true }
        }

    private val evictedCount = AtomicLong()
    private val failedCount = AtomicLong()
    private val lastEventAt = AtomicLong(0)

    init {
        timer.scheduleWithFixedDelay({ tickAll() }, 100, 100, TimeUnit.MILLISECONDS)
    }

    /** 限流上报：同类事件 15 秒内只记一条 */
    private fun event(msg: String) {
        val now = System.currentTimeMillis()
        val prev = lastEventAt.get()
        if (now - prev >= EVENT_INTERVAL_MS && lastEventAt.compareAndSet(prev, now)) {
            onEvent(msg)
        }
    }

    fun handle(p: PacketParser.ParsedPacket) {
        val key = Key(
            PacketCodec.ipToInt(p.srcIp), p.srcPort,
            PacketCodec.ipToInt(p.dstIp), p.dstPort
        )
        val isSyn = p.tcpFlags and PacketCodec.FLAG_SYN != 0
        val isAck = p.tcpFlags and PacketCodec.FLAG_ACK != 0

        val existing = conns[key]
        if (existing != null) {
            if (existing.isClosing() && isSyn && !isAck) {
                // 客户端复用端口发起新连接，而旧连接还在收尾：必须让位，
                // 否则新 SYN 会被旧连接的收尾分支吞掉，握手永远完不成
                existing.closeNow()
            } else {
                existing.onPacket(p)
                return
            }
        }

        if (isSyn && !isAck) {
            if (conns.size >= MAX_CONN) evictOne()
            val conn = Conn(key, p)
            conns[key] = conn
            conn.start()
        } else {
            // 没有匹配连接的非 SYN 包：按关闭端口处理，回 RST 让对端快速失败
            sendRst(p)
        }
    }

    /** 连接数到顶时淘汰最久未活动的连接，给新连接腾位置（而不是粗暴拒绝） */
    private fun evictOne() {
        val now = System.currentTimeMillis()
        val victim = conns.values
            .filter { now - it.lastActiveTs() > EVICT_IDLE_MS }
            .minByOrNull { it.lastActiveTs() }
            ?: conns.values.minByOrNull { it.lastActiveTs() }
            ?: return
        evictedCount.incrementAndGet()
        victim.closeNow()
        event("转发连接数达上限 $MAX_CONN，已淘汰最久未活动的连接（空闲连接会被自动回收，通常无感）")
    }

    private fun sendRst(p: PacketParser.ParsedPacket) {
        runCatching {
            writeToTun(
                PacketCodec.tcpRstFor(
                    clientIp = p.srcIp,
                    clientPort = p.srcPort,
                    serverIp = p.dstIp,
                    serverPort = p.dstPort,
                    incomingSeq = p.tcpSeq.toInt(),
                    incomingAck = p.tcpAck.toInt(),
                    incomingFlags = p.tcpFlags,
                    incomingPayloadLen = p.tcpPayload.size
                )
            )
        }
    }

    private fun tickAll() {
        val now = System.currentTimeMillis()
        for (c in conns.values) {
            runCatching { c.tick(now) }
        }
    }

    private inner class Conn(val key: Key, p: PacketParser.ParsedPacket) {

        private val clientIp = p.srcIp
        private val serverIp = p.dstIp
        private val clientPort = p.srcPort
        private val serverPort = p.dstPort

        /** 我们对客户端使用的初始发送序号 */
        private val iss = (Math.random() * 0x3FFFFF00).toInt()
        private var sndUna = iss
        private var sndNxt = iss + 1
        private var rcvNxt = p.tcpSeq.toInt() + 1
        private var peerWindow = WINDOW

        @Volatile
        private var alive = true

        @Volatile
        private var closing = false

        @Volatile
        private var lastActive = System.currentTimeMillis()

        private val closedOnce = AtomicBoolean(false)
        private var socket: Socket? = null
        private var output: OutputStream? = null

        /** 已发出但未被确认的数据，按序号升序；首块起点可能早于 sndUna（部分确认） */
        private val pending = ArrayDeque<Chunk>()
        private val writeQueue = LinkedBlockingQueue<ByteArray>()
        private val queuedBytes = AtomicInteger()

        private var clientFin = false
        private var finSent = false
        private var finAcked = false
        private var synAcked = false
        private var outputClosed = false
        private var dupAcks = 0
        private var rto = RTO_INITIAL_MS
        private var lastProgress = System.currentTimeMillis()

        /** 上一次通告给客户端的接收窗口，用于判断是否需要补发窗口更新 */
        @Volatile
        private var lastWindow = WINDOW

        fun start() {
            synchronized(this) { sendSynAck() }
            io.execute { connectUpstream() }
        }

        private fun connectUpstream() {
            val s = Socket()
            try {
                if (!protector(s)) {
                    Log.w(TAG, "TCP 上游 socket 无法 protect，回 RST")
                    sendRstToClient()
                    closeNow()
                    return
                }
                s.tcpNoDelay = true
                s.connect(
                    InetSocketAddress(InetAddress.getByAddress(serverIp), serverPort),
                    CONNECT_TIMEOUT_MS
                )
                if (!alive) {
                    runCatching { s.close() }
                    return
                }
                socket = s
                output = s.getOutputStream()
                lastActive = System.currentTimeMillis()
                io.execute { writerLoop(s) }
                io.execute { readerLoop(s) }
            } catch (e: Exception) {
                failedCount.incrementAndGet()
                Log.d(TAG, "TCP 连接 ${describe()} 失败：${e.message}")
                event("转发连接失败：${ipString(serverIp)}:$serverPort（${e.message ?: e.javaClass.simpleName}）")
                runCatching { s.close() }
                if (alive) {
                    sendRstToClient()
                    closeNow()
                }
            }
        }

        private fun writerLoop(s: Socket) {
            val out = output ?: return
            try {
                while (alive) {
                    val data = writeQueue.poll(500, TimeUnit.MILLISECONDS)
                    if (data == null) {
                        // 客户端已半关闭且上行队列排空 → 关闭写方向，让服务端看到 EOF
                        if (clientFin && writeQueue.isEmpty() && !outputClosed) {
                            outputClosed = true
                            runCatching { s.shutdownOutput() }
                        }
                        continue
                    }
                    out.write(data)
                    out.flush()
                    queuedBytes.addAndGet(-data.size)
                    lastActive = System.currentTimeMillis()
                    // 积压排空后要把窗口放大回去，否则客户端会一直停在零窗口等不到更新
                    if (advertisedWindow() - lastWindow >= WINDOW / 4) sendAck()
                }
            } catch (e: Exception) {
                if (alive) {
                    Log.d(TAG, "TCP 上行写入失败 ${describe()}：${e.message}")
                    sendRstToClient()
                    closeNow()
                }
            }
        }

        private fun readerLoop(s: Socket) {
            val input = s.getInputStream()
            val buf = ByteArray(MSS)
            try {
                while (alive && !closing) {
                    val n = input.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) continue
                    lastActive = System.currentTimeMillis()
                    pushToClient(buf, n)
                }
                if (alive && !closing) onServerEof()
            } catch (e: Exception) {
                if (alive && !closing) {
                    Log.d(TAG, "TCP 下行读取失败 ${describe()}：${e.message}")
                    sendRstToClient()
                    closeNow()
                }
            }
        }

        /**
         * 通告给客户端的接收窗口 = 总窗口 − 尚未写进上游 socket 的积压。
         *
         * 我们是先 ACK 再异步写上游，如果不收窄窗口，服务端变慢时积压会无限增长，
         * 最后只能靠 MAX_PENDING_BYTES 直接 RST —— 正常的大文件上传会被误伤。
         */
        private fun advertisedWindow(): Int =
            (WINDOW - queuedBytes.get()).coerceIn(0, WINDOW)

        /** 把上游数据切成 ≤MSS 的段发给客户端，受客户端接收窗口限制 */
        private fun pushToClient(data: ByteArray, len: Int) {
            var off = 0
            while (off < len && alive && !closing) {
                var sent = 0
                synchronized(this) {
                    val allowance = peerWindow - (sndNxt - sndUna)
                    if (allowance > 0) {
                        val n = minOf(MSS, len - off, allowance)
                        if (n > 0) {
                            emit(data, off, n)
                            sent = n
                        }
                    }
                }
                if (sent == 0) {
                    // 客户端暂时不开窗（视频缓冲、解码忙）就继续等：
                    // 这里本来就是正确的背压，等久了由 300s 空闲回收兜底，
                    // 不能像之前那样 10 秒就断——那会把正在缓冲的视频流掐死。
                    Thread.sleep(10)
                } else {
                    off += sent
                }
            }
        }

        /** 调用方需持有锁 */
        private fun emit(data: ByteArray, off: Int, len: Int) {
            val payload = data.copyOfRange(off, off + len)
            val win = advertisedWindow()
            lastWindow = win
            writeToTun(
                PacketCodec.tcpSegment(
                    srcIp = serverIp, dstIp = clientIp,
                    srcPort = serverPort, dstPort = clientPort,
                    seq = sndNxt, ack = rcvNxt,
                    flags = PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH,
                    window = win, payload = payload
                )
            )
            pending.addLast(Chunk(sndNxt, payload))
            sndNxt += len
        }

        fun onPacket(p: PacketParser.ParsedPacket) {
            lastActive = System.currentTimeMillis()
            val flags = p.tcpFlags
            if (flags and PacketCodec.FLAG_RST != 0) {
                closeNow()
                return
            }
            if (closing) {
                // 收尾阶段仍回 ACK，避免客户端把正常关闭当成丢包
                if (p.tcpPayload.isNotEmpty() ||
                    flags and (PacketCodec.FLAG_FIN or PacketCodec.FLAG_SYN) != 0
                ) {
                    sendAck()
                }
                return
            }
            if (flags and PacketCodec.FLAG_SYN != 0 && flags and PacketCodec.FLAG_ACK == 0) {
                synchronized(this) { sendSynAck() } // SYN 重传：再回一次，幂等
                return
            }
            if (flags and PacketCodec.FLAG_ACK != 0) {
                onAck(p.tcpAck.toInt(), p.tcpWindow)
            }
            if (p.tcpPayload.isNotEmpty()) {
                onClientData(p)
            }
            if (flags and PacketCodec.FLAG_FIN != 0) {
                onClientFin()
            }
        }

        private fun onAck(ack: Int, window: Int) {
            var finished = false
            synchronized(this) {
                peerWindow = window
                if (!synAcked && ack == iss + 1) synAcked = true
                if (Seq.lt(ack, sndUna) || Seq.gt(ack, sndNxt)) return@synchronized
                if (Seq.lt(sndUna, ack)) {
                    sndUna = ack
                    while (pending.isNotEmpty()) {
                        val head = pending.peekFirst() ?: break
                        if (!Seq.lt(ack, head.seq + head.data.size)) pending.removeFirst()
                        else break
                    }
                    lastProgress = System.currentTimeMillis()
                    rto = RTO_INITIAL_MS
                    dupAcks = 0
                    if (finSent && ack == sndNxt) finAcked = true
                } else if (pending.isNotEmpty() || (finSent && !finAcked)) {
                    dupAcks++
                    if (dupAcks >= 3) {
                        dupAcks = 0
                        retransmit()
                    }
                }
                if (finAcked && clientFin) finished = true
            }
            if (finished) closeGracefully()
        }

        private fun onClientData(p: PacketParser.ParsedPacket) {
            val seq = p.tcpSeq.toInt()
            val payload = p.tcpPayload
            var accepted: ByteArray? = null
            synchronized(this) {
                if (seq == rcvNxt) {
                    rcvNxt += payload.size
                    accepted = payload
                } else if (Seq.lt(seq, rcvNxt) && Seq.lt(rcvNxt, seq + payload.size)) {
                    // 部分重叠：去掉已收到的前缀
                    val skip = rcvNxt - seq
                    accepted = payload.copyOfRange(skip, payload.size)
                    rcvNxt = seq + payload.size
                }
                // 完全重复或乱序的包：不写入上游，等客户端重传
            }
            val data = accepted
            if (data != null && data.isNotEmpty()) {
                if (queuedBytes.get() + data.size > MAX_PENDING_BYTES) {
                    Log.d(TAG, "TCP 上行积压超限，关闭 ${describe()}")
                    sendRstToClient()
                    closeNow()
                    return
                }
                queuedBytes.addAndGet(data.size)
                writeQueue.offer(data)
            }
            sendAck()
        }

        private fun onClientFin() {
            synchronized(this) {
                if (!clientFin) {
                    clientFin = true
                    rcvNxt += 1
                }
            }
            sendAck()
        }

        private fun onServerEof() {
            var finished = false
            synchronized(this) {
                if (!finSent) {
                    finSent = true
                    writeToTun(
                        PacketCodec.tcpSegment(
                            srcIp = serverIp, dstIp = clientIp,
                            srcPort = serverPort, dstPort = clientPort,
                            seq = sndNxt, ack = rcvNxt,
                            flags = PacketCodec.FLAG_FIN or PacketCodec.FLAG_ACK,
                            window = advertisedWindow(), payload = ByteArray(0)
                        )
                    )
                    sndNxt += 1
                }
                if (clientFin) finished = true
            }
            if (finished) closeGracefully()
        }

        /** 调用方需持有锁 */
        private fun sendSynAck() {
            writeToTun(
                PacketCodec.tcpSegment(
                    srcIp = serverIp, dstIp = clientIp,
                    srcPort = serverPort, dstPort = clientPort,
                    seq = iss, ack = rcvNxt,
                    flags = PacketCodec.FLAG_SYN or PacketCodec.FLAG_ACK,
                    window = advertisedWindow(), payload = ByteArray(0), mss = MSS
                )
            )
        }

        private fun sendAck() {
            synchronized(this) {
                if (!alive) return
                val win = advertisedWindow()
                lastWindow = win
                writeToTun(
                    PacketCodec.tcpSegment(
                        srcIp = serverIp, dstIp = clientIp,
                        srcPort = serverPort, dstPort = clientPort,
                        seq = sndNxt, ack = rcvNxt,
                        flags = PacketCodec.FLAG_ACK,
                        window = win, payload = ByteArray(0)
                    )
                )
            }
        }

        private fun sendRstToClient() {
            runCatching {
                writeToTun(
                    PacketCodec.tcpSegment(
                        srcIp = serverIp, dstIp = clientIp,
                        srcPort = serverPort, dstPort = clientPort,
                        seq = sndNxt, ack = rcvNxt,
                        flags = PacketCodec.FLAG_RST or PacketCodec.FLAG_ACK,
                        window = 0, payload = ByteArray(0)
                    )
                )
            }
        }

        /** 调用方需持有锁：从 sndUna 起重发一段（快速重传 / 超时重传共用） */
        private fun retransmit() {
            if (sndUna == iss) {
                sendSynAck()
                return
            }
            if (pending.isEmpty()) {
                if (finSent && !finAcked) {
                    writeToTun(
                        PacketCodec.tcpSegment(
                            srcIp = serverIp, dstIp = clientIp,
                            srcPort = serverPort, dstPort = clientPort,
                            seq = sndNxt - 1, ack = rcvNxt,
                            flags = PacketCodec.FLAG_FIN or PacketCodec.FLAG_ACK,
                            window = advertisedWindow(), payload = ByteArray(0)
                        )
                    )
                }
                return
            }
            val buf = ByteArray(MSS)
            var filled = 0
            var started = false
            for (c in pending) {
                val end = c.seq + c.data.size
                if (!started) {
                    if (!Seq.lt(sndUna, end)) continue
                    val from = if (Seq.lt(sndUna, c.seq)) 0 else sndUna - c.seq
                    val n = minOf(end - c.seq - from, MSS - filled)
                    if (n <= 0) continue
                    System.arraycopy(c.data, from, buf, filled, n)
                    filled += n
                    started = true
                } else {
                    val n = minOf(c.data.size, MSS - filled)
                    if (n <= 0) break
                    System.arraycopy(c.data, 0, buf, filled, n)
                    filled += n
                }
                if (filled >= MSS) break
            }
            if (filled > 0) {
                writeToTun(
                    PacketCodec.tcpSegment(
                        srcIp = serverIp, dstIp = clientIp,
                        srcPort = serverPort, dstPort = clientPort,
                        seq = sndUna, ack = rcvNxt,
                        flags = PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH,
                        window = advertisedWindow(), payload = buf.copyOf(filled)
                    )
                )
            }
        }

        /** 由共享定时器每 100ms 调用一次：空闲回收 + 超时重传 */
        fun tick(now: Long) {
            if (!alive) return
            if (!closing && now - lastActive > IDLE_TIMEOUT_MS) {
                closeNow()
                return
            }
            synchronized(this) {
                if (!alive || closing) return
                if (sndUna == iss) {
                    // SYN-ACK 未被确认
                    if (now - lastProgress > SYN_RTO_MS) {
                        sendSynAck()
                        lastProgress = now
                    }
                    return
                }
                if (sndUna != sndNxt || (finSent && !finAcked)) {
                    if (now - lastProgress > rto) {
                        retransmit()
                        rto = minOf(rto * 2, RTO_MAX_MS)
                        lastProgress = now
                    }
                }
            }
        }

        /** 双方 FIN 交换完毕后保留一小段时间，吸收迟到的 ACK/FIN */
        private fun closeGracefully() {
            if (closing) return
            closing = true
            io.execute {
                runCatching { Thread.sleep(GRACE_MS) }
                closeNow()
            }
        }

        fun closeNow() {
            if (!closedOnce.compareAndSet(false, true)) return
            alive = false
            closing = true
            runCatching { socket?.close() }
            writeQueue.clear()
            pending.clear()
            conns.remove(key)
        }

        /** 已进入收尾阶段（双方 FIN 后保留的 2 秒），端口复用时需要让位 */
        fun isClosing(): Boolean = closing

        fun lastActiveTs(): Long = lastActive

        private fun describe(): String =
            "${ipString(clientIp)}:$clientPort -> ${ipString(serverIp)}:$serverPort"
    }

    private fun ipString(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}." +
            "${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    fun activeCount(): Int = conns.size

    fun evictedCount(): Long = evictedCount.get()

    fun failedCount(): Long = failedCount.get()

    fun closeAll() {
        for (c in conns.values) c.closeNow()
        conns.clear()
        timer.shutdownNow()
        io.shutdownNow()
    }
}
