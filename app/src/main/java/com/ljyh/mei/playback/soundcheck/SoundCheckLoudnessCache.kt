package com.ljyh.mei.playback.soundcheck

import java.io.File
import java.security.MessageDigest
import java.util.Properties

/**
 * Pure-JVM store for Sound Check loudness metadata (in-memory LRU + small `Properties` files on disk).
 * No Android framework dependencies so the cache, persistence and priority rules run on host JVM.
 *
 * Lookup priority for a track (matching iOS preference for variant loudness info):
 *  1. exact (Apple trackId + requested quality/rendition key)
 *  2. mediaId-specific entry (parsed from that item's actual stream/file moov)
 *  3. latest opened rendition for that Apple trackId (set synchronously in DataSource.open)
 */
class SoundCheckLoudnessCache(
    private val diskDir: File? = null,
    private val maxMemoryEntries: Int = 512,
    private val maxDiskFiles: Int = 1024,
    private val log: (String) -> Unit = {},
) {
    fun interface Listener {
        fun onLoudnessChanged(appleTrackId: String?, mediaId: String?)
    }

    private val lock = Any()
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<Listener>()

    private val appleByQuality = object : LinkedHashMap<String, SoundCheckLoudnessInfo>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SoundCheckLoudnessInfo>?): Boolean =
            size > maxMemoryEntries
    }
    private val appleLatest = object : LinkedHashMap<String, SoundCheckLoudnessInfo>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SoundCheckLoudnessInfo>?): Boolean =
            size > maxMemoryEntries
    }
    private val byMediaId = object : LinkedHashMap<String, SoundCheckLoudnessInfo>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SoundCheckLoudnessInfo>?): Boolean =
            size > maxMemoryEntries
    }
    private val byFingerprint = object : LinkedHashMap<String, SoundCheckLoudnessInfo>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SoundCheckLoudnessInfo>?): Boolean =
            size > maxMemoryEntries
    }

    fun addListener(listener: Listener) = listeners.add(listener)
    fun removeListener(listener: Listener) = listeners.remove(listener)

    /** Memory-only lookup for exact quality key (safe on player/loader thread). */
    fun appleQualityMemory(trackId: String, quality: String): SoundCheckLoudnessInfo? =
        synchronized(lock) { appleByQuality[keyOf(trackId, quality)] }

    fun appleLatestMemory(trackId: String): SoundCheckLoudnessInfo? =
        synchronized(lock) { appleLatest[trackId] }

    fun mediaIdMemory(mediaId: String): SoundCheckLoudnessInfo? =
        synchronized(lock) { byMediaId[mediaId] }

    fun fingerprintMemory(fingerprint: String): SoundCheckLoudnessInfo? =
        synchronized(lock) { byFingerprint[fingerprint] }

    /** Memory then disk read for fingerprint (small file, suitable for DataSource.open on loader thread). */
    fun lookupFingerprint(fingerprint: String): SoundCheckLoudnessInfo? {
        fingerprintMemory(fingerprint)?.let { return it }
        val loaded = readDisk(diskKeyForFingerprint(fingerprint)) ?: return null
        synchronized(lock) { byFingerprint[fingerprint] = loaded }
        return loaded
    }

    fun lookupAppleQualityDisk(trackId: String, quality: String): SoundCheckLoudnessInfo? {
        appleQualityMemory(trackId, quality)?.let { return it }
        val loaded = readDisk(diskKeyForAppleQuality(trackId, quality)) ?: return null
        synchronized(lock) {
            appleByQuality[keyOf(trackId, quality)] = loaded
            appleLatest[trackId] = loaded
        }
        return loaded
    }

    fun lookupMediaIdDisk(mediaId: String): SoundCheckLoudnessInfo? {
        mediaIdMemory(mediaId)?.let { return it }
        val loaded = readDisk(diskKeyForMediaId(mediaId)) ?: return null
        synchronized(lock) { byMediaId[mediaId] = loaded }
        return loaded
    }

    fun storeAppleQuality(
        trackId: String,
        quality: String,
        info: SoundCheckLoudnessInfo,
        fingerprint: String? = null,
        persistSynchronously: Boolean = false,
    ) {
        if (!info.hasAnyLoudnessData) return
        val unchanged = synchronized(lock) { appleByQuality[keyOf(trackId, quality)] == info }
        if (unchanged) {
            // Avoid redundant disk writes / listener storms on stream re-open (e.g. seeks).
            return
        }
        synchronized(lock) {
            appleByQuality[keyOf(trackId, quality)] = info
            appleLatest[trackId] = info
            if (fingerprint != null) byFingerprint[fingerprint] = info
        }
        val persistAction = {
            writeDisk(diskKeyForAppleQuality(trackId, quality), info)
            if (fingerprint != null) writeDisk(diskKeyForFingerprint(fingerprint), info)
        }
        if (persistSynchronously) persistAction() else scheduleDiskWrite(persistAction)
        notifyListeners(trackId, null)
    }

    fun storeFingerprintOnly(fingerprint: String, info: SoundCheckLoudnessInfo, persistSynchronously: Boolean = false) {
        if (!info.hasAnyLoudnessData) return
        synchronized(lock) { byFingerprint[fingerprint] = info }
        val action = { writeDisk(diskKeyForFingerprint(fingerprint), info) }
        if (persistSynchronously) action() else scheduleDiskWrite(action)
    }

    /** Binds an already parsed rendition to a track without overwriting an exact quality entry. */
    fun storeAppleTrackLatest(trackId: String, info: SoundCheckLoudnessInfo) {
        if (!info.hasAnyLoudnessData) return
        synchronized(lock) { appleLatest[trackId] = info }
        notifyListeners(trackId, null)
    }

    fun storeMediaId(mediaId: String, info: SoundCheckLoudnessInfo, persistSynchronously: Boolean = false) {
        if (!info.hasAnyLoudnessData) return
        if (synchronized(lock) { byMediaId[mediaId] == info }) return
        synchronized(lock) { byMediaId[mediaId] = info }
        val action = { writeDisk(diskKeyForMediaId(mediaId), info) }
        if (persistSynchronously) action() else scheduleDiskWrite(action)
        notifyListeners(null, mediaId)
    }

    /** Hook point replaced by [SoundCheckLoudnessRepository] for asynchronous disk writes. */
    internal var asyncWriteDispatcher: ((() -> Unit) -> Unit)? = null

    private fun scheduleDiskWrite(block: () -> Unit) {
        val dispatcher = asyncWriteDispatcher
        if (dispatcher != null) dispatcher(block) else block()
    }

    private fun notifyListeners(trackId: String?, mediaId: String?) {
        for (listener in listeners) {
            runCatching { listener.onLoudnessChanged(trackId, mediaId) }
        }
    }

    private fun writeDisk(key: String, info: SoundCheckLoudnessInfo) {
        val dir = diskDir ?: return
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, hashName(key) + ".properties")
            val props = Properties()
            info.main?.let {
                props.setProperty("main.p", it.programLoudnessDb.toString())
                props.setProperty("main.tp", it.truePeakDb?.toString() ?: "")
            }
            info.album?.let {
                props.setProperty("album.p", it.programLoudnessDb.toString())
                props.setProperty("album.tp", it.truePeakDb?.toString() ?: "")
            }
            info.precalculatedScAdjustment?.let { props.setProperty("precalc", it.toString()) }
            info.soundCheckInfo?.let {
                props.setProperty("sc.coeff", it.avePerceivedPowerCoeff.toString())
                props.setProperty("sc.peak", it.peakAmplitude?.toString() ?: "")
            }
            props.setProperty("kind", info.mediaKind)
            val tmp = File(dir, file.name + ".tmp")
            tmp.outputStream().use { out -> props.store(out, null) }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            pruneDiskIfNeeded(dir)
        }.onFailure { log("sound-check disk write failed: ${it.javaClass.simpleName}") }
    }

    private fun readDisk(key: String): SoundCheckLoudnessInfo? {
        val dir = diskDir ?: return null
        val file = File(dir, hashName(key) + ".properties")
        if (!file.isFile) return null
        return runCatching {
            val props = Properties()
            file.inputStream().use { props.load(it) }
            val main = props.getProperty("main.p")?.toFloatOrNull()?.let { p ->
                SoundCheckItuLoudness(p, props.getProperty("main.tp")?.toFloatOrNull())
            }
            val album = props.getProperty("album.p")?.toFloatOrNull()?.let { p ->
                SoundCheckItuLoudness(p, props.getProperty("album.tp")?.toFloatOrNull())
            }
            val precalc = props.getProperty("precalc")?.toFloatOrNull()
            val legacy = props.getProperty("sc.coeff")?.toLongOrNull()?.let { c ->
                SoundCheckLegacyInfo(c, props.getProperty("sc.peak")?.toLongOrNull())
            }
            SoundCheckLoudnessInfo(
                main = main,
                album = album,
                precalculatedScAdjustment = precalc,
                soundCheckInfo = legacy,
                mediaKind = props.getProperty("kind") ?: SoundCheckLoudnessInfo.MEDIA_KIND_MUSIC,
            ).takeIf { it.hasAnyLoudnessData }
        }.getOrNull()
    }

    private fun pruneDiskIfNeeded(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".properties") } ?: return
        if (files.size <= maxDiskFiles) return
        files.sortedBy { it.lastModified() }
            .take(files.size - maxDiskFiles)
            .forEach { it.delete() }
    }

    companion object {
        fun keyOf(trackId: String, quality: String): String = "$trackId|$quality"
        fun fingerprintOf(bytes: ByteArray): String = sha256Hex(bytes)

        private fun diskKeyForAppleQuality(trackId: String, quality: String): String = "aq:$trackId:$quality"
        private fun diskKeyForMediaId(mediaId: String): String = "mid:$mediaId"
        private fun diskKeyForFingerprint(fingerprint: String): String = "fp:$fingerprint"

        private fun hashName(key: String): String = sha256Hex(key.toByteArray(Charsets.UTF_8))

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
