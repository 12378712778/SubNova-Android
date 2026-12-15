package com.subnova.app.ai

/**
 * v7.6 SenseVoice-Small Japanese ASR post-processor:
 * - Strips leaked <|...|> metadata tokens & CJK stray spaces
 * - Collapses multi-char loops (e.g., ダメダメダメダメ -> ダメダメ) without deleting valid lines;
 *   only drops single-kana endless loops (e.g., あああああ) and preserves 3-char laughs (ははは / ふふふ)
 * - Drops Hangul (Korean) and pure non-Japanese English hallucinations
 * - Unconditionally drops phantom YouTube/outro hallucinations and isolated single-char BGM noise
 */
object JapaneseSenseVoicePostProcessor {
    private val META_TAG_REGEX = Regex("""<\|[^|]+\|>""")
    private val CJK_SPACE_REGEX = Regex(
        """(?<=[\p{IsHiragana}\p{IsKatakana}\p{IsHan}、。！？…])\s+(?=[\p{IsHiragana}\p{IsKatakana}\p{IsHan}、。！？…])"""
    )
    private val SINGLE_KANA_LOOP_REGEX = Regex("""^([\p{IsHiragana}\p{IsKatakana}ー])\1{3,}[、。！？…\s]*$""")
    private val SINGLE_CHAR_LOOP_COLLAPSE_REGEX = Regex("""([\p{IsHiragana}\p{IsKatakana}\p{IsHan}ー])\1{3,}""")
    private val MULTI_LOOP_COLLAPSE_REGEX = Regex("""([\p{IsHiragana}\p{IsKatakana}\p{IsHan}ー]{2,8})\1{2,}""")
    private val COMMA_LOOP_COLLAPSE_REGEX = Regex("""((?:[\p{IsHiragana}\p{IsKatakana}\p{IsHan}ー]{1,6})、)\1{2,}""")
    private val MULTI_PERIOD_REGEX = Regex("。{2,}")
    private val MULTI_COMMA_REGEX = Regex("、{2,}")
    private val LEADING_PUNCT_REGEX = Regex("^[、。・]+")
    private val HAS_JAPANESE_REGEX = Regex("""[\p{IsHiragana}\p{IsKatakana}\p{IsHan}]""")
    private val HANGUL_REGEX = Regex("""[\uAC00-\uD7AF\u1100-\u11FF\u3130-\u318F]""")
    private val ONLY_PUNCT_OR_FILLER = Regex("""^[、。！？・…ーっッぁぃぅぇぉァィゥェォ\s]+$""")

    private val PURE_NOISE_EVENTS = setOf(
        "<|Applause|>", "<|Sneeze|>", "<|Cough|>"
    )

    private val BGM_HALLUCINATIONS = setOf(
        "ご視聴ありがとうございました",
        "ご視聴ありがとうございます",
        "チャンネル登録よろしくお願いします",
        "チャンネル登録お願いします",
        "字幕",
        "Thank you for watching",
        "Thanks for watching",
        "Subtitle by"
    )

    fun clean(rawText: String, eventTag: String = "", durationSec: Float = 1.5f): String? {
        var text = META_TAG_REGEX.replace(rawText, "").trim()
        if (text.isEmpty()) return null

        text = CJK_SPACE_REGEX.replace(text, "")
            .replace(MULTI_PERIOD_REGEX, "…")
            .replace(MULTI_COMMA_REGEX, "、")
            .replace(LEADING_PUNCT_REGEX, "")
            .trim()

        if (text.isEmpty()) return null
        val hangulCount = HANGUL_REGEX.findAll(text).count()
        if (hangulCount >= 2 || hangulCount * 2 >= text.length) return null
        if (hangulCount > 0) {
            text = HANGUL_REGEX.replace(text, "").trim()
            if (text.isEmpty()) return null
        }
        if (text.trimEnd { it in ".!?。！？…・,、" || it.isWhitespace() }.equals("OK", ignoreCase = true)) {
            return "OK"
        }
        if (!HAS_JAPANESE_REGEX.containsMatchIn(text)) return null
        if (ONLY_PUNCT_OR_FILLER.matches(text)) return null
        if (SINGLE_KANA_LOOP_REGEX.matches(text)) return null

        // Collapse 4+ single-char repetitions to 3x (preserves 3-char laughs like ははは / ふふふ)
        // and collapse multi-char & comma-delimited repetitions to 2x
        text = COMMA_LOOP_COLLAPSE_REGEX.replace(text) { m -> m.groupValues[1].repeat(2) }
        text = SINGLE_CHAR_LOOP_COLLAPSE_REGEX.replace(text) { m -> m.groupValues[1].repeat(3) }
        text = MULTI_LOOP_COLLAPSE_REGEX.replace(text) { m -> m.groupValues[1].repeat(2) }

        val bare = text.trimEnd('。', '！', '!', '？', '?', '…', '・')
        if (bare in BGM_HALLUCINATIONS || bare.contains("ご視聴ありがとう") || bare.contains("チャンネル登録")) return null
        if (bare == "お疲れ様でした" && eventTag == "<|BGM|>") return null
        if (eventTag == "<|BGM|>" && bare.length <= 1) return null
        if (eventTag in PURE_NOISE_EVENTS && bare.length <= 4) return null

        return text
    }
}
