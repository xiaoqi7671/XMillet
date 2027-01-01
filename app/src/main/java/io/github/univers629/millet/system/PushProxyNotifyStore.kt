package io.github.univers629.millet.system

import java.io.File

/**
 * 「系统推送由推送服务代发通知」的持久化记录。
 *
 * MiPush / 厂商推送在目标冻结时会由推送进程自己渲染通知，随后系统仍会投递一次广播唤醒；
 * 这类应用再被广播唤醒，通知栏就会重复同一条消息。因此只要观察到一次代发通知，就在
 * [TTL_MS] 内持续拦截它自身的广播唤醒（[io.github.univers629.millet.core.GateDecision.decideThaw]
 * 的 `proxyNotifyCovered` 入参）。
 *
 * 记录落盘在 `/data/system/XMillet/push_proxy.v1`，重启与模块热重载后仍然有效，避免
 * 「重启后到下一次推送之间」重复通知的窗口。条数上限 [MAX_ENTRIES]，超出时按到期时间淘汰；
 * 每次写入整体重写（文件很小），读取按需加载并顺带清理过期项。
 */
internal object PushProxyNotifyStore {
    private const val STORE_PATH = "/data/system/XMillet/push_proxy.v1"

    /** 标记有效期：24 小时内观察到代发通知的应用，其自身广播唤醒视为重复唤醒。 */
    internal const val TTL_MS = 24L * 60L * 60L * 1000L

    internal const val MAX_ENTRIES = 64

    private val persistToken = Any()

    private val store = PersistentStore(
        file = File(STORE_PATH),
        ttlMs = TTL_MS,
        maxEntries = MAX_ENTRIES,
        persistDispatcher = { task -> BackgroundMemoryExecutor.post(persistToken, task) },
    )

    /** 启动期在后台预加载文件，避免第一次系统服务 Hook 热路径同步读盘。 */
    fun warmUp() {
        BackgroundMemoryExecutor.post(persistToken) { store.warmUp() }
    }

    /** 热重载卸载前把尚未落盘的最新快照同步刷盘，随后旧代写盘任务会被清空。 */
    fun onHotReloading() {
        try { store.flush() } catch (_: Throwable) {}
    }

    /** 记录该 UID 的代发通知（刷新到期时间），并异步落盘。 */
    fun mark(uid: Int, action: String?) {
        if (uid < 0) return
        store.mark(uid, action)
    }

    /** 该 UID 是否仍在代发通知有效期内。 */
    fun isCovered(uid: Int): Boolean = store.isCovered(uid)
}

/**
 * 简单的「UID -> (到期时间, action)」文件存储。
 *
 * 独立成类是为了能在 JVM 单测里用临时文件验证解析、过期与淘汰逻辑，
 * 不必接触 `/data/system`。
 */
internal class PersistentStore(
    private val file: File,
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * 异步落盘调度器：接收一个写盘任务，返回 true 表示已接管执行。
     * 默认 null 时同步写盘（供 JVM 单测保持确定性）。
     */
    private val persistDispatcher: ((() -> Unit) -> Boolean)? = null,
) {
    private data class Entry(val expiresAt: Long, val action: String)

    private val entries = LinkedHashMap<Int, Entry>()
    private val writeLock = Any()
    private var loaded = false

    @Volatile
    private var writeVersion: Long = 0L

    @Synchronized
    fun mark(uid: Int, action: String?) {
        ensureLoaded()
        val now = clock()
        entries[uid] = Entry(now + ttlMs, action.orEmpty())
        purgeExpired(now)
        if (entries.size > maxEntries) {
            entries.entries.minByOrNull { it.value.expiresAt }?.let { entries.remove(it.key) }
        }
        persist()
    }

    @Synchronized
    fun isCovered(uid: Int): Boolean {
        ensureLoaded()
        val entry = entries[uid] ?: return false
        if (entry.expiresAt <= clock()) {
            entries.remove(uid)
            persist()
            return false
        }
        return true
    }

    /** 预加载磁盘内容（仍同步执行，但由调用方丢到后台线程，避免 Hook 热路径首次读盘）。 */
    @Synchronized
    fun warmUp() {
        ensureLoaded()
    }

    /** 同步写出当前内存快照，用于热重载等必须保证数据落盘的场景。 */
    @Synchronized
    fun flush() {
        if (!loaded) return
        val version = ++writeVersion
        writeIfCurrent(version, serialize())
    }

    private fun purgeExpired(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAt <= now) iterator.remove()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            if (!file.isFile) return
            file.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size < 3) return@forEachLine
                val uid = parts[0].toIntOrNull() ?: return@forEachLine
                val expiresAt = parts[1].toLongOrNull() ?: return@forEachLine
                entries[uid] = Entry(expiresAt, parts[2])
            }
            purgeExpired(clock())
        } catch (_: Throwable) {
            // 文件缺失、被删除或损坏时按空记录处理，下一次写入会整体重建。
        }
    }

    private fun persist() {
        val version = ++writeVersion
        val snapshot = serialize()
        val writeTask = { writeIfCurrent(version, snapshot) }
        val dispatcher = persistDispatcher
        if (dispatcher?.invoke(writeTask) == true) return
        writeTask()
    }

    private fun serialize(): String = buildString {
        for ((uid, entry) in entries) {
            append(uid).append('\t').append(entry.expiresAt).append('\t')
                .append(entry.action.replace('\t', ' ')).append('\n')
        }
    }

    private fun writeIfCurrent(version: Long, snapshot: String) {
        synchronized(writeLock) {
            // 若期间已有更新的快照（mark/flush）入队或写出，旧任务直接放弃，避免旧内容覆盖新内容。
            if (version != writeVersion) return
            writeContent(snapshot)
        }
    }

    private fun writeContent(snapshot: String) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(snapshot)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Throwable) {
            // 写盘失败不影响内存态，后续标记会再次尝试落盘。
        }
    }
}
