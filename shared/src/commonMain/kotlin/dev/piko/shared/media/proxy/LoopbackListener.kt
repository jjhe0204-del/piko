package dev.piko.shared.media.proxy

import dev.piko.shared.log.PikoLog
import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.withPikoLock
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.isClosed
import io.ktor.network.sockets.port
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * 回环服务（[PikoMediaProxy] 与 iOS 的 AVPlayer 桥）共用的监听管理。
 *
 * iOS 挂起应用后可能回收它的监听 socket：之后连接一律被拒（AVPlayer 报 NSURLErrorDomain -1004），
 * accept 却既不返回也不报错，[ServerSocket] 也不显示已关闭。于是每个新播放器都拿到一个没人应答的端口，
 * 直到用户杀掉应用重开。为此：
 * - [markPossiblySuspended]（应用进后台时）之后第一次取端口，先自连一次检查；
 * - [ensureHealthy]（回到前台时）立刻检查；
 * - 检查不通过就连选择器一起换掉；accept 已经失败就只换监听 socket。两种情况都**在原端口**重新监听，
 *   已经交给播放器的地址照样能用；原端口一直被占时才退回系统分配的新端口。
 */
internal class LoopbackListener(
    private val name: String,
    private val tag: String,
    private val dispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
    private val onConnection: suspend (socket: Socket, port: Int, manager: SelectorManager) -> Unit,
) {
    private val lock = Mutex()
    private var selector: SelectorManager? = null

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var lastPort = 0

    @Volatile
    private var checkPending = false

    @Volatile
    private var closed = false

    /** 自检：能不能连上自己。测试里换掉它，模拟“监听还在、连接却被拒”的状态。 */
    internal var aliveCheck: suspend (SelectorManager, Int) -> Boolean = ::acceptsLoopbackConnection

    /** 每（重新）监听一次加一，测试用来确认有没有重绑。 */
    @Volatile
    internal var bindCount = 0
        private set

    val activePort: Int? get() = runCatching { server?.takeUnless { it.isClosed }?.port }.getOrNull()

    /** 当前可用的端口；还没监听就开始监听。 */
    suspend fun port(): Int = lock.withLock {
        val current = server?.takeUnless { it.isClosed }
        val manager = selector
        if (current != null && manager != null) {
            if (!checkPending) return@withLock current.port
            checkPending = false
            if (aliveCheck(manager, current.port)) return@withLock current.port
            PikoLog.w(tag, "$name stopped answering on port ${current.port} (app was suspended?), listening again")
            server = null
            runCatching { current.close() }
            // 挂起后旧选择器也可能不再派发事件：一起换掉。关掉它时，上面排队待关的监听描述符也会被关掉，原端口随之空出。
            // 只在自检失败时换：accept 偶发失败（如描述符耗尽）时旧选择器上还有正在播放的连接，不能误伤。
            selector = null
            runCatching { manager.close() }
        }
        checkPending = false
        start()
    }

    /** 应用进后台时调：之后第一次取端口先检查监听还在不在。 */
    fun markPossiblySuspended() {
        if (lastPort > 0 && !closed) checkPending = true
    }

    /** 回到前台时调：监听过的立刻检查，失效就在原端口重新监听；从没监听过的什么也不做。 */
    suspend fun ensureHealthy() {
        if (lastPort == 0 || closed) return
        checkPending = true
        port()
    }

    fun close() {
        closed = true
        LoopbackListeners.remove(this)
        runCatching { server?.close() }
        server = null
        runCatching { selector?.close() }
        selector = null
    }

    /** 测试用：只关掉监听 socket，模拟系统把它收走。 */
    internal fun dropListenerForTest() {
        runCatching { server?.close() }
    }

    private suspend fun start(): Int {
        val manager = selector ?: SelectorManager(dispatcher).also { selector = it }
        val bound = bindPreferring(manager, lastPort)
        val port = bound.port
        server = bound
        lastPort = port
        bindCount += 1
        LoopbackListeners.add(this)
        PikoLog.i(tag, "$name listening on $LOOPBACK:$port")
        scope.launch { acceptLoop(bound, port, manager) }
        return port
    }

    private suspend fun bindPreferring(manager: SelectorManager, preferred: Int): ServerSocket {
        if (preferred > 0) {
            // iOS（Kotlin/Native 的 ktor）关监听 socket 是异步的：描述符由旧选择器的线程稍后才真正关掉，
            // 这之前原端口仍被占着。所以等一小会儿再试，不马上退回新端口（那样播放器手里的旧地址就全失效了）。
            var lastError: Exception? = null
            repeat(REBIND_ATTEMPTS) { attempt ->
                if (attempt > 0) delay(REBIND_RETRY_DELAY_MS)
                try {
                    return aSocket(manager).tcp().bind(LOOPBACK, preferred) { reuseAddress = true }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            PikoLog.w(tag, "$name could not listen on port $preferred again; taking a new port, players holding old addresses must reopen", lastError)
        }
        // 端口传 0 由系统挑一个空闲端口；只绑回环，局域网里的其他设备连不上
        return aSocket(manager).tcp().bind(LOOPBACK, 0)
    }

    private suspend fun acceptLoop(bound: ServerSocket, port: Int, manager: SelectorManager) {
        while (true) {
            val socket = try {
                bound.accept()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!bound.isClosed) {
                    PikoLog.w(tag, "$name accept failed on port $port, closing listener for rebind", e)
                }
                // 关闭失效的监听 socket 并清空引用，下次取端口时重新监听，不再交出无人 accept 的端口
                runCatching { bound.close() }
                withContext(NonCancellable) {
                    lock.withLock { if (server === bound) server = null }
                }
                return
            }
            scope.launch { onConnection(socket, port, manager) }
        }
    }
}

/**
 * 进程里所有回环监听的登记处。平台在应用进后台、回到前台时通知这里（目前只有 iOS 需要）。
 */
object LoopbackListeners {
    private val lock = PikoLock()
    private val listeners = LinkedHashSet<LoopbackListener>()

    internal fun add(listener: LoopbackListener) {
        withPikoLock(lock) { listeners.add(listener) }
    }

    internal fun remove(listener: LoopbackListener) {
        withPikoLock(lock) { listeners.remove(listener) }
    }

    private fun snapshot(): List<LoopbackListener> = withPikoLock(lock) { listeners.toList() }

    /** 应用进后台：之后第一次用到各个回环服务时先确认它们还在应答。 */
    fun onAppBackgrounded() {
        snapshot().forEach { it.markPossiblySuspended() }
    }

    /** 应用回到前台：立刻检查各个回环服务，失效的在原端口重新监听。 */
    suspend fun onAppForegrounded() {
        for (listener in snapshot()) {
            try {
                listener.ensureHealthy()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PikoLog.w(TAG, "Loopback listener health check failed", e)
            }
        }
    }

    private const val TAG = "Loopback"
}

/** 连一下自己的端口：连得上说明监听还在应答。连不上或超时都算失效。 */
internal suspend fun acceptsLoopbackConnection(manager: SelectorManager, port: Int): Boolean =
    withTimeoutOrNull(LOOPBACK_PROBE_TIMEOUT_MS) {
        try {
            aSocket(manager).tcp().connect(LOOPBACK, port).close()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    } ?: false

private const val LOOPBACK = "127.0.0.1"
private const val LOOPBACK_PROBE_TIMEOUT_MS = 1_500L

/** 原端口最多等约 2 秒（旧描述符关掉之前绑不上）。 */
private const val REBIND_ATTEMPTS = 20
private const val REBIND_RETRY_DELAY_MS = 100L
