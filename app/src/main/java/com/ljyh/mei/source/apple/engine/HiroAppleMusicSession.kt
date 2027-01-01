/* SPDX-License-Identifier: AGPL-3.0-only
 * Apple Music account sign-in for Lumison through the ported Hiro store protocol.
 * Adapted from Fantastic-Android's apple/runtime/HiroAppleRuntime.kt and AppleRuntimeService.kt
 * (2026-12-09); the UI-facing session contract stays the same as the previous native session.
 */
package com.ljyh.mei.source.apple.engine

import androidx.activity.ComponentActivity
import com.ljyh.mei.source.api.SourceErrorCode
import com.ljyh.mei.source.api.SourceException
import com.ljyh.mei.source.apple.AppleMusicSession
import com.ljyh.mei.source.apple.AppleMusicSessionState
import com.ljyh.mei.source.apple.hiro.HiroAnswer
import com.ljyh.mei.source.apple.hiro.HiroError
import com.ljyh.mei.source.apple.hiro.HiroNetworkFailure
import com.ljyh.mei.source.apple.hiro.HiroPrompt
import com.ljyh.mei.source.apple.web.AppleMusicCredentials
import com.ljyh.mei.source.apple.web.AppleMusicHttp
import com.ljyh.mei.source.apple.web.credentialRevision
import com.ljyh.mei.source.apple.web.tokenPresence
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Apple Music sign-in through the ported Hiro store protocol (pure Kotlin/JCA, no Apple libraries).
 *
 * The account screen collects the Apple ID, the password and the second-factor code; this class owns
 * the state machine around the blocking [HiroEngine.signIn] call and keeps the host's credential
 * store in sync:
 *
 * - [startSignIn] runs the exchange off the main thread and returns as soon as Hiro asks for a code
 *   ([signInState] becomes [NativeSignInState.AwaitingCode]) or the attempt is over;
 * - [submitCode] hands the six-digit device code to the waiting exchange and waits for its answer;
 * - after a successful exchange the amp tokens are minted by the engine, the media-user-token is
 *   written to [AppleMusicCredentials] and the account profile is refreshed best-effort;
 * - a cold start restores a persisted Hiro session (and mints tokens for a persisted store session
 *   that lacks them) without asking for the password again;
 * - [signOut] tears down the engine state and the stored credentials.
 *
 * Only one attempt may be in flight, which [singleFlight] enforces. Nothing here logs a password,
 * code, token or session document; [tokenPresence] and fixed diagnostics are the only log content.
 */
@Singleton
class HiroAppleMusicSession @Inject constructor(
    private val engine: HiroEngine,
    private val credentials: AppleMusicCredentials,
    private val http: AppleMusicHttp,
) : AppleMusicSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val singleFlight = Mutex()
    private val mutableSession = MutableStateFlow<AppleMusicSessionState>(AppleMusicSessionState.SignedOut)
    private val mutableSignIn = MutableStateFlow<NativeSignInState>(NativeSignInState.Idle)
    private val restored = CompletableDeferred<Unit>()

    @Volatile private var restoring = true

    /** The in-flight exchange, held so [submitCode] can answer its prompt. */
    private var activeAttempt: LoginAttempt? = null

    /** The worker running [HiroEngine.signIn], held so [submitCode] can wait for its answer. */
    private var activeJob: Job? = null

    override val state: StateFlow<AppleMusicSessionState> = mutableSession.asStateFlow()

    override val current: AppleMusicSessionState get() = mutableSession.value

    /** The persisted account is read off the main thread; consumers wait for it instead of guessing signed out. */
    override val isRestoring: Boolean get() = restoring

    override suspend fun awaitRestored() { restored.await() }

    /** What the account screen renders: idle, signing in, waiting for a code, done or failed. */
    val signInState: StateFlow<NativeSignInState> = mutableSignIn.asStateFlow()

    init {
        // A cold start can report the session before the account screen is opened. Restore reads only
        // app-private storage; no network or password is needed when amp tokens were persisted.
        scope.launch {
            try {
                restore()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                Timber.tag(TAG).d("Apple Music session restore failed (%s)", failureLabel(failed))
            } finally {
                restoring = false
                restored.complete(Unit)
            }
        }
    }

    /** The activity-based entry point does not apply: Hiro needs the Apple ID and password from the form. */
    override suspend fun signIn(host: ComponentActivity) {
        throw SourceException(SourceErrorCode.UNAVAILABLE, "Use the Apple Music account screen to sign in")
    }

    /**
     * Runs the Hiro sign-in exchange. Returns once the attempt either needs a six-digit code
     * ([signInState] becomes [NativeSignInState.AwaitingCode]) or is finished; the outcome is reported
     * through [signInState] instead of an exception because the screen is the only caller.
     */
    suspend fun startSignIn(email: String, password: String) = locked {
        if (mutableSignIn.value == NativeSignInState.SigningIn ||
            mutableSignIn.value == NativeSignInState.AwaitingCode
        ) {
            return@locked
        }
        val appleId = email.trim()
        if (appleId.isEmpty() || password.isEmpty()) {
            mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_REQUIRED)
            return@locked
        }
        mutableSignIn.value = NativeSignInState.SigningIn
        withContext(Dispatchers.IO) {
            if (!runCatching { engine.ensureStarted() }.getOrDefault(false)) {
                Timber.tag(TAG).d("sign-in refused: the engine did not initialize")
                mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.UNAVAILABLE)
                return@withContext
            }
            val attempt = LoginAttempt()
            activeAttempt = attempt
            val loginJob = scope.launch {
                try {
                    engine.signIn(
                        email = appleId,
                        password = password,
                        verification = { prompt -> awaitVerificationCode(attempt, prompt) },
                    )
                    if (attempt.cancelled.get() || activeAttempt !== attempt) return@launch
                    completeSignIn()
                } catch (cancelled: CancellationException) {
                    if (!attempt.cancelled.get() && activeAttempt === attempt) {
                        mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.CANCELLED)
                    }
                    throw cancelled
                } catch (failed: Exception) {
                    if (attempt.cancelled.get() || activeAttempt !== attempt) return@launch
                    mutableSignIn.value = NativeSignInState.Failed(classify(failed))
                    Timber.tag(TAG).d("Apple Music sign-in failed (%s)", failureLabel(failed))
                } finally {
                    if (activeAttempt === attempt) {
                        activeAttempt = null
                        activeJob = null
                    }
                }
            }
            activeJob = loginJob
            // Wait until Hiro asks for the code or the attempt finishes. The deadline only matters
            // before a prompt appears; once AwaitingCode is shown submitCode owns the wait.
            val deadline = System.currentTimeMillis() + SIGN_IN_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline &&
                !attempt.promptShown.isCompleted && !loginJob.isCompleted
            ) {
                delay(POLL_MS)
            }
            if (!attempt.promptShown.isCompleted && !loginJob.isCompleted) {
                cancelAttemptLocked(attempt)
                if (activeAttempt === attempt) {
                    activeAttempt = null
                    activeJob = null
                }
                val current = mutableSignIn.value
                if (current == NativeSignInState.SigningIn || current == NativeSignInState.AwaitingCode) {
                    mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.TIMEOUT)
                }
                Timber.tag(TAG).d("Apple Music sign-in got no prompt from Hiro")
            }
        }
    }

    /** Hands the six-digit second-factor code to the pending Hiro exchange and waits for its answer. */
    suspend fun submitCode(code: String) = locked {
        if (mutableSignIn.value != NativeSignInState.AwaitingCode) return@locked
        val attempt = activeAttempt ?: run {
            mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_REQUIRED)
            return@locked
        }
        val digits = code.filter(Char::isDigit)
        if (digits.length != CODE_LENGTH) {
            mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.VERIFICATION_REQUIRED)
            return@locked
        }
        val pending = attempt.answer ?: run {
            mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_REQUIRED)
            return@locked
        }
        withContext(Dispatchers.IO) {
            if (!pending.complete(HiroAnswer(0, digits))) {
                mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_REQUIRED)
                return@withContext
            }
            val job = activeJob
            if (job == null) {
                mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_REQUIRED)
                return@withContext
            }
            val finished = withTimeoutOrNull(CODE_TIMEOUT_MS) { job.join() }
            if (finished == null) {
                cancelAttemptLocked(attempt)
                if (activeAttempt === attempt) {
                    activeAttempt = null
                    activeJob = null
                }
                val current = mutableSignIn.value
                if (current == NativeSignInState.SigningIn || current == NativeSignInState.AwaitingCode) {
                    mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.TIMEOUT)
                }
                Timber.tag(TAG).d("Apple Music verification code exchange timed out")
            }
        }
    }

    /** Clears the account on this install: the Hiro state, the sealed session file and the token. */
    override suspend fun signOut() = withContext(Dispatchers.IO) {
        locked {
            activeAttempt?.let { attempt -> cancelAttemptLocked(attempt) }
            activeJob?.let { job -> withTimeoutOrNull(3_000L) { job.join() } }
            activeAttempt = null
            activeJob = null
            engine.resetAccountState()
            credentials.clear()
            mutableSignIn.value = NativeSignInState.Idle
            mutableSession.value = AppleMusicSessionState.SignedOut
            Timber.tag(TAG).d("Apple Music signed out")
        }
    }

    /** Blocks the Hiro login worker until [submitCode] provides the code. */
    private fun awaitVerificationCode(attempt: LoginAttempt, prompt: HiroPrompt): HiroAnswer {
        if (attempt.cancelled.get()) throw HiroError("apple_login_cancelled")
        // The account screen has one six-digit code field and no SMS/phone picker. Answering with
        // button 0 declines Hiro's SMS fallback, so a prompt always means "wait for the device code".
        val answer = CompletableDeferred<HiroAnswer>()
        attempt.answer = answer
        mutableSignIn.value = NativeSignInState.AwaitingCode
        attempt.promptShown.complete(Unit)
        val result = runBlocking { answer.await() }
        if (attempt.cancelled.get()) throw HiroError("apple_login_cancelled")
        return result
    }

    /** A prompt was answered (or the engine finished): publish the media-user-token and profile. */
    private suspend fun completeSignIn() {
        val token = engine.mediaUserToken()
        if (token == null) {
            mutableSignIn.value = NativeSignInState.Failed(SourceErrorCode.AUTH_EXPIRED)
            Timber.tag(TAG).d("sign-in completed without a media user token")
            return
        }
        val storefront = engine.storefront()
        credentials.store(token, storefront = storefront)
        mutableSession.value = AppleMusicSessionState.SignedIn(credentialRevision(token))
        mutableSignIn.value = NativeSignInState.SignedIn
        // The profile only labels the account screen; losing it must never undo a successful sign-in.
        try {
            val summary = http.accountSummary()
            credentials.updateProfile(summary.displayName, summary.storefront)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        Timber.tag(TAG).d(
            "Apple Music signed in via Hiro (storefront=%s, %s)",
            storefront ?: "unknown", tokenPresence(token),
        )
    }

    /**
     * Restores from app-private storage. A persisted amp-token state is enough to be signed in (the
     * previous native session behaved the same way); a persisted Store session without tokens gets
     * one attempt to mint them, since it needs no password. A rejected store session is cleared.
     */
    private suspend fun restore() = locked {
        withContext(Dispatchers.IO) {
            if (!runCatching { engine.ensureStarted() }.getOrDefault(false)) return@withContext
            val token = engine.mediaUserToken()
            if (token != null) {
                try {
                    credentials.store(token, storefront = engine.storefront())
                    mutableSession.value = AppleMusicSessionState.SignedIn(credentialRevision(token))
                    Timber.tag(TAG).d(
                        "Apple Music session restored via Hiro (storefront=%s, %s)",
                        engine.storefront() ?: "unknown", tokenPresence(token),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    Timber.tag(TAG).d("restored credentials could not be stored (%s)", failureLabel(failed))
                }
                return@withContext
            }
            if (!engine.hasAccount()) return@withContext
            try {
                engine.refreshTokens()
                val acquired = engine.mediaUserToken()
                if (acquired == null) return@withContext
                val storefront = engine.storefront()
                credentials.store(acquired, storefront = storefront)
                mutableSession.value = AppleMusicSessionState.SignedIn(credentialRevision(acquired))
                try {
                    val summary = http.accountSummary()
                    credentials.updateProfile(summary.displayName, summary.storefront)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
                Timber.tag(TAG).d(
                    "Apple Music session restored after token refresh (storefront=%s, %s)",
                    storefront ?: "unknown", tokenPresence(acquired),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                if (isSessionRejected(failed)) {
                    engine.resetAccountState()
                    try {
                        credentials.clear()
                    } catch (_: Exception) {
                    }
                    mutableSession.value = AppleMusicSessionState.SignedOut
                }
                Timber.tag(TAG).d("Apple Music stored session could not be restored (%s)", failureLabel(failed))
            }
        }
    }

    private fun cancelAttemptLocked(attempt: LoginAttempt) {
        attempt.cancelled.set(true)
        engine.cancelLogin()
        attempt.answer?.completeExceptionally(HiroError("apple_login_cancelled"))
        attempt.promptShown.complete(Unit)
    }

    /** Runs [block] with the single-flight lock held; the block suspends, so `withLock` cannot be used. */
    private suspend fun <T> locked(block: suspend () -> T): T {
        singleFlight.lock()
        try {
            return block()
        } finally {
            singleFlight.unlock()
        }
    }

    private fun isSessionRejected(failed: Throwable): Boolean =
        failed is HiroError && failed.diagnostic == "apple_store_session_rejected" &&
            failed.httpStatus in REJECT_STATUS

    private fun classify(failed: Throwable): SourceErrorCode = when (failed) {
        is SourceException -> failed.code
        is TimeoutCancellationException -> SourceErrorCode.TIMEOUT
        is HiroError -> when {
            failed.networkFailure == HiroNetworkFailure.Timeout -> SourceErrorCode.TIMEOUT
            failed.networkFailure != null -> SourceErrorCode.NETWORK
            failed.diagnostic == "apple_engine_unavailable" -> SourceErrorCode.UNAVAILABLE
            failed.diagnostic == "apple_session_storage_failed" ||
                failed.diagnostic == "apple_session_storage_unreadable" -> SourceErrorCode.UNAVAILABLE
            failed.diagnostic == "apple_login_cancelled" -> SourceErrorCode.CANCELLED
            failed.diagnostic == "apple_auth_account_missing" ||
                failed.diagnostic == "apple_auth_credentials_failed" -> SourceErrorCode.AUTH_REQUIRED
            failed.diagnostic.startsWith("apple_auth_rejected_") ||
                failed.diagnostic == "apple_auth_action_unsupported" ||
                failed.diagnostic == "apple_store_login_unconfirmed" ||
                failed.diagnostic == "apple_store_region_failed" ||
                failed.diagnostic == "apple_store_session_incomplete" ||
                failed.diagnostic == "apple_verification_rejected" ||
                failed.diagnostic == "apple_verification_invalid" ||
                failed.diagnostic == "apple_store_verification_unconfirmed" ||
                failed.diagnostic == "apple_store_account_mismatch" ||
                failed.diagnostic.startsWith("apple_store_http_") ||
                failed.diagnostic == "apple_store_session_rejected" -> SourceErrorCode.AUTH_REQUIRED
            failed.diagnostic == "apple_amp_token_failed" -> SourceErrorCode.AUTH_EXPIRED
            failed.diagnostic == "apple_http_failed" -> SourceErrorCode.NETWORK
            else -> SourceErrorCode.UNAVAILABLE
        }
        else -> SourceErrorCode.UNAVAILABLE
    }

    /** A log-safe failure label: fixed Hiro diagnostics, host error codes or the exception type. */
    private fun failureLabel(failed: Throwable): String = when (failed) {
        is HiroError -> failed.diagnostic
        is SourceException -> failed.code.name
        else -> failed.javaClass.simpleName
    }

    private class LoginAttempt {
        val cancelled = AtomicBoolean(false)
        val promptShown = CompletableDeferred<Unit>()

        @Volatile
        var answer: CompletableDeferred<HiroAnswer>? = null
    }

    private companion object {
        const val TAG = "AppleMusic"
        const val CODE_LENGTH = 6
        const val POLL_MS = 200L
        const val SIGN_IN_TIMEOUT_MS = 90_000L
        const val CODE_TIMEOUT_MS = 90_000L
        val REJECT_STATUS = setOf(401, 403)
    }
}
