package com.vaultkeep.core.importer

import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import java.io.File
import java.net.URI
import java.util.UUID

data class CsvImportSummary(
    val updatedVault: VaultData,
    val detectedFormat: String,
    val addedCount: Int,
    val updatedCount: Int,
    val skippedDuplicateCount: Int,
    val skippedInvalidCount: Int
)

/**
 * Chrome / Edge / Bitwarden / KeePass 标准 CSV 密码导入器：
 * - 完整 RFC 4180 CSV 解析（支持带引号逗号、双引号转义 `""`、多行备注与 UTF-8 BOM）；
 * - 自动识别 Chrome/Edge 导出格式（name,url,username,password,note）、Bitwarden CSV、KeePass CSV；
 * - 智能去重与增量更新：完全相同的条目自动跳过，同域名同账号密码变化时更新并将旧密码记入 History。
 */
object BrowserCsvImporter {

    fun importFile(csvFile: File, currentVault: VaultData): CsvImportSummary {
        require(csvFile.exists()) { "CSV 文件不存在：${csvFile.absolutePath}" }
        val text = csvFile.readText(Charsets.UTF_8)
        return importText(text, currentVault)
    }

    fun importText(csvContent: String, currentVault: VaultData): CsvImportSummary {
        val cleanText = csvContent.removePrefix("\uFEFF")
        val rows = parseCsvRows(cleanText)
        require(rows.isNotEmpty()) { "CSV 文件为空" }

        val headers = rows.first().map { it.trim().lowercase() }
        val dataRows = rows.drop(1)

        val format: String
        val titleIdx: Int
        val urlIdx: Int
        val userIdx: Int
        val passIdx: Int
        val noteIdx: Int
        val totpIdx: Int
        val folderIdx: Int

        when {
            // Bitwarden CSV: folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp
            "login_username" in headers && "login_password" in headers -> {
                format = "Bitwarden CSV"
                titleIdx = headers.indexOf("name")
                urlIdx = headers.indexOf("login_uri")
                userIdx = headers.indexOf("login_username")
                passIdx = headers.indexOf("login_password")
                noteIdx = headers.indexOf("notes")
                totpIdx = headers.indexOf("login_totp")
                folderIdx = headers.indexOf("folder")
            }
            // Chrome / Edge / Brave / Chromium CSV: name,url,username,password,note
            "url" in headers && "username" in headers && "password" in headers -> {
                format = "Chrome / Edge CSV"
                titleIdx = headers.indexOf("name").takeIf { it >= 0 } ?: headers.indexOf("title")
                urlIdx = headers.indexOf("url")
                userIdx = headers.indexOf("username")
                passIdx = headers.indexOf("password")
                noteIdx = headers.indexOf("note").takeIf { it >= 0 } ?: headers.indexOf("notes")
                totpIdx = headers.indexOf("totp").takeIf { it >= 0 } ?: headers.indexOf("otp")
                folderIdx = headers.indexOf("group").takeIf { it >= 0 } ?: headers.indexOf("folder")
            }
            // KeePass CSV: Group,Title,Username,Password,URL,Notes,TOTP,...
            "title" in headers && "password" in headers -> {
                format = "KeePass CSV"
                titleIdx = headers.indexOf("title")
                urlIdx = headers.indexOf("url").takeIf { it >= 0 } ?: headers.indexOf("web site")
                userIdx = headers.indexOf("username").takeIf { it >= 0 } ?: headers.indexOf("account")
                passIdx = headers.indexOf("password")
                noteIdx = headers.indexOf("notes").takeIf { it >= 0 } ?: headers.indexOf("comments")
                totpIdx = headers.indexOf("totp").takeIf { it >= 0 } ?: headers.indexOf("otp")
                folderIdx = headers.indexOf("group")
            }
            else -> throw IllegalArgumentException(
                "无法识别的 CSV 表头：${headers.joinToString(", ")}。请从 Chrome / Edge（密码管理器 → 导出密码）或 Bitwarden / KeePass 导出标准 CSV。"
            )
        }

        val now = System.currentTimeMillis()
        val recycleUuids = currentVault.recycleBinGroupUuids()
        val mutableGroups = currentVault.groups.toMutableList()
        val importDefaultGroupName = "浏览器导入"

        fun resolveGroupUuid(folderName: String?): String {
            val name = folderName?.trim()?.takeIf { it.isNotBlank() } ?: importDefaultGroupName
            val existing = mutableGroups.firstOrNull {
                !it.isRecycleBin && it.uuid !in recycleUuids && it.name.equals(name, ignoreCase = true)
            }
            if (existing != null) return existing.uuid
            val created = VaultGroup(
                uuid = UUID.randomUUID().toString(),
                name = name,
                parentUuid = currentVault.rootGroupUuid,
                lastModifiedEpochMillis = now
            )
            mutableGroups += created
            return created.uuid
        }

        val mutableEntries = currentVault.entries.toMutableList()
        var added = 0
        var updated = 0
        var skippedDup = 0
        var skippedInvalid = 0

        for (row in dataRows) {
            if (row.all { it.isBlank() }) continue

            val rawUrl = row.getOrNull(urlIdx)?.trim().orEmpty()
            val username = row.getOrNull(userIdx)?.trim().orEmpty()
            val password = row.getOrNull(passIdx).orEmpty()
            val note = row.getOrNull(noteIdx)?.trim().orEmpty()
            val rawTotp = row.getOrNull(totpIdx)?.trim().orEmpty()
            val folder = row.getOrNull(folderIdx)?.trim().orEmpty()
            val rawTitle = row.getOrNull(titleIdx)?.trim().orEmpty()

            if (rawTitle.isBlank() && rawUrl.isBlank() && username.isBlank() && password.isBlank()) {
                skippedInvalid++
                continue
            }

            val title = rawTitle.ifBlank { extractHost(rawUrl) ?: "导入账号" }
            val normalizedHost = extractHost(rawUrl)?.removePrefix("www.")

            val normalizedTotp = if (rawTotp.isNotBlank()) {
                TotpEngine.normalizeToUri(rawTotp, fallbackIssuer = title, fallbackAccount = username)
            } else {
                null
            }

            // 查找所有处于活跃目录（排除回收站及其所有子分组）的同站/同标题 + 同账号候选条目
            val matchingIndices = mutableEntries.indices.filter { idx ->
                val e = mutableEntries[idx]
                if (e.groupUuid in recycleUuids) return@filter false
                val eHost = extractHost(e.url)?.removePrefix("www.")
                val siteMatch = if (normalizedHost != null && eHost != null) {
                    eHost.equals(normalizedHost, ignoreCase = true)
                } else {
                    e.title.equals(title, ignoreCase = true)
                }
                siteMatch && e.username.equals(username, ignoreCase = true)
            }

            val exactDuplicate = matchingIndices.any { idx ->
                val e = mutableEntries[idx]
                val samePassword = e.password == password
                val sameTotp = normalizedTotp == null || e.totpUri == normalizedTotp
                val hasNewNote = note.isNotBlank() && note !in e.notes
                samePassword && sameTotp && !hasNewNote
            }

            if (exactDuplicate) {
                skippedDup++
            } else if (matchingIndices.size == 1) {
                // 命中唯一候选：安全更新密码 / 2FA / 新增备注并把旧版留存历史（B12）
                val existingIdx = matchingIndices.single()
                val existing = mutableEntries[existingIdx]
                val newCustom = existing.customFields.toMutableMap()
                if (normalizedTotp != null) newCustom["otp"] = normalizedTotp
                val newNotes = if (note.isNotBlank() && note !in existing.notes) {
                    listOf(existing.notes, note).filter { it.isNotBlank() }.joinToString("\n")
                } else {
                    existing.notes
                }
                val updatedEntry = existing.copy(
                    password = password.ifEmpty { existing.password },
                    url = rawUrl.ifBlank { existing.url },
                    notes = newNotes,
                    customFields = newCustom,
                    lastModifiedEpochMillis = now,
                    history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
                )
                mutableEntries[existingIdx] = updatedEntry
                updated++
            } else {
                // 0 条命中，或命中多条同站同账号候选（歧义场景 B11）：绝不盲目改写第一条，新增独立条目保留全部原账号！
                val groupUuid = resolveGroupUuid(folder)
                val customFields = if (normalizedTotp != null) mapOf("otp" to normalizedTotp) else emptyMap()
                mutableEntries += VaultEntry(
                    uuid = UUID.randomUUID().toString(),
                    groupUuid = groupUuid,
                    title = title,
                    username = username,
                    password = password,
                    url = rawUrl,
                    notes = note,
                    tags = listOf("导入"),
                    customFields = customFields,
                    createdEpochMillis = now,
                    lastModifiedEpochMillis = now,
                    lastAccessedEpochMillis = now
                )
                added++
            }
        }

        val updatedVault = currentVault.copy(
            metadata = currentVault.metadata.copy(lastModifiedEpochMillis = now),
            groups = mutableGroups,
            entries = mutableEntries
        )

        return CsvImportSummary(
            updatedVault = updatedVault,
            detectedFormat = format,
            addedCount = added,
            updatedCount = updated,
            skippedDuplicateCount = skippedDup,
            skippedInvalidCount = skippedInvalid
        )
    }

    /**
     * 完整 RFC 4180 CSV 解析器（支持字段内换行、逗号、双引号转义）。
     */
    internal fun parseCsvRows(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0

        while (i < input.length) {
            val c = input[i]
            if (inQuotes) {
                when (c) {
                    '"' -> {
                        if (i + 1 < input.length && input[i + 1] == '"') {
                            field.append('"')
                            i++
                        } else {
                            inQuotes = false
                        }
                    }
                    else -> field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow += field.toString()
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < input.length && input[i + 1] == '\n') i++
                        currentRow += field.toString()
                        field.setLength(0)
                        rows += currentRow
                        currentRow = mutableListOf()
                    }
                    '\n' -> {
                        currentRow += field.toString()
                        field.setLength(0)
                        rows += currentRow
                        currentRow = mutableListOf()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }

        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow += field.toString()
            rows += currentRow
        }
        return rows
    }

    private fun extractHost(rawUrl: String): String? {
        if (rawUrl.isBlank()) return null
        return try {
            val normalized = if ("://" in rawUrl) rawUrl else "https://$rawUrl"
            URI(normalized).host?.lowercase()
        } catch (_: Exception) {
            null
        }
    }
}
