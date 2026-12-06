package com.friday.node.ml

import android.content.res.AssetManager
import org.json.JSONObject
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

/**
 * Pure-Kotlin RoBERTa byte-level BPE tokenizer matching HuggingFace RobertaTokenizer
 * token-for-token using bundled vocab.json and merges.txt.
 */
class RobertaTokenizer(
    private val vocab: Map<String, Int>,
    private val bpeRanks: Map<Pair<String, String>, Int>,
    val maxLength: Int = DEFAULT_MAX_LENGTH
) {
    init {
        require(maxLength >= 2) { "maxLength must be >= 2 for BOS/EOS framing (got $maxLength)" }
    }

    private val bosId = vocab["<s>"] ?: 0
    private val padId = vocab["<pad>"] ?: 1
    private val eosId = vocab["</s>"] ?: 2
    private val unkId = vocab["<unk>"] ?: 3

    private val byteEncoder: Array<String> = buildByteEncoder()
    private val bpeCache = object : LinkedHashMap<String, List<String>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
            size > MAX_BPE_CACHE_ENTRIES
    }

    data class Encoded(val inputIds: LongArray, val attentionMask: LongArray, val unpaddedIds: IntArray)

    fun clearCache() {
        synchronized(bpeCache) { bpeCache.clear() }
    }

    fun encode(text: String): Encoded {
        val tokens = ArrayList<Int>()
        val matcher = SPLIT_PATTERN.matcher(text)
        while (matcher.find()) {
            val rawBytes = matcher.group().toByteArray(StandardCharsets.UTF_8)
            val encoded = buildString(rawBytes.size) {
                for (b in rawBytes) append(byteEncoder[b.toInt() and 0xFF])
            }
            for (piece in bpe(encoded)) {
                tokens.add(vocab[piece] ?: unkId)
            }
        }

        val maxBody = (maxLength - 2).coerceAtLeast(0)
        val trimmed = if (tokens.size > maxBody) tokens.subList(0, maxBody) else tokens
        val unpadded = IntArray(trimmed.size + 2)
        unpadded[0] = bosId
        for (i in trimmed.indices) unpadded[i + 1] = trimmed[i]
        unpadded[trimmed.size + 1] = eosId

        val inputIds = LongArray(maxLength) { padId.toLong() }
        val attentionMask = LongArray(maxLength) { 0L }
        for (i in unpadded.indices) {
            inputIds[i] = unpadded[i].toLong()
            attentionMask[i] = 1L
        }
        return Encoded(inputIds, attentionMask, unpadded)
    }

    private fun bpe(token: String): List<String> {
        synchronized(bpeCache) {
            bpeCache[token]?.let { return it }
        }
        if (token.length <= 1) return listOf(token)

        var word = List(token.length) { token[it].toString() }
        while (word.size > 1) {
            var bestPair: Pair<String, String>? = null
            var bestRank = Int.MAX_VALUE
            for (i in 0 until word.size - 1) {
                val p = word[i] to word[i + 1]
                val rank = bpeRanks[p]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestPair = p
                }
            }
            val pair = bestPair ?: break
            val next = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == pair.first && word[i + 1] == pair.second) {
                    next.add(pair.first + pair.second)
                    i += 2
                } else {
                    next.add(word[i])
                    i += 1
                }
            }
            word = next
        }
        synchronized(bpeCache) {
            bpeCache[token] = word
        }
        return word
    }

    companion object {
        const val DEFAULT_MAX_LENGTH = 128
        private const val MAX_BPE_CACHE_ENTRIES = 8192

        // Match Python re's Unicode whitespace (\s including \u00A0 NBSP) alongside \p{L}/\p{N}.
        private val SPLIT_PATTERN: Pattern = Pattern.compile(
            "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\p{Z}\\s\\p{L}\\p{N}]+|[\\p{Z}\\s]+(?![^\\p{Z}\\s])|[\\p{Z}\\s]+"
        )

        fun fromAssets(assets: AssetManager, basePath: String = "roberta_tokenizer"): RobertaTokenizer {
            val vocabText = assets.open("$basePath/vocab.json").bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return assets.open("$basePath/merges.txt").use { mergesStream ->
                parseVocabAndMerges(vocabText, mergesStream)
            }
        }

        fun fromStreams(vocabStream: InputStream, mergesStream: InputStream): RobertaTokenizer {
            val vocabText = vocabStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return mergesStream.use { mStream -> parseVocabAndMerges(vocabText, mStream) }
        }

        private fun parseVocabAndMerges(vocabText: String, mergesStream: InputStream): RobertaTokenizer {
            val vocabObj = JSONObject(vocabText)
            val vocab = HashMap<String, Int>(vocabObj.length())
            val keys = vocabObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                vocab[k] = vocabObj.getInt(k)
            }

            val ranks = HashMap<Pair<String, String>, Int>()
            mergesStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                var rank = 0
                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#version:")) continue
                    val sp = line.indexOf(' ')
                    if (sp <= 0 || sp >= line.length - 1) continue
                    ranks[line.substring(0, sp) to line.substring(sp + 1)] = rank++
                }
            }
            return RobertaTokenizer(vocab, ranks)
        }

        private fun buildByteEncoder(): Array<String> {
            val bs = ArrayList<Int>(256)
            for (b in '!'.code..'~'.code) bs.add(b)
            for (b in '¡'.code..'¬'.code) bs.add(b)
            for (b in '®'.code..'ÿ'.code) bs.add(b)
            val cs = ArrayList<Int>(bs)
            var n = 0
            for (b in 0..255) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            val table = Array(256) { "" }
            for (i in bs.indices) {
                table[bs[i]] = cs[i].toChar().toString()
            }
            return table
        }
    }
}
