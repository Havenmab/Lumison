package com.ljyh.mei.source.apple.engine

import app.cadence.backend.engine.media.KeyPlan
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Kotlin implementation of FairPlay's `cbcs` fragment decryption, `tenc`/`trun`/`senc` parsing and
 * init protection stripping used by the streaming cache.
 *
 * Ported from Hiro's `hiro/media.py` (AGPL-3.0-only, commit 2b5b9b15: [parse_tenc_entries],
 * [decrypt_subsamples], [decrypt_fragment], [strip_protection], `_sample_entry_child_start`) and from
 * the earlier Kotlin port in Fantastic-Android (`apple/hiro/HiroCbcs.kt`,
 * `HiroSampleMetadataCodec.kt`, `playback/AppleNativeDecrypt.kt`: tenc/senc validation, trun sample
 * ranges, fragment metadata sanitising).
 *
 * Two rules keep the stream layout intact: a decrypted segment has exactly the bytes it was fetched
 * with (sample decryption is in-place and only the box types/payloads of encryption metadata are
 * rewritten to `free`), while [clearInit] may shrink the init by removing `pssh`/`sinf` boxes and
 * rewriting `enca`/`encv` sample entries to their clear codec from `sinf/frma`.
 *
 * Everything here is fail-closed: malformed boxes, unsupported schemes/patterns, missing IVs and
 * short key material raise [IOException] instead of returning half-decrypted bytes.
 */
internal class HiroMp4Decrypt(
    /** Exchanges one 16-byte AES content key for `(adamId, keyUri)`; may block on the network. */
    private val contentKey: (adamId: Long, keyUri: String) -> ByteArray,
    /** The CKC-provided default CBC IV for `(adamId, keyUri)`, used only when a sample has no explicit IV. */
    private val defaultIv: (adamId: Long, keyUri: String) -> ByteArray? = { _, _ -> null },
    private val log: (String) -> Unit = {},
) {
    private class TrackEncryption(
        val ivSize: Int,
        val constantIv: ByteArray?,
        val cryptBlocks: Int,
        val skipBlocks: Int,
    )

    private class InitInfo(
        val tracks: Map<Long, Map<Int, TrackEncryption>>,
        val trexDefaultSizes: Map<Long, Int>,
    )

    private data class Subsample(val clearBytes: Int, val encryptedBytes: Int)

    private class PendingSample(
        val offset: Int,
        val size: Int,
        val iv: ByteArray?,
        val subsamples: List<Subsample>,
        val cryptBlocks: Int,
        val skipBlocks: Int,
    )

    private class KeyMaterial(val adamId: Long, val cacheKey: String, val key: ByteArray)

    private class Box(val type: String, val start: Int, val header: Int, val end: Int) {
        val payload: Int get() = start + header
    }

    private val initCache = ConcurrentHashMap<String, InitInfo>()
    private val keys = ConcurrentHashMap<String, ByteArray>()
    private val defaultIvs = ConcurrentHashMap<String, ByteArray>()
    private val keyLocks = ConcurrentHashMap<String, Any>()
    private val keyExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "hiro-stream-keys").apply { isDaemon = true }
    }

    /**
     * Rewrites the protected sample entries of [originalInit] as clear ones and removes every
     * protection box (`pssh`, `sinf`, encryption sample groups), caching the parsed `tenc` map the
     * segments that follow will use.
     */
    @Throws(IOException::class)
    fun clearInit(originalInit: ByteArray): ByteArray {
        cachedInit(originalInit)
        val out = ByteArrayOutputStream(originalInit.size)
        stripBoxes(originalInit, 0, originalInit.size, out)
        return out.toByteArray()
    }

    /// Decrypts one fetched fragment in place; the result is always the same length as [encrypted].
    @Throws(IOException::class)
    fun clear(trackId: String, keyUri: String, originalInit: ByteArray, encrypted: ByteArray): ByteArray {
        if (encrypted.isEmpty()) throw IOException("Empty encrypted segment for track $trackId")
        val info = cachedInit(originalInit)
        val out = encrypted.copyOf()
        val top = boxes(out, 0, out.size)
        val mdats = top.filter { it.type == "mdat" }
        val sanitize = ArrayList<Box>()
        val pending = ArrayList<PendingSample>()
        for (box in top) {
            if (box.type == "pssh") sanitize += box
            if (box.type == "moof") planMoof(out, box, info, sanitize, pending)
        }
        if (pending.isNotEmpty()) {
            validateSamples(out, pending, mdats)
            val material = keyFor(trackId, keyUri, info)
            val cipher = try {
                Cipher.getInstance("AES/ECB/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, SecretKeySpec(material.key, "AES"))
                }
            } catch (failed: Exception) {
                throw IOException("AES-CBCS cipher unavailable", failed)
            }
            val fallbackIv = if (pending.any { it.iv == null }) {
                defaultIvs[material.cacheKey] ?: defaultIvFor(material.adamId, keyUri, material.cacheKey, trackId)
            } else null
            for (sample in pending) decryptSample(out, sample, cipher, fallbackIv)
        }
        for (box in sanitize) dropAsFree(out, box)
        return out
    }

    /** Starts the key exchange for [keyUri] for [trackId] off the calling thread. */
    fun prepareKey(trackId: String, keyUri: String) {
        val adamId = KeyPlan.adamIdFor(trackId, keyUri).toLongOrNull() ?: return
        prepareKey(adamId, keyUri)
    }

    /** Starts the key exchange for [keyUri] for [adamId] (0 for the shared prefetch key) off-thread. */
    fun prepareKey(adamId: Long, keyUri: String) {
        val cacheKey = keyCacheKey(adamId, keyUri)
        if (keys.containsKey(cacheKey)) return
        keyExecutor.execute {
            runCatching { keyFor(adamId, keyUri) }.onFailure {
                log("key prefetch failed for adam $adamId (${keyUri.substringAfterLast('/')}): ${it.message}")
            }
        }
    }

    @Throws(IOException::class)
    private fun defaultIvFor(adamId: Long, keyUri: String, cacheKey: String, trackId: String): ByteArray {
        val value = try {
            defaultIv(adamId, keyUri)
        } catch (failed: IOException) {
            throw failed
        } catch (failed: Exception) {
            throw IOException("Default IV lookup failed for adam $adamId", failed)
        } ?: throw IOException("Track $trackId has no sample IV and its key carries no default IV")
        if (value.size != 8 && value.size != 16) {
            throw IOException("Default IV for adam $adamId is ${value.size} bytes, expected 8 or 16")
        }
        if (defaultIvs.size >= MAX_KEYS) defaultIvs.clear()
        defaultIvs[cacheKey] = value
        return value
    }

    @Throws(IOException::class)
    private fun keyFor(trackId: String, keyUri: String, @Suppress("UNUSED_PARAMETER") info: InitInfo): KeyMaterial {
        val adamId = KeyPlan.adamIdFor(trackId, keyUri).toLongOrNull()
            ?: throw IOException("Track $trackId has no numeric Apple Music id to request a key for")
        val cacheKey = keyCacheKey(adamId, keyUri)
        return KeyMaterial(adamId, cacheKey, keyFor(adamId, keyUri))
    }

    @Throws(IOException::class)
    private fun keyFor(adamId: Long, keyUri: String): ByteArray {
        val cacheKey = keyCacheKey(adamId, keyUri)
        keys[cacheKey]?.let { return it }
        return synchronized(keyLocks.computeIfAbsent(cacheKey) { Any() }) {
            keys[cacheKey] ?: try {
                val key = contentKey(adamId, keyUri)
                if (key.size != 16) throw IOException("Content key for adam $adamId is ${key.size} bytes, expected 16")
                if (keys.size >= MAX_KEYS) keys.clear()
                keys[cacheKey] = key
                key
            } catch (failed: IOException) {
                throw failed
            } catch (failed: Exception) {
                throw IOException("Content key exchange failed for adam $adamId", failed)
            }
        }
    }

    private fun keyCacheKey(adamId: Long, keyUri: String) = "$adamId|$keyUri"

    private fun cachedInit(originalInit: ByteArray): InitInfo {
        if (originalInit.isEmpty()) return EMPTY_INIT
        val cacheKey = digest(originalInit)
        initCache[cacheKey]?.let { return it }
        val parsed = parseInit(originalInit)
        if (initCache.size >= MAX_INITS) initCache.clear()
        initCache[cacheKey] = parsed
        return parsed
    }

    // ---------------------------------------------------------------------------------------------
    // Init parsing (tenc)
    // ---------------------------------------------------------------------------------------------

    @Throws(IOException::class)
    private fun parseInit(init: ByteArray): InitInfo {
        val trexDefaultSizes = HashMap<Long, Int>()
        val trexDefaultDescriptions = HashMap<Long, Int>()
        val tracks = LinkedHashMap<Long, Map<Int, TrackEncryption>>()
        for (moov in boxes(init, 0, init.size).filter { it.type == "moov" }) {
            val moovChildren = boxes(init, moov.payload, moov.end)
            moovChildren.firstOrNull { it.type == "mvex" }?.let { mvex ->
                for (trex in boxes(init, mvex.payload, mvex.end)) {
                    if (trex.type != "trex") continue
                    if (trex.payload + 20 > trex.end) throw IOException("Truncated trex box")
                    val trackId = readU32(init, trex.payload + 4)
                    if (trackId == 0L) continue
                    val description = readU32(init, trex.payload + 8)
                    if (description in 1..Int.MAX_VALUE.toLong()) trexDefaultDescriptions[trackId] = description.toInt()
                    val size = readU32(init, trex.payload + 16)
                    if (size in 1..Int.MAX_VALUE.toLong()) trexDefaultSizes[trackId] = size.toInt()
                }
            }
            for (trak in moovChildren.filter { it.type == "trak" }) {
                val trakBoxes = boxes(init, trak.payload, trak.end)
                val tkhd = trakBoxes.firstOrNull { it.type == "tkhd" } ?: continue
                if (tkhd.payload + 4 > tkhd.end) throw IOException("Truncated tkhd box")
                val version = init[tkhd.payload].toInt() and 0xFF
                val idAt = tkhd.payload + when (version) {
                    0 -> 12
                    1 -> 20
                    else -> throw IOException("Unsupported tkhd version $version")
                }
                if (idAt + 4 > tkhd.end) throw IOException("Truncated tkhd track id")
                val trackId = readU32(init, idAt)
                if (trackId == 0L) continue
                val mdia = trakBoxes.firstOrNull { it.type == "mdia" } ?: continue
                val minf = boxes(init, mdia.payload, mdia.end).firstOrNull { it.type == "minf" } ?: continue
                val stbl = boxes(init, minf.payload, minf.end).firstOrNull { it.type == "stbl" } ?: continue
                val stsd = boxes(init, stbl.payload, stbl.end).firstOrNull { it.type == "stsd" } ?: continue
                if (stsd.payload + 8 > stsd.end) throw IOException("Truncated stsd box")
                val entries = boxes(init, stsd.payload + 8, stsd.end)
                val descriptions = LinkedHashMap<Int, TrackEncryption>()
                entries.forEachIndexed { index, entry ->
                    val childStart = sampleEntryChildStart(init, entry.type, entry.payload, entry.end)
                    val sinf = boxes(init, childStart, entry.end).firstOrNull { it.type == "sinf" }
                    if (sinf == null) {
                        if (entry.type in ENCRYPTED_ENTRIES) {
                            throw IOException("Encrypted sample entry ${entry.type} has no sinf box")
                        }
                        return@forEachIndexed
                    }
                    val sinfChildren = boxes(init, sinf.payload, sinf.end)
                    val scheme = sinfChildren.firstOrNull { it.type == "schm" }
                        ?: throw IOException("Encrypted sample entry ${entry.type} has no schm box")
                    if (scheme.payload + 8 > scheme.end) throw IOException("Truncated schm box")
                    val schemeType = String(init, scheme.payload + 4, 4, Charsets.ISO_8859_1)
                    if (schemeType != "cbcs") {
                        throw IOException("Unsupported sample encryption scheme '$schemeType'; only cbcs is supported")
                    }
                    val schi = sinfChildren.firstOrNull { it.type == "schi" }
                        ?: throw IOException("Encrypted sample entry ${entry.type} has no schi box")
                    val tenc = boxes(init, schi.payload, schi.end).firstOrNull { it.type == "tenc" }
                        ?: throw IOException("Encrypted sample entry ${entry.type} has no tenc box")
                    descriptions[index + 1] = parseTenc(init, tenc)
                }
                if (descriptions.isNotEmpty()) {
                    val defaultIndex = trexDefaultDescriptions[trackId] ?: 1
                    val default = descriptions[defaultIndex]
                        ?: throw IOException("Track $trackId's trex default sample description $defaultIndex has no tenc")
                    // Entry 0 stands for the trex default when tfhd omits sample_description_index.
                    descriptions[0] = default
                    tracks[trackId] = descriptions
                }
            }
        }
        return InitInfo(tracks, trexDefaultSizes)
    }

    @Throws(IOException::class)
    private fun parseTenc(data: ByteArray, box: Box): TrackEncryption {
        val start = box.payload
        val end = box.end
        if (start + 24 > end) throw IOException("Truncated tenc box")
        val version = data[start].toInt() and 0xFF
        if (version > 1) throw IOException("Unsupported tenc version $version")
        val pattern = if (version > 0) data[start + 5].toInt() and 0xFF else 0
        val isProtected = data[start + 6].toInt() and 0xFF
        val ivSize = data[start + 7].toInt() and 0xFF
        if (isProtected != 1) throw IOException("tenc default_isProtected is $isProtected; expected 1")
        if (ivSize != 0 && ivSize != 8 && ivSize != 16) throw IOException("Unsupported tenc iv_size $ivSize")
        var constantIv: ByteArray? = null
        if (ivSize == 0) {
            if (start + 24 < end) {
                val constantLength = data[start + 24].toInt() and 0xFF
                if (constantLength != 8 && constantLength != 16) {
                    throw IOException("Unsupported tenc constant IV size $constantLength")
                }
                if (start + 25 + constantLength != end) throw IOException("Truncated or padded tenc constant IV")
                constantIv = data.copyOfRange(start + 25, end)
            }
        } else if (start + 24 != end) {
            throw IOException("Unexpected trailing bytes in tenc")
        }
        return TrackEncryption(
            ivSize = ivSize,
            constantIv = constantIv,
            cryptBlocks = (pattern ushr 4) and 0x0F,
            skipBlocks = pattern and 0x0F,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Fragment parsing (moof/traf/trun/senc)
    // ---------------------------------------------------------------------------------------------

    @Throws(IOException::class)
    private fun planMoof(
        out: ByteArray,
        moof: Box,
        info: InitInfo,
        sanitize: MutableList<Box>,
        pending: MutableList<PendingSample>,
    ) {
        for (child in boxes(out, moof.payload, moof.end)) {
            if (child.type == "pssh") {
                sanitize += child
                continue
            }
            if (child.type != "traf") continue
            val trafBoxes = boxes(out, child.payload, child.end)
            val tfhd = trafBoxes.firstOrNull { it.type == "tfhd" }
                ?: throw IOException("traf has no tfhd")
            if (tfhd.payload + 8 > tfhd.end) throw IOException("Truncated tfhd box")
            val tfhdFlags = readU24(out, tfhd.payload + 1)
            if (tfhdFlags and 0x000001 != 0) throw IOException("tfhd base-data-offset-present is not supported")
            val trackId = readU32(out, tfhd.payload + 4)
            var cursor = tfhd.payload + 8
            var descriptionIndex = 0
            if (tfhdFlags and 0x000002 != 0) {
                if (cursor + 4 > tfhd.end) throw IOException("Truncated tfhd sample_description_index")
                val description = readU32(out, cursor)
                if (description !in 1..Int.MAX_VALUE.toLong()) throw IOException("Invalid sample_description_index $description")
                descriptionIndex = description.toInt()
                cursor += 4
            }
            if (tfhdFlags and 0x000008 != 0) {
                if (cursor + 4 > tfhd.end) throw IOException("Truncated tfhd default_sample_duration")
                cursor += 4
            }
            var defaultSize = 0
            if (tfhdFlags and 0x000010 != 0) {
                if (cursor + 4 > tfhd.end) throw IOException("Truncated tfhd default_sample_size")
                val size = readU32(out, cursor)
                if (size <= 0L || size > Int.MAX_VALUE.toLong()) throw IOException("Invalid tfhd default_sample_size $size")
                defaultSize = size.toInt()
                cursor += 4
            }
            if (defaultSize == 0) defaultSize = info.trexDefaultSizes[trackId] ?: 0
            val tencMap = info.tracks[trackId]
            val tenc = if (tencMap != null) {
                tencMap[descriptionIndex]
                    ?: throw IOException("Track $trackId uses sample description $descriptionIndex, which has no tenc")
            } else null
            val samples = ArrayList<Pair<Int, Int>>()
            var next = moof.start.toLong()
            for (box in trafBoxes) {
                if (box.type != "trun") continue
                if (box.payload + 8 > box.end) throw IOException("Truncated trun box")
                val flags = readU24(out, box.payload + 1)
                val count = readU32(out, box.payload + 4)
                if (count > out.size.toLong()) throw IOException("trun sample count $count exceeds the segment")
                var c = box.payload + 8
                var pos = next
                if (flags and 0x000001 != 0) {
                    if (c + 4 > box.end) throw IOException("Truncated trun data_offset")
                    pos = moof.start.toLong() + readU32(out, c).toInt().toLong()
                    c += 4
                }
                if (flags and 0x000004 != 0) {
                    if (c + 4 > box.end) throw IOException("Truncated trun first_sample_flags")
                    c += 4
                }
                repeat(count.toInt()) {
                    if (flags and 0x000100 != 0) {
                        if (c + 4 > box.end) throw IOException("Truncated trun sample_duration")
                        c += 4
                    }
                    val size: Int
                    if (flags and 0x000200 != 0) {
                        if (c + 4 > box.end) throw IOException("Truncated trun sample_size")
                        val value = readU32(out, c)
                        c += 4
                        if (value <= 0L || value > Int.MAX_VALUE.toLong()) throw IOException("Invalid trun sample size $value")
                        size = value.toInt()
                    } else {
                        if (defaultSize <= 0) {
                            throw IOException("trun omits sample sizes and track $trackId declares no default sample size")
                        }
                        size = defaultSize
                    }
                    if (flags and 0x000400 != 0) {
                        if (c + 4 > box.end) throw IOException("Truncated trun sample_flags")
                        c += 4
                    }
                    if (flags and 0x000800 != 0) {
                        if (c + 4 > box.end) throw IOException("Truncated trun sample_composition_time_offset")
                        c += 4
                    }
                    if (pos < 0L || pos > out.size.toLong() || size.toLong() > out.size.toLong() - pos) {
                        throw IOException("Sample range $pos+$size lies outside the ${out.size}-byte segment")
                    }
                    samples += pos.toInt() to size
                    pos += size
                }
                next = pos
            }
            if (tenc == null) {
                if (trafBoxes.any { it.type == "senc" || it.type == "saiz" || it.type == "saio" }) {
                    throw IOException("Track $trackId carries encryption metadata but the init has no tenc")
                }
            } else {
                val sencs = trafBoxes.filter { it.type == "senc" }
                if (sencs.size > 1) throw IOException("traf has ${sencs.size} senc boxes")
                if (sencs.isEmpty()) {
                    if (trafBoxes.any { it.type == "saiz" || it.type == "saio" }) {
                        throw IOException("traf has saiz/saio without senc")
                    }
                    val iv = tenc.constantIv
                    for ((offset, size) in samples) {
                        pending += PendingSample(offset, size, iv, emptyList(), tenc.cryptBlocks, tenc.skipBlocks)
                    }
                } else {
                    val senc = sencs.single()
                    if (senc.payload + 8 > senc.end) throw IOException("Truncated senc box")
                    val flags = readU24(out, senc.payload + 1)
                    if (flags and 0x000002.inv() != 0) throw IOException("Unsupported senc flags 0x${flags.toString(16)}")
                    val count = readU32(out, senc.payload + 4)
                    if (count != samples.size.toLong()) {
                        throw IOException("senc has $count entries but the fragment has ${samples.size} samples")
                    }
                    val hasSubsamples = flags and 0x000002 != 0
                    var c = senc.payload + 8
                    for ((offset, size) in samples) {
                        val iv: ByteArray? = if (tenc.ivSize == 0) {
                            tenc.constantIv
                        } else {
                            if (c + tenc.ivSize > senc.end) throw IOException("Truncated senc IV")
                            val value = out.copyOfRange(c, c + tenc.ivSize)
                            c += tenc.ivSize
                            value
                        }
                        val subsamples = if (!hasSubsamples) emptyList() else {
                            if (c + 2 > senc.end) throw IOException("Truncated senc subsample count")
                            val subCount = readU16(out, c)
                            c += 2
                            if (subCount > (senc.end - c) / 6) throw IOException("senc subsample table overflows the box")
                            var consumed = 0L
                            val list = ArrayList<Subsample>(subCount)
                            repeat(subCount) {
                                val clear = readU16(out, c)
                                val encrypted = readU32(out, c + 2)
                                c += 6
                                if (encrypted > Int.MAX_VALUE.toLong()) throw IOException("Invalid subsample encrypted size $encrypted")
                                consumed += clear.toLong() + encrypted
                                if (consumed > size.toLong()) throw IOException("Subsample sizes exceed its ${size}-byte sample")
                                list += Subsample(clear, encrypted.toInt())
                            }
                            list
                        }
                        pending += PendingSample(offset, size, iv, subsamples, tenc.cryptBlocks, tenc.skipBlocks)
                    }
                    if (c != senc.end) throw IOException("Trailing ${senc.end - c} bytes in senc")
                }
            }
            for (box in trafBoxes) {
                when {
                    box.type == "senc" || box.type == "saiz" || box.type == "saio" || box.type == "pssh" -> sanitize += box
                    isEncryptionSampleGroup(out, box.type, box.payload, box.end) -> sanitize += box
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun validateSamples(out: ByteArray, pending: List<PendingSample>, mdats: List<Box>) {
        var previous = 0
        for (sample in pending.sortedBy { it.offset }) {
            val end = sample.offset + sample.size
            if (sample.offset < previous || end > out.size) {
                throw IOException("Samples overlap or exceed the ${out.size}-byte segment")
            }
            if (mdats.none { sample.offset >= it.payload && end <= it.end }) {
                throw IOException("Sample range ${sample.offset}+${sample.size} lies outside every mdat")
            }
            previous = end
        }
    }

    // ---------------------------------------------------------------------------------------------
    // CBCS sample decryption
    // ---------------------------------------------------------------------------------------------

    @Throws(IOException::class)
    private fun decryptSample(out: ByteArray, sample: PendingSample, cipher: Cipher, fallbackIv: ByteArray?) {
        val rawIv = sample.iv ?: fallbackIv ?: throw IOException("Sample has no IV and the key carries no default IV")
        if (rawIv.size != 8 && rawIv.size != 16) throw IOException("Sample IV must be 8 or 16 bytes")
        if (sample.cryptBlocks !in 0..15 || sample.skipBlocks !in 0..15) throw IOException("Invalid cbcs pattern")
        if (sample.offset < 0 || sample.size < 0 || sample.offset.toLong() + sample.size > out.size.toLong()) {
            throw IOException("Sample range ${sample.offset}+${sample.size} lies outside the segment")
        }
        // CBCCS uses an 8-byte IV zero-padded to 16 bytes when the playlist/TENC declares 8.
        val fullIv = if (rawIv.size == 16) rawIv.copyOf() else rawIv.copyOf(16)
        try {
            if (sample.subsamples.isEmpty()) {
                decryptRegion(out, sample.offset, sample.size, cipher, fullIv, sample.cryptBlocks, sample.skipBlocks)
                return
            }
            var consumed = 0L
            for (subsample in sample.subsamples) {
                if (subsample.clearBytes < 0 || subsample.encryptedBytes < 0) throw IOException("Negative subsample size")
                consumed += subsample.clearBytes.toLong() + subsample.encryptedBytes
                if (consumed > sample.size.toLong()) throw IOException("Subsample sizes exceed the sample")
            }
            if (sample.cryptBlocks == 0 || sample.skipBlocks == 0) {
                // Unpatterned CBCS: the encrypted bytes of all subsamples form one CBC stream, so a
                // block split across two subsample boundaries still decrypts (Hiro media.py).
                decryptUnpatternedSubsamples(out, sample, cipher, fullIv)
            } else {
                var cursor = sample.offset
                for (subsample in sample.subsamples) {
                    cursor += subsample.clearBytes
                    decryptRegion(out, cursor, subsample.encryptedBytes, cipher, fullIv, sample.cryptBlocks, sample.skipBlocks)
                    cursor += subsample.encryptedBytes
                }
            }
        } finally {
            fullIv.fill(0)
        }
    }

    @Throws(IOException::class)
    private fun decryptUnpatternedSubsamples(out: ByteArray, sample: PendingSample, cipher: Cipher, iv: ByteArray) {
        var total = 0
        for (subsample in sample.subsamples) total += subsample.encryptedBytes
        if (total == 0) return
        val compact = ByteArray(total)
        val regions = ArrayList<Pair<Int, Int>>(sample.subsamples.size)
        var at = 0
        var cursor = sample.offset
        for (subsample in sample.subsamples) {
            cursor += subsample.clearBytes
            System.arraycopy(out, cursor, compact, at, subsample.encryptedBytes)
            regions += cursor to subsample.encryptedBytes
            at += subsample.encryptedBytes
            cursor += subsample.encryptedBytes
        }
        val aligned = total / 16 * 16
        if (aligned > 0) cbcDecryptInPlace(compact, 0, aligned, cipher, iv)
        at = 0
        for ((start, length) in regions) {
            System.arraycopy(compact, at, out, start, length)
            at += length
        }
        compact.fill(0)
    }

    @Throws(IOException::class)
    private fun decryptRegion(
        out: ByteArray,
        offset: Int,
        size: Int,
        cipher: Cipher,
        iv: ByteArray,
        cryptBlocks: Int,
        skipBlocks: Int,
    ) {
        if (offset < 0 || size <= 0 || offset.toLong() + size > out.size.toLong()) {
            throw IOException("Protected region ${offset}+${size} lies outside the segment")
        }
        if (cryptBlocks == 0 || skipBlocks == 0) {
            val aligned = size / 16 * 16
            if (aligned > 0) cbcDecryptInPlace(out, offset, aligned, cipher, iv)
            return
        }
        val pattern = (cryptBlocks + skipBlocks) * 16
        val chain = iv.copyOf(16)
        val encrypted = ByteArray(16)
        val plain = ByteArray(16)
        try {
            var index = 0
            while (index < size) {
                val cryptEnd = minOf(index + cryptBlocks * 16, size)
                val cryptLength = cryptEnd - index
                val aligned = cryptLength / 16 * 16
                if (aligned > 0) {
                    decryptCbcChain(out, offset + index, aligned, cipher, chain, encrypted, plain)
                }
                // Partial final blocks and skipped pattern blocks stay unchanged; the CBC chain
                // carries from one crypt run to the next within this region.
                index += pattern
            }
        } finally {
            chain.fill(0)
            encrypted.fill(0)
            plain.fill(0)
        }
    }

    @Throws(IOException::class)
    private fun cbcDecryptInPlace(data: ByteArray, offset: Int, length: Int, cipher: Cipher, iv: ByteArray) {
        val chain = iv.copyOf(16)
        val encrypted = ByteArray(16)
        val plain = ByteArray(16)
        try {
            decryptCbcChain(data, offset, length, cipher, chain, encrypted, plain)
        } finally {
            chain.fill(0)
            encrypted.fill(0)
            plain.fill(0)
        }
    }

    @Throws(IOException::class)
    private fun decryptCbcChain(
        data: ByteArray,
        offset: Int,
        length: Int,
        cipher: Cipher,
        chain: ByteArray,
        encrypted: ByteArray,
        plain: ByteArray,
    ) {
        var at = offset
        val end = offset + length
        while (at < end) {
            System.arraycopy(data, at, encrypted, 0, 16)
            val produced = cipher.doFinal(encrypted, 0, 16, plain, 0)
            if (produced != 16) throw IOException("AES block decrypt produced $produced bytes")
            for (j in 0 until 16) {
                data[at + j] = (plain[j].toInt() xor chain[j].toInt()).toByte()
            }
            // The next block chains from this block's ciphertext; skipped blocks do not advance it.
            System.arraycopy(encrypted, 0, chain, 0, 16)
            at += 16
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Protection stripping
    // ---------------------------------------------------------------------------------------------

    @Throws(IOException::class)
    private fun stripBoxes(data: ByteArray, start: Int, end: Int, out: ByteArrayOutputStream) {
        var offset = start
        while (offset + 8 <= end) {
            val size32 = readU32(data, offset)
            var header = 8
            val size: Long
            when {
                size32 == 0L -> size = (end - offset).toLong()
                size32 == 1L -> {
                    if (offset + 16 > end) {
                        out.write(data, offset, end - offset)
                        return
                    }
                    size = readU64(data, offset + 8)
                    header = 16
                }
                else -> size = size32
            }
            if (size < header || size > Int.MAX_VALUE.toLong() || offset.toLong() + size > end.toLong()) {
                out.write(data, offset, end - offset)
                return
            }
            val boxEnd = offset + size.toInt()
            val type = String(data, offset + 4, 4, Charsets.ISO_8859_1)
            val payload = offset + header
            when {
                type in DROP_BOXES || isEncryptionSampleGroup(data, type, payload, boxEnd) -> Unit
                type in SAMPLE_ENTRY_ALIASES -> {
                    val childStart = sampleEntryChildStart(data, type, payload, boxEnd)
                    val original = frma(data, childStart, boxEnd)
                    val name = original?.takeIf { it.length == 4 } ?: SAMPLE_ENTRY_ALIASES.getValue(type)
                    val children = ByteArrayOutputStream((boxEnd - childStart).coerceAtLeast(0))
                    stripBoxes(data, childStart, boxEnd, children)
                    val body = ByteArrayOutputStream(8 + children.size())
                    body.write(data, payload, childStart - payload)
                    body.write(children.toByteArray())
                    writeBox(out, name, body.toByteArray())
                }
                type == "stsd" && payload + 8 <= boxEnd -> {
                    val children = ByteArrayOutputStream((boxEnd - payload - 8).coerceAtLeast(0))
                    stripBoxes(data, payload + 8, boxEnd, children)
                    val body = ByteArrayOutputStream(boxEnd - payload)
                    body.write(data, payload, 8)
                    body.write(children.toByteArray())
                    writeBox(out, type, body.toByteArray())
                }
                type in RECURSIVE_CONTAINERS -> {
                    val children = ByteArrayOutputStream((boxEnd - payload).coerceAtLeast(0))
                    stripBoxes(data, payload, boxEnd, children)
                    writeBox(out, type, children.toByteArray())
                }
                else -> out.write(data, offset, boxEnd - offset)
            }
            offset = boxEnd
        }
    }

    private fun frma(data: ByteArray, start: Int, end: Int): String? {
        val children = runCatching { boxes(data, start, end) }.getOrNull() ?: return null
        for (sinf in children) {
            if (sinf.type != "sinf") continue
            val sinfChildren = runCatching { boxes(data, sinf.payload, sinf.end) }.getOrNull() ?: continue
            for (child in sinfChildren) {
                if (child.type != "frma") continue
                if (child.payload + 4 > child.end) return null
                return String(data, child.payload, 4, Charsets.ISO_8859_1).trim().take(4)
            }
        }
        return null
    }

    private fun writeBox(out: ByteArrayOutputStream, type: String, payload: ByteArray) {
        val size = 8 + payload.size
        out.write((size ushr 24) and 0xFF)
        out.write((size ushr 16) and 0xFF)
        out.write((size ushr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(type.toByteArray(Charsets.ISO_8859_1), 0, 4)
        out.write(payload)
    }

    private fun dropAsFree(out: ByteArray, box: Box) {
        out[box.start + 4] = 'f'.code.toByte()
        out[box.start + 5] = 'r'.code.toByte()
        out[box.start + 6] = 'e'.code.toByte()
        out[box.start + 7] = 'e'.code.toByte()
        if (box.end > box.payload) out.fill(0.toByte(), box.payload, box.end)
    }

    private fun isEncryptionSampleGroup(data: ByteArray, type: String, payload: Int, end: Int): Boolean {
        if (type != "sbgp" && type != "sgpd") return false
        if (end - payload < 8) return false
        val group = String(data, payload + 4, 4, Charsets.ISO_8859_1)
        return group == "seig" || group == "seam"
    }

    private fun sampleEntryChildStart(data: ByteArray, type: String, payload: Int, end: Int): Int {
        val visual = type == "encv" || type == "avc1"
        val candidates = if (visual) intArrayOf(78, 8) else intArrayOf(28, 44, 64, 8)
        for (skip in candidates) {
            val pos = payload + skip
            if (pos + 8 > end) continue
            if (boxesFillExactly(data, pos, end)) return pos
        }
        var pos = payload + 8
        while (pos <= end - 8) {
            if (boxesFillExactly(data, pos, end)) return pos
            pos++
        }
        return payload + if (visual) 78 else 28
    }

    private fun boxesFillExactly(data: ByteArray, start: Int, end: Int): Boolean {
        if (start + 8 > end) return false
        var offset = start
        var count = 0
        while (offset + 8 <= end) {
            val size32 = readU32(data, offset)
            var header = 8
            val size: Long
            when {
                size32 == 1L -> {
                    if (offset + 16 > end) return false
                    size = readU64(data, offset + 8)
                    header = 16
                }
                size32 == 0L -> return false
                else -> size = size32
            }
            if (size < header || size > Int.MAX_VALUE.toLong() || offset.toLong() + size > end.toLong()) return false
            for (i in 0..3) {
                val byte = data[offset + 4 + i].toInt() and 0xFF
                if (byte < 0x20 || byte > 0x7E) return false
            }
            count++
            offset += size.toInt()
        }
        return offset == end && count > 0
    }

    // ---------------------------------------------------------------------------------------------
    // Box helpers
    // ---------------------------------------------------------------------------------------------

    @Throws(IOException::class)
    private fun boxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val out = ArrayList<Box>()
        var pos = start
        val limit = end.coerceAtMost(data.size)
        while (pos >= 0 && pos + 8 <= limit) {
            val size32 = readU32(data, pos)
            val header: Int
            val size: Long
            when (size32) {
                0L -> {
                    size = (limit - pos).toLong()
                    header = 8
                }
                1L -> {
                    if (pos + 16 > limit) throw IOException("Truncated 64-bit box header at $pos")
                    size = readU64(data, pos + 8)
                    header = 16
                }
                else -> {
                    size = size32
                    header = 8
                }
            }
            if (size < header || size > Int.MAX_VALUE.toLong() || pos.toLong() + size > limit.toLong()) {
                val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
                throw IOException("Malformed MP4 box '$type' at $pos (size=$size, limit=$limit)")
            }
            out += Box(String(data, pos + 4, 4, Charsets.ISO_8859_1), pos, header, pos + size.toInt())
            pos += size.toInt()
        }
        return out
    }

    private fun readU16(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    private fun readU24(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 16) or ((data[at + 1].toInt() and 0xFF) shl 8) or
            (data[at + 2].toInt() and 0xFF)

    private fun readU32(data: ByteArray, at: Int): Long =
        ((data[at].toLong() and 0xFF) shl 24) or ((data[at + 1].toLong() and 0xFF) shl 16) or
            ((data[at + 2].toLong() and 0xFF) shl 8) or (data[at + 3].toLong() and 0xFF)

    private fun readU64(data: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (data[at + i].toLong() and 0xFF)
        return value
    }

    private fun digest(bytes: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(hash.size * 2)
        for (byte in hash) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private companion object {
        const val MAX_INITS = 8
        const val MAX_KEYS = 512
        const val HEX = "0123456789abcdef"
        val EMPTY_INIT = InitInfo(emptyMap(), emptyMap())
        val DROP_BOXES = setOf("sinf", "pssh")
        val SAMPLE_ENTRY_ALIASES = mapOf(
            "enca" to "mp4a",
            "encv" to "avc1",
            "encs" to "mp4a",
            "drms" to "mp4a",
            "drmi" to "avc1",
        )
        val ENCRYPTED_ENTRIES = SAMPLE_ENTRY_ALIASES.keys
        val RECURSIVE_CONTAINERS = setOf(
            "moov", "trak", "mdia", "minf", "stbl", "mvex", "edts", "dinf", "wave",
        )
    }
}
