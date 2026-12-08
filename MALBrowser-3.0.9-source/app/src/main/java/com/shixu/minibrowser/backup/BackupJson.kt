package com.shixu.minibrowser.backup

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.File
import java.io.FilterReader
import java.io.Reader

/** Keeps the parser's working set independent of the number of records in a snapshot. */
internal class BackupJson(private val file: File) {
    fun visit(field: (String, JsonReader) -> Unit) {
        JsonReader(TokenLimitedReader(file.bufferedReader(Charsets.UTF_8))).use { json ->
            json.beginObject()
            while (json.hasNext()) field(json.nextName(), json)
            json.endObject()
            check(json.peek() == JsonToken.END_DOCUMENT) { "备份文件末尾包含额外内容" }
        }
    }

    companion object {
        fun forEachItem(json: JsonReader, action: () -> Unit) {
            if (json.peek() != JsonToken.BEGIN_ARRAY) {
                json.skipValue()
                return
            }
            json.beginArray()
            while (json.hasNext()) action()
            json.endArray()
        }

        fun readRecord(json: JsonReader, fields: Set<String>): JSONObject? {
            if (json.peek() != JsonToken.BEGIN_OBJECT) {
                json.skipValue()
                return null
            }
            val record = JSONObject()
            json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName()
                if (name !in fields) {
                    json.skipValue()
                    continue
                }
                when (json.peek()) {
                    JsonToken.STRING, JsonToken.NUMBER -> record.put(name, json.nextString())
                    JsonToken.BOOLEAN -> record.put(name, json.nextBoolean())
                    else -> json.skipValue()
                }
            }
            json.endObject()
            return record
        }
    }

    private class TokenLimitedReader(delegate: Reader) : FilterReader(delegate) {
        private var quoted = false
        private var escaped = false
        private var length = 0
        private var depth = 0

        override fun read(): Int = super.read().also { if (it >= 0) inspect(it.toChar()) }

        override fun read(buffer: CharArray, offset: Int, count: Int): Int =
            super.read(buffer, offset, count).also { size ->
                for (index in offset until offset + size) inspect(buffer[index])
            }

        private fun inspect(char: Char) {
            if (quoted) {
                check(++length <= 8 * 1024 * 1024) { "备份中的单个文本字段过大" }
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> quoted = false
                }
            } else when (char) {
                '"' -> { quoted = true; length = 0 }
                '{', '[' -> {
                    length = 0
                    check(++depth <= 128) { "备份 JSON 嵌套过深" }
                }
                '}', ']' -> { depth--; length = 0 }
                ',', ':', ' ', '\t', '\r', '\n' -> length = 0
                else -> check(++length <= 4096) { "备份中的 JSON 值过长" }
            }
        }
    }
}
