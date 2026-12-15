package com.subnova.app.ai

import android.util.LruCache

/**
 * Thread-safe sub-millisecond (<0.05ms) normalized translation LRU cache.
 * - Zero-regex single-pass normalizer strips punctuation/symbols/trailing elongations
 *   while preserving question polarity ('?' vs statement).
 * - 64-bit FNV-1a glossary fingerprint; uses "0" when no glossary term matches so unrelated
 *   glossary edits never invalidate cached everyday lines.
 */
class NormalizedTranslationCache(maxEntries: Int = 512) {

    private val lru = LruCache<String, String>(maxEntries)
    @Volatile
    private var cachedGlossary: Pair<String, String>? = null

    fun get(
        transcript: String,
        lang: String,
        backendKey: String,
        isHq: Boolean,
        hasGlossaryMatch: Boolean,
        rawGlossary: String,
        hasContext: Boolean
    ): String? {
        val key = buildKey(transcript, lang, backendKey, isHq, hasGlossaryMatch, rawGlossary, hasContext) ?: return null
        return synchronized(lru) { lru.get(key) }
    }

    fun put(
        transcript: String,
        translated: String,
        lang: String,
        backendKey: String,
        isHq: Boolean,
        hasGlossaryMatch: Boolean,
        rawGlossary: String,
        hasContext: Boolean
    ) {
        if (translated.isBlank()) return
        val key = buildKey(transcript, lang, backendKey, isHq, hasGlossaryMatch, rawGlossary, hasContext) ?: return
        synchronized(lru) { lru.put(key, translated) }
    }

    fun clear() {
        synchronized(lru) { lru.evictAll() }
    }

    private fun buildKey(
        transcript: String,
        lang: String,
        backendKey: String,
        isHq: Boolean,
        hasGlossaryMatch: Boolean,
        rawGlossary: String,
        hasContext: Boolean
    ): String? {
        val norm = normalize(transcript)
        if (norm.length < 2) return null
        val maxLen = if (!hasContext) 24 else 18
        if (norm.length > maxLen) return null
        if (hasAmbiguousPronoun(norm)) return null
        val glFp = if (hasGlossaryMatch) glossaryFingerprint(rawGlossary) else "0"
        return "$backendKey:$lang:${if (isHq) 'h' else 'f'}:$glFp:$norm"
    }

    private fun glossaryFingerprint(raw: String): String {
        if (raw.isBlank()) return "0"
        val prev = cachedGlossary
        if (prev != null && prev.first == raw) return prev.second
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (i in 0 until raw.length) {
            h = h xor raw[i].code.toLong()
            h *= 1099511628211L
        }
        val fp = java.lang.Long.toUnsignedString(h, 36)
        cachedGlossary = raw to fp
        return fp
    }

    companion object {
        private val AMBIGUOUS_PRONOUN_REGEX = Regex(
            "(それ|あれ|これ|そっち|あっち|こいつ|そいつ|あいつ|彼|彼女|私|わたし|ワタシ|俺|おれ|オレ|僕|ぼく|ボク|君|きみ|キミ|あなた|貴方|あんた|お前|おまえ)"
        )

        private fun hasAmbiguousPronoun(s: String): Boolean {
            return AMBIGUOUS_PRONOUN_REGEX.containsMatchIn(s)
        }

        fun normalize(raw: String): String {
            val n = raw.length
            if (n == 0) return ""
            var isQuestion = false
            val sb = StringBuilder(n)
            for (i in 0 until n) {
                val c = raw[i]
                if (c == '?' || c == '？') {
                    isQuestion = true
                    continue
                }
                if (isIgnorablePunctOrSpace(c)) continue
                sb.append(c)
            }
            // Strip trailing phonetic elongations only (preserve internal ー in オッケー)
            var end = sb.length
            while (end > 2) {
                val c = sb[end - 1]
                if (c == 'ー' || c == 'っ' || c == 'ッ' || c == 'ぁ' || c == 'ぃ' || c == 'ぅ' || c == 'ぇ' || c == 'ぉ') {
                    end--
                } else {
                    break
                }
            }
            if (end < sb.length) sb.setLength(end)
            if (isQuestion && sb.isNotEmpty()) sb.append('?')
            return sb.toString()
        }

        private fun isIgnorablePunctOrSpace(c: Char): Boolean = when (c) {
            ' ', '\t', '\n', '\r', '\u3000',
            '。', '、', '！', '!', '…', '・', ',', '.', '~', '—', '―', '〜', '～',
            '♪', '♡', '♥', '「', '」', '『', '』', '(', ')', '（', '）', '"', '\'' -> true
            else -> false
        }
    }
}
