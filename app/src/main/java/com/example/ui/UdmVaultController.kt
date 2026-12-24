package com.example.ui

import com.example.data.preferences.UdmSettings
import com.example.security.VaultCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Encapsulates hidden-transfers vault visibility, exponential PIN lockout backoff,
 * legacy plaintext-to-hash migration, and PIN updates.
 */
internal class UdmVaultController(
    private val settingsProvider: () -> UdmSettings,
    private val updateSettings: ((UdmSettings) -> UdmSettings) -> Unit,
    private val showToast: (String) -> Unit
) {
    private val _showHiddenTransfers = MutableStateFlow(false)
    val showHiddenTransfers: StateFlow<Boolean> = _showHiddenTransfers.asStateFlow()

    private val _vaultFailedAttempts = MutableStateFlow(0)
    val vaultFailedAttempts: StateFlow<Int> = _vaultFailedAttempts.asStateFlow()

    @Volatile
    private var vaultLockedUntilMs: Long = 0L

    fun setShowHiddenTransfers(show: Boolean) {
        _showHiddenTransfers.value = show
    }

    fun getLockoutRemainingMs(): Long {
        val remaining = vaultLockedUntilMs - System.currentTimeMillis()
        return if (remaining > 0L) remaining else 0L
    }

    fun isVaultLocked(): Boolean = settingsProvider().vaultPin.isNotBlank()

    fun verifyPin(pin: String): Boolean {
        if (getLockoutRemainingMs() > 0L) return false
        val stored = settingsProvider().vaultPin
        if (stored.isBlank()) return true
        val matched = VaultCrypto.verifyPin(pin, stored)
        if (matched) {
            _vaultFailedAttempts.value = 0
            vaultLockedUntilMs = 0L
            if (!VaultCrypto.isPinHash(stored)) {
                updateSettings { it.copy(vaultPin = VaultCrypto.hashPin(pin.trim())) }
            }
        } else {
            val fails = _vaultFailedAttempts.value + 1
            _vaultFailedAttempts.value = fails
            if (fails >= 5) {
                val backoffSec = (30L * (1L shl (fails - 5).coerceAtMost(4))).coerceAtMost(300L)
                vaultLockedUntilMs = System.currentTimeMillis() + backoffSec * 1000L
            }
        }
        return matched
    }

    fun updatePin(newPin: String, currentPin: String = ""): Boolean {
        val stored = settingsProvider().vaultPin
        if (stored.isNotBlank()) {
            val remainingMs = getLockoutRemainingMs()
            if (remainingMs > 0L) {
                val secs = (remainingMs / 1000L).coerceAtLeast(1L)
                showToast("Too many attempts. Try again in ${secs}s")
                return false
            }
            if (!verifyPin(currentPin)) {
                showToast("Current Vault PIN is incorrect")
                return false
            }
        }
        val clean = newPin.trim()
        val hashed = if (clean.isEmpty()) "" else VaultCrypto.hashPin(clean)
        updateSettings { it.copy(vaultPin = hashed) }
        if (clean.isEmpty()) {
            _vaultFailedAttempts.value = 0
            vaultLockedUntilMs = 0L
        }
        showToast(if (clean.isEmpty()) "Vault PIN removed" else "Vault PIN updated")
        return true
    }
}
