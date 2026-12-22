package com.vaultkeep.app.state

import com.vaultkeep.core.model.VaultEntry

/** One matcher per filter pass. Never retain an index of usernames or vault contents. */
internal class VaultSearch(query: String) {
    private class Term(val text: String) {
        val fuzzy = text.length >= 2 && text.all(Char::isLetterOrDigit)
        val pinyin = fuzzy && text.any { it in 'a'..'z' }
    }

    private val terms = query.trim().lowercase().split(Regex("\\s+")).map(::Term)

    fun matches(entry: VaultEntry): Boolean = terms.all { term ->
        entry.title.matchesTerm(term) || entry.username.matchesTerm(term) ||
            entry.url.matchesTerm(term) || entry.tags.any { it.matchesTerm(term) } ||
            entry.notes.contains(term.text, ignoreCase = true)
    }

    private fun String.matchesTerm(term: Term): Boolean {
        if (isEmpty()) return false
        if (contains(term.text, ignoreCase = true)) return true
        if (!term.fuzzy) return false
        if (length > term.text.length && containsInOrder(term.text)) return true
        // Avoid allocating transliterations for ASCII-only accounts, URLs, etc.
        if (!term.pinyin || none { it in '\u4e00'..'\u9fff' }) return false
        val initials = StringBuilder(length)
        val full = StringBuilder(length * 3)
        for (index in indices) {
            val char = this[index]
            if (!char.isLetterOrDigit()) continue
            val reading = when (char) {
                '行' -> if (getOrNull(index - 1) in bankPrefixes || getOrNull(index + 1) == '业') "hang" else "xing"
                '重' -> if (getOrNull(index + 1) == '庆' || getOrNull(index + 1) == '慶') "chong" else "zhong"
                '长', '長' -> if (getOrNull(index + 1) in citySuffixes) "chang" else PinyinSyllables.of(char)
                '乐', '樂' -> if (getOrNull(index - 1) == '音') "yue" else PinyinSyllables.of(char)
                else -> PinyinSyllables.of(char)
            }
            if (reading == null) {
                val literal = char.lowercaseChar()
                initials.append(literal)
                full.append(literal)
            } else {
                initials.append(reading.first())
                full.append(reading)
            }
        }
        return initials.contains(term.text) || full.contains(term.text) || initials.containsInOrder(term.text)
    }

    // Bound the total skipped characters to avoid broad, unrelated hits on long URLs.
    private fun CharSequence.containsInOrder(term: String): Boolean {
        if (term.length < 3 && term.all { it.code < 128 }) return false
        var matched = 0
        var start = 0
        for (i in indices) {
            if (matched > 0 && i - start - matched > 3) matched = 0
            if (this[i].lowercaseChar() != term[matched]) continue
            if (matched == 0) start = i
            if (++matched == term.length) return true
        }
        return false
    }

    private companion object {
        val bankPrefixes = setOf<Char?>('银', '銀', '分', '支', '总', '總')
        val citySuffixes = setOf<Char?>('沙', '春', '江', '安', '城', '途', '期')
    }
}
