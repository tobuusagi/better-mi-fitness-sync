package com.bettermifitness.sync.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.data.MiRegionDiscovery
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.CredentialsStore
import com.bettermifitness.sync.i18n.L10n
import com.mifitness.miclient.auth.LoginResult
import com.mifitness.miclient.auth.MiAuth
import com.mifitness.miclient.auth.MiCredentials
import com.mifitness.miclient.auth.OtpChannel
import com.mifitness.miclient.auth.OtpSendCaptcha
import com.mifitness.miclient.auth.PictureCaptcha
import com.mifitness.miclient.auth.SendOtpResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LoginStep {
    Credentials,
    Otp,
    Captcha,
    BrowserFallback,
}

data class LoginUiState(
    val step: LoginStep = LoginStep.Credentials,
    val email: String = "",
    val password: String = "",
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val otpMaskedTarget: String = "",
    val otpChannels: List<OtpChannel> = listOf(OtpChannel.Email),
    val otpChannel: OtpChannel = OtpChannel.Email,
    val loginSucceeded: Boolean = false,
    val browserLoginUrl: String = "",
    val captchaImage: ByteArray? = null,
    val captchaIck: String = "",
    val captchaLoading: Boolean = false,
)

class LoginViewModel(
    private val miAuth: MiAuth,
    private val sessionManager: MiSessionManager,
    private val credentialsStore: CredentialsStore,
    private val regionDiscovery: MiRegionDiscovery,
) : ViewModel() {

    val uiState: StateFlow<LoginUiState>
        field = MutableStateFlow(LoginUiState())

    private var otpChallenge: LoginResult.OtpRequired? = null

    /**
     * The picture challenge on the Captcha step, whichever leg issued it:
     * password login ([LoginResult.CaptchaRequired]) or an OTP send gated
     * by a captcha ([OtpSendCaptcha]). One step, one refresh, one submit.
     */
    private var captchaChallenge: PictureCaptcha? = null

    /**
     * OTP-send captcha return context: Back returns to OTP only when a
     * code was already sent (resend or channel switch); on the first
     * send no code exists yet, so Back goes to credentials.
     */
    private var otpCaptchaBackToOtp: Boolean = false
    private var otpCaptchaSentMessage: String? = null

    private fun clearCaptchaChallenge() {
        captchaChallenge = null
        otpCaptchaBackToOtp = false
        otpCaptchaSentMessage = null
    }

    /**
     * When true, Back on browser returns to OTP (user chose browser from OTP).
     * When false, Back returns to credentials (OTP was skipped — e.g. send rate-limited).
     */
    private var browserBackGoesToOtp: Boolean = false

    fun onEmailChange(value: String) {
        uiState.update { it.copy(email = value) }
    }

    fun onPasswordChange(value: String) {
        uiState.update { it.copy(password = value) }
    }

    fun signIn() {
        val email = uiState.value.email.trim()
        val password = uiState.value.password
        if (email.isBlank() || password.isBlank()) return

        viewModelScope.launch {
            uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val deviceId = credentialsStore.ensureDeviceId()
                when (val result = miAuth.login(email = email, password = password, deviceId = deviceId)) {
                    is LoginResult.Success -> persistAndSucceed(result.credentials)
                    is LoginResult.CaptchaRequired -> {
                        otpChallenge = null
                        enterCaptchaChallenge(result, errorMessage = null)
                    }
                    is LoginResult.OtpRequired -> enterOtpChallenge(result)
                }
            } catch (e: Exception) {
                uiState.update {
                    it.copy(isLoading = false, errorMessage = e.message ?: L10n.text(L10n.loginFailed))
                }
            }
        }
    }

    /**
     * Parks an OTP challenge on the channel Xiaomi actually offers for this
     * account. Email stays the default when both are offered; phone-only
     * accounts (CN accounts may have no email option at all) go straight
     * to SMS instead of a doomed email code. Send failure (rate limit)
     * falls back to browser login, which bypasses OTP with the trusted id.
     */
    private suspend fun enterOtpChallenge(result: LoginResult.OtpRequired) {
        otpChallenge = result
        clearCaptchaChallenge()
        browserBackGoesToOtp = false
        // No OTP exists when notificationUrl is blank (captcha or 2FA gate):
        // with no code to send, browser is the only path. A real OTP
        // challenge always carries notificationUrl.
        if (result.notificationUrl.isBlank()) {
            otpChallenge = null
            val url = browserLoginUrl()
            uiState.update {
                it.copy(
                    isLoading = false,
                    step = LoginStep.BrowserFallback,
                    otpMaskedTarget = "",
                    browserLoginUrl = url,
                    errorMessage = L10n.text(L10n.loginBrowserRequired),
                )
            }
            return
        }
        try {
            val channels = result.availableChannels()
            val channel = if (OtpChannel.Email in channels) {
                OtpChannel.Email
            } else {
                channels.first()
            }
            // Park the OTP fields before sending: if Xiaomi gates the
            // send behind a picture captcha, solving it lands on the OTP
            // step with the target and channels already in place.
            uiState.update {
                it.copy(
                    otpMaskedTarget = result.maskedTarget,
                    otpChannels = channels,
                    otpChannel = channel,
                )
            }
            when (val sent = result.sendOtp(channel)) {
                is SendOtpResult.Sent -> uiState.update {
                    it.copy(isLoading = false, step = LoginStep.Otp, errorMessage = null)
                }
                is SendOtpResult.CaptchaRequired -> enterOtpSendCaptcha(
                    challenge = sent.challenge,
                    backToOtp = false,
                    sentMessage = null,
                )
            }
        } catch (e: Exception) {
            otpChallenge = null
            val url = browserLoginUrl()
            uiState.update {
                it.copy(
                    isLoading = false,
                    step = LoginStep.BrowserFallback,
                    otpMaskedTarget = "",
                    browserLoginUrl = url,
                    errorMessage = e.message ?: L10n.text(L10n.loginSendCodeFailed),
                )
            }
        }
    }

    /** Switches to the other offered verification channel and sends a fresh code on it. */
    fun switchOtpChannel() {
        val challenge = otpChallenge ?: return
        val channel = uiState.value.otpChannels.firstOrNull { it != uiState.value.otpChannel }
            ?: return
        viewModelScope.launch {
            uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                when (val sent = challenge.sendOtp(channel)) {
                    is SendOtpResult.Sent -> uiState.update {
                        it.copy(
                            isLoading = false,
                            otpChannel = channel,
                            errorMessage = L10n.text(L10n.loginCodeResent),
                        )
                    }
                    is SendOtpResult.CaptchaRequired -> enterOtpSendCaptcha(
                        challenge = sent.challenge,
                        backToOtp = true,
                        sentMessage = L10n.text(L10n.loginCodeResent),
                    )
                }
            } catch (e: Exception) {
                uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = L10n.textFmt(L10n.loginResendFailed, e.message ?: ""),
                    )
                }
            }
        }
    }

    fun verifyOtp(code: String) {
        // A queued auto-submit must not verify after the user left OTP
        // (e.g. chose browser recovery, which retains the challenge).
        if (uiState.value.step != LoginStep.Otp) return
        val challenge = otpChallenge ?: return
        viewModelScope.launch {
            uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val credentials = challenge.verifyOtp(code, uiState.value.otpChannel)
                persistAndSucceed(credentials)
            } catch (e: Exception) {
                val msg = e.message ?: L10n.text(L10n.loginVerificationFailed)
                if (shouldFallbackToBrowser(msg)) {
                    browserBackGoesToOtp = true
                    val url = browserLoginUrl()
                    uiState.update {
                        it.copy(
                            isLoading = false,
                            step = LoginStep.BrowserFallback,
                            browserLoginUrl = url,
                            errorMessage =
                                L10n.text(L10n.loginBrowserRequired),
                        )
                    }
                } else {
                    uiState.update { it.copy(isLoading = false, errorMessage = msg) }
                }
            }
        }
    }

    fun resendOtp() {
        val challenge = otpChallenge ?: return
        viewModelScope.launch {
            uiState.update { it.copy(errorMessage = null) }
            try {
                when (val sent = challenge.sendOtp(uiState.value.otpChannel)) {
                    is SendOtpResult.Sent -> uiState.update {
                        it.copy(errorMessage = L10n.text(L10n.loginCodeResent))
                    }
                    is SendOtpResult.CaptchaRequired -> enterOtpSendCaptcha(
                        challenge = sent.challenge,
                        backToOtp = true,
                        sentMessage = L10n.text(L10n.loginCodeResent),
                    )
                }
            } catch (e: Exception) {
                uiState.update {
                    it.copy(errorMessage = L10n.textFmt(L10n.loginResendFailed, e.message ?: ""))
                }
            }
        }
    }

    /** Parks a picture challenge and loads its first image for the Captcha step. */
    private fun enterCaptchaChallenge(
        challenge: PictureCaptcha,
        errorMessage: String?,
    ) {
        captchaChallenge = challenge
        if (challenge !is OtpSendCaptcha) {
            otpCaptchaBackToOtp = false
            otpCaptchaSentMessage = null
        }
        viewModelScope.launch {
            uiState.update {
                it.copy(
                    isLoading = false,
                    step = LoginStep.Captcha,
                    // Keep the current image until the fresh one arrives: the
                    // code the user types always belongs to the shown picture.
                    captchaLoading = true,
                    errorMessage = errorMessage,
                )
            }
            try {
                val image = challenge.fetchImage()
                uiState.update {
                    it.copy(captchaImage = image.bytes, captchaIck = image.ick, captchaLoading = false)
                }
            } catch (e: Exception) {
                uiState.update {
                    it.copy(
                        captchaLoading = false,
                        errorMessage = e.message ?: L10n.text(L10n.loginCaptchaLoadFailed),
                    )
                }
            }
        }
    }

    /**
     * Parks an OTP-send picture captcha on the shared Captcha step. The
     * OTP challenge stays parked underneath: solving the picture retries
     * the send on its session and lands on OTP entry. A captcha type the
     * user cannot type keeps the browser path instead.
     */
    private suspend fun enterOtpSendCaptcha(
        challenge: OtpSendCaptcha,
        backToOtp: Boolean,
        sentMessage: String?,
        errorMessage: String? = null,
    ) {
        if (!challenge.isPictureCaptcha) {
            clearCaptchaChallenge()
            browserBackGoesToOtp = backToOtp && otpChallenge != null
            if (!browserBackGoesToOtp) otpChallenge = null
            val url = browserLoginUrl()
            uiState.update {
                it.copy(
                    isLoading = false,
                    step = LoginStep.BrowserFallback,
                    otpMaskedTarget = if (browserBackGoesToOtp) it.otpMaskedTarget else "",
                    browserLoginUrl = url,
                    captchaImage = null,
                    captchaIck = "",
                    captchaLoading = false,
                    errorMessage = L10n.text(L10n.loginBrowserRequired),
                )
            }
            return
        }
        otpCaptchaBackToOtp = backToOtp
        otpCaptchaSentMessage = sentMessage
        enterCaptchaChallenge(challenge, errorMessage = errorMessage)
    }

    fun refreshCaptcha() {
        val challenge = captchaChallenge ?: return
        if (uiState.value.captchaLoading) return
        viewModelScope.launch {
            uiState.update { it.copy(captchaLoading = true, errorMessage = null) }
            try {
                val image = challenge.fetchImage()
                uiState.update {
                    it.copy(captchaImage = image.bytes, captchaIck = image.ick, captchaLoading = false)
                }
            } catch (e: Exception) {
                uiState.update {
                    it.copy(
                        captchaLoading = false,
                        errorMessage = e.message ?: L10n.text(L10n.loginCaptchaLoadFailed),
                    )
                }
            }
        }
    }

    fun submitCaptcha(code: String) {
        val challenge = captchaChallenge ?: return
        val trimmed = code.trim()
        if (trimmed.isEmpty()) {
            uiState.update { it.copy(errorMessage = L10n.text(L10n.loginCaptchaEmpty)) }
            return
        }
        // ick may be blank when Xiaomi sent none with the picture; the
        // official SDK still submits the typed code in that case.
        val ick = uiState.value.captchaIck
        viewModelScope.launch {
            uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                when (challenge) {
                    is LoginResult.CaptchaRequired ->
                        when (val result = challenge.submitCode(trimmed, ick)) {
                            is LoginResult.Success -> persistAndSucceed(result.credentials)
                            is LoginResult.CaptchaRequired -> {
                                // Wrong code: park the fresh challenge and load a new
                                // picture. Do NOT auto-route here: the user may have
                                // escaped to the browser meanwhile;
                                // enterCaptchaChallenge owns that choice.
                                enterCaptchaChallenge(
                                    result,
                                    errorMessage = L10n.text(L10n.loginCaptchaWrong),
                                )
                            }
                            is LoginResult.OtpRequired -> enterOtpChallenge(result)
                        }
                    is OtpSendCaptcha ->
                        when (val result = challenge.submitCode(trimmed, ick)) {
                            is SendOtpResult.Sent -> {
                                val sentMessage = otpCaptchaSentMessage
                                clearCaptchaChallenge()
                                uiState.update {
                                    it.copy(
                                        isLoading = false,
                                        step = LoginStep.Otp,
                                        otpChannel = challenge.channel,
                                        errorMessage = sentMessage,
                                        captchaImage = null,
                                        captchaIck = "",
                                        captchaLoading = false,
                                    )
                                }
                            }
                            is SendOtpResult.CaptchaRequired -> enterOtpSendCaptcha(
                                challenge = result.challenge,
                                backToOtp = otpCaptchaBackToOtp,
                                sentMessage = otpCaptchaSentMessage,
                                errorMessage = L10n.text(L10n.loginCaptchaWrong),
                            )
                        }
                }
            } catch (e: Exception) {
                if (challenge is OtpSendCaptcha && uiState.value.step == LoginStep.Captcha) {
                    // The picture session may be spent by the failed send:
                    // load a fresh picture under the error so the next try
                    // types a code that matches what is shown.
                    enterCaptchaChallenge(
                        challenge,
                        errorMessage = e.message ?: L10n.text(L10n.loginSendCodeFailed),
                    )
                } else {
                    uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = e.message ?: L10n.text(L10n.loginFailed),
                        )
                    }
                }
            }
        }
    }

    fun goBackFromCaptcha() {
        // An OTP-send captcha from resend/switch returns to the OTP step
        // (the earlier code may still work); every other captcha backs
        // out to credentials and drops its challenge.
        val backToOtp = captchaChallenge is OtpSendCaptcha &&
            otpCaptchaBackToOtp && otpChallenge != null
        clearCaptchaChallenge()
        if (!backToOtp) otpChallenge = null
        uiState.update {
            it.copy(
                step = if (backToOtp) LoginStep.Otp else LoginStep.Credentials,
                errorMessage = null,
                captchaImage = null,
                captchaIck = "",
                captchaLoading = false,
            )
        }
    }

    fun completeBrowserLogin(callbackUrl: String) {
        val cleaned = callbackUrl.trim()
        if (cleaned.isBlank()) {
            uiState.update {
                it.copy(errorMessage = "Paste the full redirect URL from the address bar first.")
            }
            return
        }
        // Browser login is query-only: the pasted URL carries the browser-trusted
        // device id (d=) and nothing else usable. Adopt that id, then retry
        // email+password on it so OTP is bypassed and captcha (if any) is solved
        // in the captcha step. Never expect a session from the pasted URL.
        val email = uiState.value.email.trim()
        val password = uiState.value.password
        val trustedDeviceId = extractDeviceId(cleaned)

        viewModelScope.launch {
            uiState.update { it.copy(isLoading = true, errorMessage = null) }
            if (trustedDeviceId.isBlank()) {
                uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "That URL has no device id (d=…). Copy the full address bar URL.",
                    )
                }
                return@launch
            }
            credentialsStore.restoreDeviceId(trustedDeviceId)
            if (email.isBlank() || password.isBlank()) {
                uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "Enter your email and password first, then paste the browser URL.",
                    )
                }
                return@launch
            }
            try {
                when (val result = miAuth.login(email = email, password = password, deviceId = trustedDeviceId)) {
                    is LoginResult.Success -> persistAndSucceed(result.credentials)
                    is LoginResult.OtpRequired -> {
                        // OTP send rate-limited on the trusted id: park the
                        // challenge and stay on browser — only OTP rate limit
                        // justifies the browser path.
                        otpChallenge = result
                        browserBackGoesToOtp = false
                        val url = browserLoginUrl()
                        uiState.update {
                            it.copy(
                                isLoading = false,
                                step = LoginStep.BrowserFallback,
                                otpMaskedTarget = result.maskedTarget,
                                browserLoginUrl = url,
                                errorMessage = result.notificationUrl.ifBlank {
                                    L10n.text(L10n.loginBrowserRequired)
                                },
                            )
                        }
                    }
                    is LoginResult.CaptchaRequired -> {
                        // Captcha on the trusted id: solve it there with the typed
                        // code — never bounce back to browser, which cannot help.
                        otpChallenge = null
                        enterCaptchaChallenge(result, errorMessage = null)
                    }
                }
                return@launch
            } catch (e: Exception) {
                uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message
                            ?: "Could not finish browser login from that URL. Paste the full sts-hlth URL.",
                    )
                }
            }
        }
    }

    fun goToBrowserFallback() {
        // User left OTP intentionally (“Having trouble?”) — Back should restore OTP.
        browserBackGoesToOtp = otpChallenge != null
        viewModelScope.launch {
            val url = browserLoginUrl()
            uiState.update {
                it.copy(step = LoginStep.BrowserFallback, errorMessage = null, browserLoginUrl = url)
            }
        }
    }
    /** Resolves the per-install browser URL for the UI layer (blank until loaded). */
    fun openBrowserLogin(onUrl: (String) -> Unit) {
        viewModelScope.launch {
            onUrl(browserLoginUrl())
        }
    }

    /**
     * Browser login URL bound to this install's stable device identity, so the trust
     * granted in the browser lands on the device id the app refreshes with.
     */
    suspend fun browserLoginUrl(): String {
        val deviceId = credentialsStore.ensureDeviceId()
        return miAuth.buildLoginUrl(deviceId = deviceId)
    }

    /**
     * Back from browser login:
     * - OTP if the user opened browser from the OTP step
     * - Credentials if OTP was skipped (e.g. email send rate-limited)
     */
    fun goBackFromBrowser() {
        if (browserBackGoesToOtp && otpChallenge != null) {
            uiState.update {
                it.copy(step = LoginStep.Otp, errorMessage = null)
            }
            return
        }
        browserBackGoesToOtp = false
        otpChallenge = null
        uiState.update {
            it.copy(
                step = LoginStep.Credentials,
                errorMessage = null,
                otpMaskedTarget = "",
                browserLoginUrl = "",
            )
        }
    }

    fun goBackToCredentials() {
        otpChallenge = null
        clearCaptchaChallenge()
        browserBackGoesToOtp = false
        uiState.update {
            it.copy(
                step = LoginStep.Credentials,
                errorMessage = null,
                otpMaskedTarget = "",
                browserLoginUrl = "",
                captchaImage = null,
                captchaIck = "",
                captchaLoading = false,
            )
        }
    }

    fun consumeLoginSuccess() {
        uiState.update { it.copy(loginSucceeded = false) }
    }

    private suspend fun persistAndSucceed(credentials: MiCredentials) {
        // Trust now lives on the browser-adopted id: persist what login returned
        // instead of normalizing back to a previous install id.
        val effective = credentials
        if (effective.passToken.isBlank()) {
            uiState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = "Login did not return a passToken, so the app cannot stay " +
                        "signed in across days. Try again or use the other login method.",
                )
            }
            return
        }
        if (effective.deviceId.isBlank()) {
            uiState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = "Login missing device id — try again.",
                )
            }
            return
        }
        otpChallenge = null
        clearCaptchaChallenge()
        sessionManager.activate(effective)
        credentialsStore.saveCredentials(effective)
        // Pick the health cloud shard that actually holds the newest samples.
        try {
            val discovered = regionDiscovery.discover(effective)
            credentialsStore.setDiscoveredRegion(discovered)
            sessionManager.reloadFromStore()
        } catch (_: Exception) {
            // Keep STS provisional region if probing fails entirely.
        }
        uiState.update {
            it.copy(
                isLoading = false,
                loginSucceeded = true,
                errorMessage = null,
                // Drop OTP/browser step so Back cannot reopen them after success.
                step = LoginStep.Credentials,
                browserLoginUrl = "",
            )
        }
    }

    companion object {
        private val OTP_BROWSER_HINTS = listOf(
            "OTP_ACCEPTED_NEEDS_BROWSER",
            "still require",
            "still won't",
            "browser login",
        )

        fun shouldFallbackToBrowser(message: String): Boolean =
            OTP_BROWSER_HINTS.any { message.contains(it, ignoreCase = true) }

        /** Shared routing so Compose, iOS, and tests agree on picture vs browser. */
        fun isPictureCaptchaForStep(type: String): Boolean =
            com.mifitness.miclient.auth.PassportAuthUtils.isPictureCaptchaType(type)

        // Browser-trusted device id from the pasted STS redirect URL (d=/deviceId).
        // Adopted as this install's id so the password retry bypasses OTP.
        fun extractDeviceId(url: String): String {
            val cleaned = url.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: return ""
            // Xiaomi uses d= on STS; some pages also use deviceId=
            val patterns = listOf(
                Regex("[?&]d=([^&]+)"),
                Regex("[?&]deviceId=([^&]+)"),
                Regex("[?&]device_id=([^&]+)"),
            )
            for (regex in patterns) {
                val value = regex.find(cleaned)?.groupValues?.get(1)
                if (!value.isNullOrBlank()) return value
            }
            return ""
        }
    }
}
