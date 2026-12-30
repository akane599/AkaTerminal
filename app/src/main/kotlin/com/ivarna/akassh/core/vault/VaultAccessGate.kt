package com.ivarna.akassh.core.vault

/**
 * Single policy seam answering whether interactive or automatic actions may access the unlocked
 * vault (vault is unlocked, not covered by the lock screen, and auto-lock grace has not expired).
 */
fun interface VaultAccessGate {
    fun isVaultAccessible(): Boolean
}
