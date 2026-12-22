package com.vaultkeep.app.state

import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry

internal object TotpManager {
    fun isTotpPinned(entry: VaultEntry) = entry.customFields["totp_pinned"] == "true"

    fun filteredTotpEntries(vaultData: VaultData?, query: String = "", onlyFavorites: Boolean = false): List<VaultEntry> {
        val vault = vaultData ?: return emptyList()
        val q = query.trim().lowercase()
        return vault.activeEntries()
            .filter { it.hasTotp }
            .filter { !onlyFavorites || it.isFavorite || isTotpPinned(it) }
            .filter { entry ->
                if (q.isEmpty()) true
                else entry.title.lowercase().contains(q) ||
                    entry.username.lowercase().contains(q) ||
                    entry.url.lowercase().contains(q) ||
                    entry.tags.any { it.lowercase().contains(q) }
            }
            .sortedWith(
                compareByDescending<VaultEntry> { isTotpPinned(it) }
                    .thenByDescending { it.isFavorite }
                    .thenBy { it.title.lowercase() }
            )
    }
}
