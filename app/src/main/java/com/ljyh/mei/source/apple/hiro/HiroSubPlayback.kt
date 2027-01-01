/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/live.py and hiro/subplayback.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: service-owned playback authorization, leases and FPS transport.
 */
package com.ljyh.mei.source.apple.hiro

import timber.log.Timber
import org.json.JSONObject

internal class HiroSubscriptionLease(
    val guid: String,
    var startedAtMs: Long,
    var renewedAtMs: Long,
    var durationSeconds: Long,
    var expiresAtMs: Long,
    var offlineSlotAvailable: Boolean?,
    var keybag: ByteArray?,
) {
    var active = true
        private set
    var renewCount = 0
        internal set

    fun needsRenew(nowMs: Long = System.currentTimeMillis()): Boolean = active && durationSeconds > 0 &&
        expiresAtMs > 0 && nowMs >= expiresAtMs - minOf(60_000, durationSeconds * 500)

    /** There is no remote lease-stop endpoint; this operation never sends an HTTP request. */
    fun clear() {
        active = false
        keybag?.fill(0)
        keybag = null
        startedAtMs = 0
        renewedAtMs = 0
        durationSeconds = 0
        expiresAtMs = 0
    }
}

internal class HiroAuthorization(
    val manifestUrl: String,
    val adamId: Long,
    val download: Boolean,
    val playlist: Map<String, Any?>?,
    val inlineCkc: ByteArray?,
    var keybag: ByteArray?,
    val lease: HiroSubscriptionLease?,
) {
    fun clear() {
        inlineCkc?.fill(0)
        keybag?.fill(0)
        keybag = null
        lease?.clear()
    }
}

internal object HiroSubPlayback {
    private const val DISPATCH = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/subPlaybackDispatch"
    private const val WEB_PLAYBACK = "https://play.music.apple.com/WebObjects/MZPlay.woa/wa/webPlayback"
    private const val FPS = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/music/fps"
    private const val TAG = "AppleMusicEngine"

    fun webPlayback(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, adamId: Long): HiroAuthorization =
        protocol("apple_playback_authorization_rejected") {
            if (adamId <= 0) throw HiroError("apple_playback_authorization_rejected")
            val body = JSONObject().put("salableAdamId", adamId.toString()).toString().toByteArray(Charsets.UTF_8)
            val headers = mapOf("Authorization" to "Bearer " + tokens.apiToken, "media-user-token" to tokens.musicUserToken,
                "Content-Type" to "application/json", "Origin" to "https://music.apple.com", "User-Agent" to session.userAgent)
            val response = try { requestWeb(client.http, WEB_PLAYBACK, body, headers) } finally { body.fill(0) }
            if (response.status != 200) {
                Timber.tag(TAG).w("webPlayback HTTP ${response.status}")
                throw HiroError("apple_playback_authorization_rejected", response.status)
            }
            val document = try {
                HiroPlist.decode(response.body)
            } catch (failed: HiroError) {
                Timber.tag(TAG).w("webPlayback decode failed (${failed.diagnostic}, ${response.body.size}B, " +
                    "content-type=${response.header("Content-Type")})")
                throw HiroError("apple_playback_authorization_rejected")
            }
            validateReply(document, "apple_playback_authorization_rejected", "webPlayback")
            val item = document["data"].hiroList().firstOrNull().hiroMap() ?: throw HiroError("apple_playback_authorization_rejected")
            val attributes = item["attributes"].hiroMap() ?: throw HiroError("apple_playback_authorization_rejected")
            val hls = (attributes["hls"] as? String)?.takeIf { it.isNotEmpty() }
                ?: attributes["assets"].hiroList().firstNotNullOfOrNull { raw ->
                    val asset = raw.hiroMap()
                    (asset?.get("URL") as? String)?.takeIf { asset?.get("flavor") == "28:ctrp256" && it.isNotEmpty() }
                } ?: run {
                    Timber.tag(TAG).w("webPlayback reply carried no HLS URL (keys=${document.keys.take(12)})")
                    throw HiroError("apple_playback_authorization_rejected")
                }
            HiroAuthorization(HiroUrls.requireApple(hls).toString(), adamId, false, document, null, null, null)
        }

    fun download(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, adamId: Long): HiroAuthorization =
        protocol("apple_download_authorization_rejected") {
            if (adamId <= 0 || tokens.musicUserToken.isEmpty()) throw HiroError("apple_download_authorization_rejected")
            val subscription = precheckSubscriptionDetails(client, session)
            if (subscription.status in setOf(401, 403)) throw HiroError("apple_download_authorization_rejected", subscription.status)
            if (subscription.active == false || subscription.restricted) throw HiroError("apple_download_authorization_rejected")
            // Unknown precheck does not manufacture eligibility: the mandatory lease and track grants decide it.
            val leaseDocument = leaseRequest(client, session, "lease-start", null)
            val lease = createLease(client.profile.guid, leaseDocument)
            try {
                val packet = HiroSbsync.build(client.profile, session.dsid, HiroSbsync.SYNC_TYPE_TRACK)
                val body = try { HiroPlist.encode(linkedMapOf("guid" to client.profile.guid, "salableAdamId" to adamId.toString(),
                    "productType" to "S", "pricingParameters" to "SUBS", "price" to "0", "sbsync" to HiroCrypto.b64(packet))) }
                finally { packet.fill(0) }
                val response = try { client.request(session, DISPATCH, body, "POST", mapOf("Content-Type" to "application/x-apple-plist", "Accept" to "*/*")) }
                finally { body.fill(0) }
                if (response.status != 200) throw HiroError("apple_download_authorization_rejected", response.status)
                val document = HiroPlist.decode(response.body)
                validateReply(document, "apple_download_authorization_rejected")
                val item = document["songList"].hiroList().firstOrNull().hiroMap() ?: throw HiroError("apple_download_authorization_rejected")
                validateReply(item, "apple_download_authorization_rejected")
                val url = listOf("mp-hls-playlist-url", "hls-playlist-url").firstNotNullOfOrNull { (item[it] as? String)?.takeIf(String::isNotBlank) }
                    ?: item["assets"].hiroList().firstNotNullOfOrNull { (it.hiroMap()?.get("URL") as? String)?.takeIf(String::isNotBlank) }
                    ?: throw HiroError("apple_download_authorization_rejected")
                HiroAuthorization(HiroUrls.requireApple(url).toString(), adamId, true, document,
                    decodeBinary(item["ckc"]), extractKeybag(document) ?: lease.keybag?.copyOf(), lease)
            } catch (failure: Exception) { lease.clear(); throw failure }
        }

    /** Called before key/decrypt requests; binding leases remain a separate owner-managed type. */
    fun renew(client: HiroStoreClient, session: HiroStoreSession, authorization: HiroAuthorization) {
        protocol("apple_download_authorization_rejected") {
            val lease = authorization.lease ?: run {
                if (authorization.download) throw HiroError("apple_download_authorization_rejected")
                return@protocol
            }
            if (!lease.active) throw HiroError("apple_download_authorization_rejected")
            if (!lease.needsRenew()) return@protocol
            val document = leaseRequest(client, session, "lease-renew", authorization.adamId)
            val (duration, available) = validateLease(document)
            val now = System.currentTimeMillis()
            lease.renewedAtMs = now
            lease.durationSeconds = duration
            lease.expiresAtMs = now + duration * 1000
            if (available != null) lease.offlineSlotAvailable = available
            lease.renewCount++
            extractKeybag(document)?.let { bag ->
                lease.keybag?.fill(0)
                lease.keybag = bag
                authorization.keybag?.fill(0)
                authorization.keybag = bag.copyOf()
            }
        }
    }

    fun acquireCkc(client: HiroStoreClient, session: HiroStoreSession, tokens: HiroTokenState, authorization: HiroAuthorization, spc: ByteArray, keyUri: String, adamId: Long, offline: Boolean = false): ByteArray =
        protocol("apple_fps_failed") {
            if (adamId != authorization.adamId && adamId != 0L || spc.isEmpty() || spc.size > 1_048_576 || !keyUri.startsWith("skd://") || keyUri.length > 16_384 || tokens.musicUserToken.isEmpty()) {
                Timber.tag(TAG).w("FPS precheck failed: adam=$adamId authAdam=${authorization.adamId} spc=${spc.size} " +
                    "keyOk=${keyUri.startsWith("skd://")} keyLen=${keyUri.length} mutLen=${tokens.musicUserToken.length}")
                throw HiroError("apple_fps_failed")
            }
            renew(client, session, authorization)
            if (adamId == authorization.adamId) authorization.inlineCkc?.let { return@protocol it.copyOf() }
            // This is Hiro's store FPS request, not the main-process Widevine/catalog transport.
            // Online playback keys omit `offline`; sending `"offline":"true"` asks for an offline
            // lease and Apple answers status -1004 when the account has no free offline slot (which
            // is all streaming needs and why Hiro's CLI download default fails here).
            val payload = JSONObject().put("guid", session.guid)
            if (offline) payload.put("offline", "true")
            payload.put("adamId", adamId.toString()).put("spc", HiroCrypto.b64(spc)).put("keyUri", keyUri)
            val body = payload.toString().toByteArray(Charsets.UTF_8)
            Timber.tag(TAG).d("FPS request adam=$adamId key=${keyUri.substringAfterLast('/')} spc=${spc.size}B " +
                "guidLen=${session.guid.length} dsidLen=${session.dsid.length} pwdLen=${session.passwordToken.length} " +
                "sap=${client.sap != null} region=${session.storefront} offline=$offline")
            val response = try {
                client.request(session, FPS, body, "POST", mapOf("Content-Type" to "application/json"))
            } catch (failure: HiroError) {
                Timber.tag(TAG).w("FPS request error: ${failure.diagnostic} status=${failure.httpStatus} " +
                    "network=${failure.networkFailure} for adam=$adamId")
                throw failure
            }
            finally { body.fill(0) }
            if (response.status != 200) {
                Timber.tag(TAG).w("FPS HTTP ${response.status} for adam=$adamId key=${keyUri.substringAfterLast('/')}")
                throw HiroError("apple_fps_failed", response.status)
            }
            val document = try {
                HiroPlist.decode(response.body)
            } catch (failed: HiroError) {
                Timber.tag(TAG).w("FPS decode failed (${failed.diagnostic}, ${response.body.size}B, " +
                    "content-type=${response.header("Content-Type")})")
                throw HiroError("apple_fps_failed")
            }
            validateReply(document, "apple_fps_failed", "FPS")
            decodeBinary(document["ckc"]) ?: run {
                Timber.tag(TAG).w("FPS reply carried no CKC for adam=$adamId keys=${document.keys.take(12)}")
                throw HiroError("apple_fps_failed")
            }
        }

    private fun requestWeb(http: HiroHttp, initial: String, initialBody: ByteArray, headers: Map<String, String>): HiroHttpResponse {
        var url = initial
        var method = "POST"
        var body = initialBody
        for (hop in 0..3) {
            val response = http.request(url, body, headers, method)
            if (response.status !in HiroOkHttp.REDIRECTS) return response
            if (hop == 3) throw HiroError("apple_http_redirect_invalid")
            url = HiroUrls.redirect(url, response.header("Location"))
            if (response.status == 303 || response.status in setOf(301, 302)) { method = "GET"; body = byteArrayOf() }
        }
        throw HiroError("apple_http_redirect_invalid")
    }

    private fun leaseRequest(client: HiroStoreClient, session: HiroStoreSession, action: String, adamId: Long?): Map<String, Any?> {
        val packet = HiroSbsync.build(client.profile, session.dsid, HiroSbsync.SYNC_TYPE_LEASE)
        val document = JSONObject().put("guid", client.profile.guid).put("action", action).put("sbsync", HiroCrypto.b64(packet))
        packet.fill(0)
        if (adamId != null) document.put("salableAdamId", adamId)
        val body = document.toString().toByteArray(Charsets.UTF_8)
        val response = try { client.request(session, DISPATCH, body, "POST", mapOf("Content-Type" to "application/json", "Accept" to "*/*")) }
        finally { body.fill(0) }
        if (response.status != 200) throw HiroError("apple_download_authorization_rejected", response.status)
        return HiroPlist.decode(response.body)
    }

    private fun createLease(guid: String, document: Map<String, Any?>): HiroSubscriptionLease {
        val (duration, available) = validateLease(document)
        val now = System.currentTimeMillis()
        return HiroSubscriptionLease(guid, now, now, duration, now + duration * 1000, available, extractKeybag(document))
    }

    private fun validateLease(document: Map<String, Any?>): Pair<Long, Boolean?> {
        validateReply(document, "apple_download_authorization_rejected")
        val duration = (document["leaseDurationInSeconds"] as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it >= 1 && it <= (Long.MAX_VALUE - System.currentTimeMillis()) / 1000.0 }?.toLong()
            ?: throw HiroError("apple_download_authorization_rejected")
        val available = document["offlineSlotAvailable"] as? Boolean
        if (available == false) throw HiroError("apple_download_authorization_rejected")
        return duration to available
    }

    private fun validateReply(document: Map<String, Any?>, diagnostic: String, endpoint: String = "") {
        if (document["m-allowed"] == false || document["failureType"].hiroString().isNotBlank() ||
            document["errorCode"].hiroString() !in setOf("", "0") || document["status"].hiroString() !in setOf("", "0")) {
            // Fixed reply metadata only: never tokens, keys or message bodies.
            Timber.tag(TAG).w("$endpoint rejected: m-allowed=${document["m-allowed"]} failure=${document["failureType"]} " +
                "error=${document["errorCode"]} status=${document["status"]} keys=${document.keys.take(12)}")
            throw HiroError(diagnostic)
        }
    }

    private fun extractKeybag(document: Map<String, Any?>): ByteArray? {
        val item = document["songList"].hiroList().firstOrNull().hiroMap()
        for (source in listOfNotNull(document, item)) for (key in listOf("subKeyBag", "sub-key-bag", "subscription-key-bag")) {
            decodeBinary(source[key])?.let { return it }
        }
        return null
    }

    private fun decodeBinary(value: Any?): ByteArray? = when (value) {
        null -> null
        is ByteArray -> value.takeIf { it.isNotEmpty() }?.copyOf()
        is String -> if (value.isBlank()) null else try {
            decodeBase64(value).takeIf { it.isNotEmpty() } ?: throw HiroError("apple_fps_failed")
        } catch (_: Exception) {
            Timber.tag(TAG).w("decodeBinary failed for base64 string (len=${value.length})")
            throw HiroError("apple_fps_failed")
        }
        else -> {
            Timber.tag(TAG).w("decodeBinary unexpected type ${value.javaClass.simpleName}")
            throw HiroError("apple_fps_failed")
        }
    }

    /** Standard base64 first (Hiro's format), then URL-safe/no-padding variants used by some replies. */
    private fun decodeBase64(text: String): ByteArray {
        val cleaned = text.filterNot(Char::isWhitespace)
        val padded = cleaned.trimEnd('=').let { it + "=".repeat((4 - it.length % 4) % 4) }
        return try {
            HiroCrypto.unb64(cleaned)
        } catch (_: IllegalArgumentException) {
            try { java.util.Base64.getDecoder().decode(padded) }
            catch (_: IllegalArgumentException) { java.util.Base64.getUrlDecoder().decode(padded) }
        }
    }

    private inline fun <T> protocol(diagnostic: String, operation: () -> T): T = try { operation() }
    catch (failure: HiroError) {
        if (failure.diagnostic in setOf("apple_login_cancelled", "apple_store_session_rejected")) throw failure
        // Keep download lease denials distinct from malformed FPS responses.
        if (failure.diagnostic == "apple_download_authorization_rejected") throw failure
        Timber.tag(TAG).w("$diagnostic wrapped ${failure.diagnostic} (status=${failure.httpStatus}, network=${failure.networkFailure})")
        throw HiroError(diagnostic, failure.httpStatus, failure.networkFailure)
    } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
    catch (failure: Exception) {
        Timber.tag(TAG).w("$diagnostic threw ${failure.javaClass.simpleName}")
        throw HiroError(diagnostic)
    }
}
