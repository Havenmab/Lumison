/* SPDX-License-Identifier: AGPL-3.0-only
 * Hiro account/store orchestration for Lumison, adapted from Fantastic-Android's
 * apple/runtime/HiroAppleRuntime.kt and AppleAccountSession.kt (2026-12-09).
 * Modified 2026-12-31: synchronous engine facade, AndroidKeyStore + AtomicFile session
 * persistence, and thread-safe per-track authorization/content-key caches for streaming.
 */
package com.ljyh.mei.source.apple.engine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.ljyh.mei.source.api.SourceErrorCode
import com.ljyh.mei.source.api.SourceException
import com.ljyh.mei.source.apple.hiro.ContentKey
import com.ljyh.mei.source.apple.hiro.HiroAmpTokens
import com.ljyh.mei.source.apple.hiro.HiroAnswer
import com.ljyh.mei.source.apple.hiro.HiroAuthorization
import com.ljyh.mei.source.apple.hiro.HiroCkc
import com.ljyh.mei.source.apple.hiro.HiroDeviceProfile
import com.ljyh.mei.source.apple.hiro.HiroError
import com.ljyh.mei.source.apple.hiro.HiroFpsCertificate
import com.ljyh.mei.source.apple.hiro.HiroIdentity
import com.ljyh.mei.source.apple.hiro.HiroNetworkFailure
import com.ljyh.mei.source.apple.hiro.HiroOkHttp
import com.ljyh.mei.source.apple.hiro.HiroPrompt
import com.ljyh.mei.source.apple.hiro.HiroSap
import com.ljyh.mei.source.apple.hiro.HiroSpc
import com.ljyh.mei.source.apple.hiro.HiroStoreClient
import com.ljyh.mei.source.apple.hiro.HiroStoreSession
import com.ljyh.mei.source.apple.hiro.HiroSubPlayback
import com.ljyh.mei.source.apple.hiro.HiroTokenState
import com.ljyh.mei.source.apple.hiro.HiroWidevineManifest
import com.ljyh.mei.source.apple.hiro.storeLanguage
import com.ljyh.mei.source.apple.web.normalizeMediaUserToken
import com.ljyh.mei.source.apple.web.tokenPresence
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock
import org.json.JSONObject
import timber.log.Timber

/**
 * The engine facade the streaming/decryption path uses for Apple Music account material.
 *
 * Account setup, second-factor prompts and token acquisition belong to
 * [HiroAppleMusicSession]; this class owns the protocol state they produce and publishes only the
 * pieces playback needs:
 *
 * - [ensureStarted] restores the persisted account from app-private storage (local only: no network,
 *   no password, no second-factor code is ever stored);
 * - [manifestUrl] exchanges the account's amp tokens for a fresh playback/download HLS master URL;
 * - [contentKey] / [contentKeyDefaultIv] exchange SPC + CKC and cache the 16-byte AES key (and the
 *   CBC default IV bound to it) per `(adamId, keyUri)`, including the shared prefetch key fetched with
 *   `adamId == 0`;
 * - [resetAccountState] zeroizes in-memory keys and drops the sealed session file.
 *
 * All protocol mutations and cache access are serialized by [operationLock] so concurrent stream
 * workers and the foreground sign-in flow cannot interleave state changes. Network calls happen on
 * the caller's thread, never the main thread by contract; callers on a user-facing path should run
 * them on an IO dispatcher. Nothing here logs a token, password, code, cookie or session document.
 */
@Singleton
class HiroEngine @Inject constructor(@ApplicationContext private val context: Context) {
    private val operationLock = ReentrantLock()

    @Volatile private var initialized = false
    private var accountStore: HiroAccountStore? = null

    @Volatile private var profile: HiroDeviceProfile? = null
    @Volatile private var store: HiroStoreClient? = null
    @Volatile private var session: HiroStoreSession? = null
    @Volatile private var tokens: HiroTokenState? = null
    @Volatile private var http: HiroOkHttp? = null
    @Volatile private var certificate: HiroFpsCertificate? = null

    /** Playback authorizations kept for FPS/renew calls until refreshed or evicted. */
    private val authorizations = LinkedHashMap<AuthorizationKey, HiroAuthorization>(16, 0.75f, true)

    /** Content keys (and the CKC default IV) by track and key URI. Cleared on sign-out. */
    private val keyCache = LinkedHashMap<KeyId, CachedKey>(32, 0.75f, true)

    private val loginCancelled = AtomicBoolean(false)

    @Volatile private var loginHttp: HiroOkHttp? = null

    /**
     * Restores the persisted Hiro account state if this is the first call. Idempotent and safe to
     * call from any thread; returns false only when the local storage could not even be inspected.
     */
    fun ensureStarted(): Boolean {
        if (initialized) return true
        return try {
            operationLock.withLock {
                ensureInitializedLocked()
                true
            }
        } catch (failure: Exception) {
            Timber.tag(TAG).w("hiro engine init failed (%s)", failure.javaClass.simpleName)
            false
        }
    }

    /** The account's two-letter storefront (for example "us"), or null when signed out. */
    fun storefront(): String? = accountStorefront(session?.storefront)

    /** The media-user-token minted for the signed-in account, or null when none is stored. */
    fun mediaUserToken(): String? = normalizeMediaUserToken(tokens?.musicUserToken)

    /** Raw Store storefront header (for example "143441-1,29"); used only for diagnostics. */
    internal fun storefrontId(): String? = session?.storefront

    /** True when a persisted or authenticated store session is available (even without amp tokens). */
    internal fun hasAccount(): Boolean = ensureStarted() && session != null

    /**
     * Acquires a fresh HLS master playlist URL for [adamId] through `webPlayback` (streaming) or
     * `download` (offline). The returned URL is the master playlist, not a media playlist. A fresh
     * authorization is requested on every call; the previous one for the same track/kind is released.
     */
    fun manifestUrl(adamId: Long, download: Boolean = false): String = guarded {
        if (adamId <= 0L) throw SourceException(SourceErrorCode.INVALID_RESPONSE, "Apple Music track id is invalid")
        if (!ensureStarted()) throw SourceException(SourceErrorCode.UNAVAILABLE, "The Apple Music engine did not start")
        operationLock.withLock {
            val prepared = prepareClientLocked()
            val activeTokens = ensureTokensLocked(prepared)
            val authorization = try {
                if (download) HiroSubPlayback.download(prepared.client, prepared.session, activeTokens, adamId)
                else HiroSubPlayback.webPlayback(prepared.client, prepared.session, activeTokens, adamId)
            } catch (failure: HiroError) {
                noteEngineFailureLocked(adamId, failure)
                throw failure
            }
            rememberAuthorizationLocked(AuthorizationKey(adamId, download), authorization)
            authorization.manifestUrl
        }
    }

    /**
     * Resolves the Widevine HLS playlist Apple's web player offers for an AAC-only track. Unlike
     * [manifestUrl], the URL is not an encrypted FairPlay master: it is a Widevine `28:ctrp256`
     * asset whose key is exchanged through [widevineLicense].
     */
    internal fun widevineManifest(adamId: Long): HiroWidevineManifest = guarded {
        if (adamId <= 0L) throw SourceException(SourceErrorCode.INVALID_RESPONSE, "Apple Music track id is invalid")
        if (!ensureStarted()) throw SourceException(SourceErrorCode.UNAVAILABLE, "The Apple Music engine did not start")
        operationLock.withLock {
            val prepared = prepareClientLocked()
            val activeTokens = ensureTokensLocked(prepared)
            try {
                HiroSubPlayback.webPlaybackWidevine(prepared.client, activeTokens, adamId)
            } catch (failure: HiroError) {
                noteEngineFailureLocked(adamId, failure)
                throw failure
            }
        }
    }

    /** Exchanges a Widevine challenge for [adamId] with Apple's web playback license endpoint. */
    internal fun widevineLicense(
        adamId: Long,
        licenseUrl: String,
        keyUri: String,
        challenge: ByteArray,
    ): ByteArray = guarded {
        if (adamId <= 0L || licenseUrl.isBlank() || keyUri.isBlank() || challenge.isEmpty()) {
            throw SourceException(SourceErrorCode.INVALID_RESPONSE, "Apple Music Widevine license request is invalid")
        }
        if (!ensureStarted()) throw SourceException(SourceErrorCode.UNAVAILABLE, "The Apple Music engine did not start")
        operationLock.withLock {
            val prepared = prepareClientLocked()
            val activeTokens = ensureTokensLocked(prepared)
            try {
                HiroSubPlayback.widevineLicense(
                    prepared.client, prepared.session, activeTokens, adamId, licenseUrl, keyUri, challenge,
                )
            } catch (failure: HiroError) {
                noteEngineFailureLocked(adamId, failure)
                throw failure
            }
        }
    }

    /**
     * Returns a copy of the 16-byte AES content key for `keyUri` (an `skd://` key URI) on [adamId].
     *
     * The key is fetched once per `(adamId, keyUri)`, including the shared prefetch key where the
     * caller passes `adamId == 0`. The returned array is owned by the caller; cached material is
     * zeroized on eviction and on [resetAccountState].
     */
    fun contentKey(adamId: Long, keyUri: String): ByteArray = acquireKey(adamId, keyUri).key.copyOf()

    /**
     * Returns the CKC-provided default CBC IV for the same key, or null when the key material has no
     * default. Used only when a sample carries neither an explicit IV nor a constant IV in `tenc`.
     */
    fun contentKeyDefaultIv(adamId: Long, keyUri: String): ByteArray? =
        acquireKey(adamId, keyUri).defaultIv.copyOf()

    /** Cancels an in-flight sign-in without touching an already established account. */
    internal fun cancelLogin() {
        loginCancelled.set(true)
        loginHttp?.cancel()
    }

    /**
     * Drives Store login (including any verification prompt through [verification]) and then acquires
     * the amp tokens. On success the engine holds and has persisted the account; on a store-login
     * success followed by an amp-token failure the verified store session is kept (persisted without
     * tokens) so a later restart can retry token acquisition. Throws [HiroError] on failure.
     */
    internal fun signIn(
        email: String,
        password: String,
        verification: (HiroPrompt) -> HiroAnswer,
        stage: (String, Int) -> Unit = { _, _ -> },
    ) {
        if (!ensureStarted()) throw HiroError("apple_engine_unavailable")
        operationLock.withLock {
            val identity = HiroIdentity.fromUsername(email)
            val reusable = profile?.takeIf { it.androidId == identity.androidId && it.guid == identity.wrapperGuid }
            loginCancelled.set(false)
            val attemptHttp = HiroOkHttp { if (loginCancelled.get()) throw HiroError("apple_login_cancelled") }
            loginHttp = attemptHttp
            val client = HiroStoreClient(attemptHttp, reusable)
            var installed = false
            var storePersisted = false
            try {
                stage("hiro_bag", 1)
                val bag = client.loadBag()
                checkLoginActive()
                stage("hiro_bag", 2)
                stage("hiro_sap", 1)
                client.sap = HiroSap.open(attemptHttp, client.baseHeaders(), bag)
                checkLoginActive()
                stage("hiro_sap", 2)
                stage("hiro_store_login", 1)
                val authenticated = client.login(email, password, identity, verification, stage)
                checkLoginActive()
                stage("hiro_store_login", 2)
                installAccountLocked(attemptHttp, client, authenticated, reusedProfile = reusable)
                installed = true
                persistLocked()
                storePersisted = true
                stage("hiro_amp", 1)
                val acquired = HiroAmpTokens.acquire(client, authenticated, stage)
                checkLoginActive()
                persistTokensLocked(acquired)
                tokens = acquired
                stage("hiro_amp", 2)
            } catch (failure: Throwable) {
                val cancelled = loginCancelled.get() ||
                    (failure is HiroError && failure.diagnostic == "apple_login_cancelled")
                if (installed) {
                    // A verified store session survives a transient AMP failure so a restart can retry it.
                    if (cancelled || !storePersisted) clearAccountLocked()
                } else {
                    cleanupStagedLoginLocked(client, reusable)
                }
                if (cancelled && !(failure is HiroError && failure.diagnostic == "apple_login_cancelled")) {
                    throw HiroError("apple_login_cancelled")
                }
                throw failure
            } finally {
                if (loginHttp === attemptHttp) loginHttp = null
                loginCancelled.set(false)
            }
        }
    }

    /**
     * Reacquires the amp tokens when the stored ones are stale. Used when a cold start finds a
     * persisted store session whose token state is missing or expired. Throws [HiroError] on failure.
     */
    internal fun refreshTokens() {
        if (!ensureStarted()) throw HiroError("apple_engine_unavailable")
        operationLock.withLock {
            val prepared = prepareClientLocked()
            ensureTokensLocked(prepared)
        }
    }

    /** Drops the in-memory session, zeroizes cached key material and removes the sealed file. */
    fun resetAccountState() {
        ensureStarted()
        operationLock.withLock {
            clearAccountLocked()
        }
        Timber.tag(TAG).d("hiro account state cleared")
    }

    private fun ensureInitializedLocked() {
        if (initialized) return
        val accountStore = accountStore ?: HiroAccountStore(context.applicationContext).also { accountStore = it }
        val restored = accountStore.load()
        if (restored != null) {
            profile = restored.profile
            session = restored.storeSession
            tokens = restored.tokens
        }
        initialized = true
        Timber.tag(TAG).d(
            "hiro engine ready (session=%s, %s)",
            if (restored == null) "absent" else "present",
            tokenPresence(restored?.tokens?.musicUserToken),
        )
    }

    /** Makes sure the store client has its bag and SAP session; requires a restored/installed account. */
    private fun prepareClientLocked(): PreparedClient {
        ensureInitializedLocked()
        val accountProfile = profile ?: throw HiroError("apple_auth_account_missing")
        val accountSession = session ?: throw HiroError("apple_auth_account_missing")
        val currentHttp = http ?: HiroOkHttp { }.also { http = it }
        val currentCertificate = certificate
            ?: HiroFpsCertificate(context.applicationContext, currentHttp).also { certificate = it }
        val currentStore = store ?: HiroStoreClient(currentHttp, accountProfile).also { store = it }
        if (currentStore.sap == null) {
            val bag = currentStore.loadBag()
            currentStore.sap = HiroSap.open(currentHttp, currentStore.baseHeaders(accountSession.storefront), bag)
        }
        return PreparedClient(currentStore, accountSession, currentCertificate)
    }

    private fun ensureTokensLocked(prepared: PreparedClient): HiroTokenState {
        val current = tokens
        if (current != null && HiroAmpTokens.isFresh(current)) return current
        val acquired = try {
            HiroAmpTokens.acquire(prepared.client, prepared.session) { _, _ -> }
        } catch (failure: HiroError) {
            if (failure.diagnostic == "apple_store_session_rejected" && failure.httpStatus in AUTH_REJECT) {
                clearAccountLocked()
            }
            throw failure
        }
        tokens = acquired
        try {
            persistLocked()
        } catch (storage: HiroError) {
            // The in-memory token is usable; losing a disk save must not fail playback.
            Timber.tag(TAG).w("hiro amp token state not persisted (%s)", storage.diagnostic)
        }
        return acquired
    }

    private fun acquireKey(adamId: Long, keyUri: String): CachedKey = guarded {
        if (adamId < 0L) throw SourceException(SourceErrorCode.INVALID_RESPONSE, "Apple Music track id is invalid")
        if (!isValidKeyUri(keyUri)) {
            throw SourceException(SourceErrorCode.INVALID_RESPONSE, "Apple Music key URI is invalid")
        }
        if (!ensureStarted()) throw SourceException(SourceErrorCode.UNAVAILABLE, "The Apple Music engine did not start")
        operationLock.withLock { acquireKeyLocked(adamId, keyUri) }
    }

    private fun acquireKeyLocked(adamId: Long, keyUri: String): CachedKey {
        val id = KeyId(adamId, keyUri)
        keyCache[id]?.let { cached ->
            renewLeaseLocked(adamId)
            return cached
        }
        val prepared = prepareClientLocked()
        val activeTokens = ensureTokensLocked(prepared)
        val authorization = streamingAuthorization(adamId)
        val certificateBytes = prepared.certificate.certificate()
        val artifact = HiroSpc.buildSpc(certificateBytes, keyUri, adamId)
        val cached = artifact.use { spc ->
            val ckcBytes = try {
                HiroSubPlayback.acquireCkc(
                    prepared.client, prepared.session, activeTokens, authorization,
                    spc.bytes, keyUri, adamId,
                )
            } catch (failure: HiroError) {
                noteEngineFailureLocked(adamId, failure)
                throw failure
            }
            try {
                val message = HiroCkc.parseCkc(ckcBytes)
                val key: ContentKey = try {
                    HiroCkc.unwrapCkc(message, spc.materials)
                } finally {
                    message.close()
                }
                try {
                    CachedKey(key.key.copyOf(), key.defaultIv.copyOf())
                } finally {
                    key.close()
                }
            } finally {
                ckcBytes.fill(0)
            }
        }
        rememberKeyLocked(id, cached)
        return cached
    }

    /**
     * Streaming FPS requests only need the Store session identity; the webPlayback authorization is
     * only required for download leases/inline CKCs. Keeping key acquisition independent of
     * webPlayback also means a region-specific webPlayback rejection cannot block playback when the
     * catalogue already supplied the encrypted master (the common case).
     */
    private fun streamingAuthorization(adamId: Long): HiroAuthorization =
        HiroAuthorization("", adamId, false, null, null, null, null)

    private fun renewLeaseLocked(adamId: Long) {
        if (adamId <= 0L) return
        val authorization = authorizations[AuthorizationKey(adamId, false)]
            ?: authorizations[AuthorizationKey(adamId, true)]
            ?: return
        if (authorization.lease == null) return
        val prepared = prepareClientLocked()
        try {
            HiroSubPlayback.renew(prepared.client, prepared.session, authorization)
        } catch (failure: HiroError) {
            evictAuthorizationLocked(AuthorizationKey(authorization.adamId, authorization.download))
            noteEngineFailureLocked(adamId, failure)
            throw failure
        }
    }

    private fun rememberAuthorizationLocked(key: AuthorizationKey, authorization: HiroAuthorization) {
        authorizations.remove(key)?.clear()
        while (authorizations.size >= MAX_AUTHORIZATIONS) {
            val eldest = authorizations.keys.firstOrNull() ?: break
            authorizations.remove(eldest)?.clear()
        }
        authorizations[key] = authorization
    }

    private fun evictAuthorizationLocked(key: AuthorizationKey) {
        authorizations.remove(key)?.clear()
    }

    private fun rememberKeyLocked(id: KeyId, key: CachedKey) {
        keyCache.remove(id)?.clear()
        while (keyCache.size >= MAX_KEYS) {
            val eldest = keyCache.keys.firstOrNull() ?: break
            keyCache.remove(eldest)?.clear()
        }
        keyCache[id] = key
    }

    private fun noteEngineFailureLocked(adamId: Long, failure: HiroError) {
        if (failure.diagnostic == "apple_store_session_rejected" && failure.httpStatus in AUTH_REJECT) {
            clearAccountLocked()
            return
        }
        if (failure.diagnostic == "apple_download_authorization_rejected" || failure.diagnostic == "apple_playback_authorization_rejected") {
            val keys = authorizations.keys.filter { it.adamId == adamId }
            keys.forEach(::evictAuthorizationLocked)
        }
    }

    private fun installAccountLocked(
        currentHttp: HiroOkHttp,
        client: HiroStoreClient,
        authenticated: HiroStoreSession,
        reusedProfile: HiroDeviceProfile?,
    ) {
        val newProfile = client.currentProfile ?: throw HiroError("apple_profile_provision_failed")
        val oldStore = store
        val oldSession = session
        val oldProfile = profile
        clearPlaybackCachesLocked()
        if (oldStore !== client) runCatching { oldStore?.sap?.close() }
        if (oldSession !== authenticated) runCatching { oldSession?.clear() }
        if (oldProfile != null && oldProfile !== newProfile && oldProfile !== reusedProfile) zeroizeProfile(oldProfile)
        profile = newProfile
        store = client
        session = authenticated
        tokens = null
        http = currentHttp
        certificate = HiroFpsCertificate(context.applicationContext, currentHttp)
    }

    private fun cleanupStagedLoginLocked(client: HiroStoreClient, reusedProfile: HiroDeviceProfile?) {
        runCatching { client.sap?.close() }
        val staged = client.currentProfile
        if (staged != null && staged !== reusedProfile) zeroizeProfile(staged)
    }

    private fun clearAccountLocked(deletePersisted: Boolean = true) {
        clearPlaybackCachesLocked()
        val oldStore = store
        val oldSession = session
        val oldProfile = profile
        store = null
        session = null
        profile = null
        tokens = null
        http = null
        certificate = null
        runCatching { oldStore?.sap?.close() }
        runCatching { oldSession?.clear() }
        if (oldProfile != null) zeroizeProfile(oldProfile)
        if (deletePersisted) runCatching { accountStore?.clear() }
    }

    private fun clearPlaybackCachesLocked() {
        keyCache.values.forEach { it.clear() }
        keyCache.clear()
        authorizations.values.forEach { it.clear() }
        authorizations.clear()
    }

    private fun persistLocked() {
        val persisted = HiroPersistedAccount(
            profile ?: throw HiroError("apple_auth_account_missing"),
            session ?: throw HiroError("apple_auth_account_missing"),
            tokens,
        )
        (accountStore ?: throw HiroError("apple_session_storage_failed")).save(persisted)
    }

    private fun persistTokensLocked(acquired: HiroTokenState) {
        val persisted = HiroPersistedAccount(
            profile ?: throw HiroError("apple_auth_account_missing"),
            session ?: throw HiroError("apple_auth_account_missing"),
            acquired,
        )
        (accountStore ?: throw HiroError("apple_session_storage_failed")).save(persisted)
    }

    private fun checkLoginActive() {
        if (loginCancelled.get()) throw HiroError("apple_login_cancelled")
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (failure: HiroError) {
        throw mapError(failure)
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    }

    private fun mapError(failure: HiroError): SourceException {
        val diagnostic = failure.diagnostic
        Timber.tag(TAG).w(
            "hiro request failed: %s status=%d network=%s",
            diagnostic,
            failure.httpStatus,
            failure.networkFailure ?: "none",
        )
        val code = when {
            diagnostic == "apple_engine_unavailable" ||
                diagnostic == "apple_session_storage_failed" ||
                diagnostic == "apple_session_storage_unreadable" -> SourceErrorCode.UNAVAILABLE
            diagnostic == "apple_login_cancelled" -> SourceErrorCode.CANCELLED
            diagnostic == "apple_auth_account_missing" ||
                diagnostic == "apple_auth_credentials_failed" -> SourceErrorCode.AUTH_REQUIRED
            diagnostic == "apple_store_session_rejected" ->
                if (failure.httpStatus in AUTH_REJECT) SourceErrorCode.AUTH_EXPIRED else SourceErrorCode.UNAVAILABLE
            diagnostic == "apple_amp_token_failed" -> when (failure.httpStatus) {
                in AUTH_REJECT -> SourceErrorCode.AUTH_EXPIRED
                0 -> SourceErrorCode.NETWORK
                else -> SourceErrorCode.UNAVAILABLE
            }
            diagnostic == "apple_http_failed" ->
                if (failure.networkFailure == HiroNetworkFailure.Timeout) SourceErrorCode.TIMEOUT else SourceErrorCode.NETWORK
            diagnostic == "apple_playback_authorization_rejected" ||
                diagnostic == "apple_widevine_license_rejected" ||
                diagnostic == "apple_download_authorization_rejected" ||
                diagnostic == "apple_fps_failed" || diagnostic.startsWith("apple_fps_") -> when {
                failure.networkFailure != null ->
                    if (failure.networkFailure == HiroNetworkFailure.Timeout) SourceErrorCode.TIMEOUT else SourceErrorCode.NETWORK
                failure.httpStatus in AUTH_REJECT -> SourceErrorCode.AUTH_EXPIRED
                else -> SourceErrorCode.UNAVAILABLE
            }
            failure.networkFailure != null ->
                if (failure.networkFailure == HiroNetworkFailure.Timeout) SourceErrorCode.TIMEOUT else SourceErrorCode.NETWORK
            failure.httpStatus == 404 || failure.httpStatus == 410 -> SourceErrorCode.NOT_FOUND
            failure.httpStatus in AUTH_REJECT -> SourceErrorCode.AUTH_EXPIRED
            else -> SourceErrorCode.UNAVAILABLE
        }
        return SourceException(code, "Apple Music engine request failed ($diagnostic)").apply { initCause(failure) }
    }

    private fun accountStorefront(raw: String?): String? {
        val id = raw?.trim().orEmpty()
        if (id.isEmpty()) return null
        val language = runCatching { storeLanguage(id) }.getOrDefault("en-US")
        val region = language.substringAfter('-', "").lowercase()
        return if (region.length == 2) region else "us"
    }

    private fun isValidKeyUri(keyUri: String): Boolean =
        keyUri.startsWith("skd://") && keyUri.length <= MAX_KEY_URI_LENGTH

    private fun zeroizeProfile(profile: HiroDeviceProfile) {
        runCatching {
            profile.state.profileData.fill(0)
            profile.state.secondary.fill(0)
            profile.state.encryptedSeed.fill(0)
            profile.state.extraData.fill(0)
        }
    }

    private data class PreparedClient(
        val client: HiroStoreClient,
        val session: HiroStoreSession,
        val certificate: HiroFpsCertificate,
    )

    private data class AuthorizationKey(val adamId: Long, val download: Boolean)

    private data class KeyId(val adamId: Long, val keyUri: String)

    private class CachedKey(val key: ByteArray, val defaultIv: ByteArray) {
        fun clear() {
            key.fill(0)
            defaultIv.fill(0)
        }
    }

    private companion object {
        const val TAG = "AppleMusicEngine"
        val AUTH_REJECT = setOf(401, 403)
        const val MAX_AUTHORIZATIONS = 64
        const val MAX_KEYS = 256
        const val MAX_KEY_URI_LENGTH = 16_384
    }
}

/**
 * Sealed on-disk representation of the Hiro protocol state. It contains the provisioned device
 * profile, the Store session (cookies and the account password token) and amp tokens, never the
 * Apple ID password or any verification code. Only the Keystore-encrypted envelope reaches disk.
 */
private class HiroPersistedAccount(
    val profile: HiroDeviceProfile,
    val storeSession: HiroStoreSession,
    val tokens: HiroTokenState?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schema", SCHEMA)
        .put("profile", profile.toJson())
        .put("storeSession", storeSession.toJson())
        .put("tokens", tokens?.toJson() ?: JSONObject.NULL)

    override fun toString(): String = "HiroPersistedAccount(redacted)"

    companion object {
        const val SCHEMA = 1

        fun fromJson(json: JSONObject): HiroPersistedAccount {
            if (json.optInt("schema", -1) != SCHEMA) throw HiroError("apple_session_unreadable")
            val profile = HiroDeviceProfile.fromJson(json.getJSONObject("profile"))
            val session = HiroStoreSession.fromJson(json.getJSONObject("storeSession"))
            val tokens = if (json.isNull("tokens")) null else HiroTokenState.fromJson(json.getJSONObject("tokens"))
            if (profile.guid != session.guid || profile.machineIdHeader() != session.machineId) {
                throw HiroError("apple_session_unreadable")
            }
            return HiroPersistedAccount(profile, session, tokens)
        }
    }
}

/**
 * App-private storage for [HiroPersistedAccount]: AES-256-GCM under an AndroidKeyStore key (StrongBox
 * when available) in an AtomicFile under `noBackupFilesDir`. There is no plaintext fallback: a file
 * that cannot be opened or parsed reads as absent, and a failed write fails sign-in rather than
 * storing secrets in the clear.
 */
private class HiroAccountStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
    private val cipher = HiroSessionCipher()

    fun load(): HiroPersistedAccount? {
        val sealed = try {
            readFile()
        } catch (failure: Exception) {
            Timber.tag(TAG).w("hiro account state unreadable on disk (%s)", failure.javaClass.simpleName)
            return null
        } ?: return null
        val plain = try {
            cipher.open(sealed)
        } catch (failure: Exception) {
            Timber.tag(TAG).w("hiro account state could not be opened (%s); discarding", failure.javaClass.simpleName)
            clear()
            return null
        } finally {
            sealed.fill(0)
        }
        try {
            val json = JSONObject(String(plain, Charsets.UTF_8))
            return HiroPersistedAccount.fromJson(json)
        } catch (failure: Exception) {
            Timber.tag(TAG).w("hiro account state malformed (%s); discarded", failure.javaClass.simpleName)
            clear()
            return null
        } finally {
            plain.fill(0)
        }
    }

    fun save(account: HiroPersistedAccount) {
        val plain = account.toJson().toString().toByteArray(Charsets.UTF_8)
        var sealed: ByteArray? = null
        try {
            sealed = cipher.seal(plain)
            writeFile(sealed)
        } catch (failure: Exception) {
            throw HiroError("apple_session_storage_failed")
        } finally {
            plain.fill(0)
            sealed?.fill(0)
        }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    private fun readFile(): ByteArray? {
        val input = try {
            file.openRead()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        return input.use { stream ->
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = stream.read(chunk)
                if (count < 0) break
                if (output.size() + count > MAX_FILE_BYTES) throw IOException("hiro session file too large")
                output.write(chunk, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun writeFile(bytes: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private companion object {
        const val TAG = "AppleMusicEngine"
        const val FILE_NAME = "hiro-account-session.enc"
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
    }
}

/** AES-256-GCM with a device-bound key that never leaves the AndroidKeyStore. */
private class HiroSessionCipher {
    @Volatile private var cached: SecretKey? = null

    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain)
        return MAGIC + byteArrayOf(iv.size.toByte()) + iv + encrypted
    }

    fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < MAGIC.size + 2 || !sealed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw IOException("hiro session envelope invalid")
        }
        val ivLength = sealed[MAGIC.size].toInt() and 0xFF
        if (ivLength !in 1..32 || sealed.size < MAGIC.size + 1 + ivLength + TAG_BYTES) {
            throw IOException("hiro session envelope invalid")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, MAGIC.size + 1, ivLength))
        cipher.updateAAD(AAD)
        val offset = MAGIC.size + 1 + ivLength
        return cipher.doFinal(sealed, offset, sealed.size - offset)
    }

    private fun key(): SecretKey = cached ?: synchronized(this) {
        cached ?: run {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = runCatching { store.getKey(ALIAS, null) as? SecretKey }.getOrNull()
            (existing ?: run {
                runCatching { store.deleteEntry(ALIAS) }
                generate(strongBox = true) ?: generate(strongBox = false)
            }
                ?: throw IllegalStateException("hiro keystore key unavailable")).also { cached = it }
        }
    }

    private fun generate(strongBox: Boolean): SecretKey? = runCatching {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply { if (strongBox) setIsStrongBoxBacked(true) }
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }.getOrNull()

    private companion object {
        const val ALIAS = "hiro-account-session-v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BYTES = 16
        val MAGIC = "HIR1".toByteArray(Charsets.US_ASCII)
        val AAD = "com.ljyh.mei.apple.hiro.account.v1".toByteArray(Charsets.US_ASCII)
    }
}
