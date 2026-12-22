package com.vaultkeep.core.crypto

import com.vaultkeep.core.model.PassphraseOptions
import com.vaultkeep.core.model.PasswordGeneratorOptions
import com.vaultkeep.core.model.PasswordStrength
import com.vaultkeep.core.model.PasswordStrengthLevel
import java.security.SecureRandom
import kotlin.math.log2

/**
 * 基于 SecureRandom 的密码生成器与熵值强度评估器。
 */
object PasswordGenerator {
    private val random = SecureRandom()

    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val UPPER_CLEAR = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    private const val LOWER_CLEAR = "abcdefghijkmnopqrstuvwxyz"
    private const val DIGITS = "0123456789"
    private const val DIGITS_CLEAR = "23456789"
    private const val SYMBOLS = "!@#$%^&*()-_=+[]{};:,.<>?"

    private val WORD_LIST = listOf(
        "amber", "anchor", "apple", "arctic", "arrow", "atlas", "aurora", "autumn",
        "bamboo", "beacon", "berry", "breeze", "bridge", "brook", "canyon", "cedar",
        "cipher", "citadel", "cloud", "cobalt", "comet", "compass", "coral", "cosmos",
        "crystal", "cypress", "dawn", "delta", "desert", "dolphin", "dragon", "echo",
        "ember", "emerald", "falcon", "feather", "fjord", "flame", "forest", "fortress",
        "galaxy", "garden", "glacier", "granite", "harbor", "harvest", "horizon", "indigo",
        "island", "ivory", "jasper", "journey", "jungle", "kestrel", "kindle", "lagoon",
        "lantern", "laurel", "legend", "lotus", "lunar", "magnet", "maple", "marble",
        "meadow", "meteor", "mirror", "monarch", "mountain", "nebula", "nectar", "nexus",
        "nimbus", "oak", "oasis", "obsidian", "ocean", "olive", "onyx", "orbit",
        "orchid", "osprey", "otter", "palace", "panda", "panther", "pebble", "pelican",
        "phoenix", "pillar", "pine", "planet", "prism", "pulse", "quartz", "quest",
        "raven", "reef", "ridge", "river", "robin", "rocket", "ruby", "saffron",
        "sailing", "salmon", "sapphire", "saturn", "scarlet", "shield", "sierra", "signal",
        "silver", "skyline", "solstice", "spark", "sparrow", "spectrum", "sphinx", "spruce",
        "starlight", "stone", "storm", "summit", "sunrise", "swift", "temple", "thistle",
        "thunder", "tiger", "timber", "topaz", "torrent", "trail", "trident", "tundra",
        "twilight", "umber", "unicorn", "valley", "velvet", "venture", "verbena", "vertex",
        "vessel", "violet", "voyager", "walnut", "warden", "whisper", "willow", "winter",
        "zephyr", "zenith"
    )

    fun generatePassword(options: PasswordGeneratorOptions): String {
        val length = options.length.coerceIn(4, 128)
        val pools = mutableListOf<String>()
        if (options.includeUppercase) pools += if (options.excludeAmbiguous) UPPER_CLEAR else UPPER
        if (options.includeLowercase) pools += if (options.excludeAmbiguous) LOWER_CLEAR else LOWER
        if (options.includeDigits) pools += if (options.excludeAmbiguous) DIGITS_CLEAR else DIGITS
        if (options.includeSymbols) pools += SYMBOLS

        val effectivePools = if (pools.isEmpty()) listOf(LOWER_CLEAR, DIGITS_CLEAR) else pools
        val allChars = effectivePools.joinToString("")

        val chars = ArrayList<Char>(length)
        // 确保每个选中的字符集至少出现一次
        for (pool in effectivePools) {
            if (chars.size < length) {
                chars += pool[random.nextInt(pool.length)]
            }
        }
        while (chars.size < length) {
            chars += allChars[random.nextInt(allChars.length)]
        }

        // Fisher-Yates 洗牌
        for (i in chars.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return chars.joinToString("")
    }

    fun generatePassphrase(options: PassphraseOptions): String {
        val count = options.wordCount.coerceIn(3, 10)
        val words = (0 until count).map {
            val raw = WORD_LIST[random.nextInt(WORD_LIST.size)]
            if (options.capitalize) raw.replaceFirstChar { it.uppercase() } else raw
        }.toMutableList()
        if (options.includeNumber) {
            val idx = random.nextInt(words.size)
            words[idx] = "${words[idx]}${random.nextInt(10, 999)}"
        }
        return words.joinToString(options.separator)
    }

    fun generatePin(length: Int = 6): String {
        val safeLen = length.coerceIn(4, 16)
        return (0 until safeLen).map { DIGITS[random.nextInt(DIGITS.length)] }.joinToString("")
    }

    fun evaluateStrength(password: String): PasswordStrength {
        if (password.isEmpty()) {
            return PasswordStrength(0.0, PasswordStrengthLevel.VERY_WEAK, listOf("密码为空"))
        }

        var poolSize = 0
        val hasLower = password.any { it.isLowerCase() }
        val hasUpper = password.any { it.isUpperCase() }
        val hasDigit = password.any { it.isDigit() }
        val hasSymbol = password.any { !it.isLetterOrDigit() }

        if (hasLower) poolSize += 26
        if (hasUpper) poolSize += 26
        if (hasDigit) poolSize += 10
        if (hasSymbol) poolSize += 32
        if (poolSize == 0) poolSize = 26

        val uniqueRatio = password.toSet().size.toDouble() / password.length.toDouble()
        var entropy = password.length * log2(poolSize.toDouble())
        if (uniqueRatio < 0.5) {
            entropy *= 0.7
        }

        val hints = mutableListOf<String>()
        if (password.length < 12) hints += "建议长度至少 12 位"
        if (!hasUpper || !hasLower) hints += "建议混合大小写字母"
        if (!hasDigit) hints += "建议包含数字"
        if (!hasSymbol && password.length < 16) hints += "建议加入特殊符号或增加长度"

        val commonWeak = setOf(
            "123456", "12345678", "123456789", "password", "qwerty",
            "abc123", "111111", "000000", "admin123", "iloveyou"
        )
        if (password.lowercase() in commonWeak) {
            entropy = minOf(entropy, 18.0)
            hints.add(0, "命中常见弱口令黑名单")
        }

        val level = when {
            entropy < 28 -> PasswordStrengthLevel.VERY_WEAK
            entropy < 45 -> PasswordStrengthLevel.WEAK
            entropy < 65 -> PasswordStrengthLevel.FAIR
            entropy < 85 -> PasswordStrengthLevel.STRONG
            else -> PasswordStrengthLevel.VERY_STRONG
        }

        return PasswordStrength(
            entropyBits = (entropy * 10).toInt() / 10.0,
            level = level,
            hints = hints
        )
    }
}
