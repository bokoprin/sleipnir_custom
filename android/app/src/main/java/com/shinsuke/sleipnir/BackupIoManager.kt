package com.shinsuke.sleipnir

import android.app.Activity
import android.net.Uri
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Handles background JSON backup export/import and Netscape HTML bookmark import
 * (with strict UTF-8 decoding and Shift_JIS fallback for PC Sleipnir exports).
 */
object BackupIoManager {
    private const val MAX_FILE_BYTES = 10 * 1024 * 1024

    private sealed class ReadResult {
        data class Ok(val bytes: ByteArray) : ReadResult()
        object TooLarge : ReadResult()
        object Empty : ReadResult()
    }

    private fun readBoundedBytes(activity: Activity, uri: Uri): ReadResult {
        val stream = activity.contentResolver.openInputStream(uri) ?: return ReadResult.Empty
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_FILE_BYTES) {
                    return@use ReadResult.TooLarge
                }
                out.write(buf, 0, n)
            }
            if (out.size() == 0) ReadResult.Empty else ReadResult.Ok(out.toByteArray())
        }
    }

    private fun decodeHtmlBytes(bytes: ByteArray): String {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            try {
                Charset.forName("Shift_JIS")
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
    }

    private inline fun Activity.runIfAlive(crossinline block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    fun exportBackup(activity: Activity, uri: Uri) {
        RustBridge.ioExecutor.execute {
            try {
                val out = RustBridge.dispatch("export_backup")
                val json = out.data?.optString("backup_json", "").orEmpty()
                if (json.isEmpty()) {
                    activity.runIfAlive {
                        Toast.makeText(activity, "バックアップ生成に失敗しました", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                val stream = activity.contentResolver.openOutputStream(uri)
                if (stream == null) {
                    activity.runIfAlive {
                        Toast.makeText(activity, "出力先を開けませんでした", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                stream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                activity.runIfAlive {
                    Toast.makeText(activity, "バックアップを書き出しました", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                activity.runIfAlive {
                    Toast.makeText(activity, "書き出しエラー: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun importBackup(
        activity: Activity,
        uri: Uri,
        replaceMode: Boolean,
        onApplied: (DispatchOutcome, Boolean) -> Unit,
    ) {
        RustBridge.ioExecutor.execute {
            try {
                val bytes = when (val r = readBoundedBytes(activity, uri)) {
                    is ReadResult.TooLarge -> {
                        activity.runIfAlive {
                            Toast.makeText(activity, "ファイルが大きすぎます (上限10MB)", Toast.LENGTH_LONG).show()
                        }
                        return@execute
                    }
                    is ReadResult.Empty -> return@execute
                    is ReadResult.Ok -> r.bytes
                }
                val json = String(bytes, Charsets.UTF_8)
                if (json.isBlank()) return@execute
                val out = RustBridge.dispatch(
                    "import_backup",
                    mapOf("json" to json, "replace" to replaceMode),
                )
                activity.runIfAlive {
                    if (out.ok) {
                        onApplied(out, replaceMode)
                        val b = out.data?.optInt("bookmarks_imported", 0) ?: 0
                        val t = out.data?.optInt("tabs_imported", 0) ?: 0
                        Toast.makeText(activity, "復元完了: ブックマーク $b 件 / タブ $t 件", Toast.LENGTH_LONG).show()
                    } else if (!out.error.isNullOrBlank()) {
                        Toast.makeText(activity, out.error, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                activity.runIfAlive {
                    Toast.makeText(activity, "読み込みエラー: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun importBookmarksHtml(
        activity: Activity,
        uri: Uri,
        onApplied: (DispatchOutcome) -> Unit,
    ) {
        RustBridge.ioExecutor.execute {
            try {
                val bytes = when (val r = readBoundedBytes(activity, uri)) {
                    is ReadResult.TooLarge -> {
                        activity.runIfAlive {
                            Toast.makeText(activity, "ファイルが大きすぎます (上限10MB)", Toast.LENGTH_LONG).show()
                        }
                        return@execute
                    }
                    is ReadResult.Empty -> return@execute
                    is ReadResult.Ok -> r.bytes
                }
                val html = decodeHtmlBytes(bytes)
                if (html.isBlank()) return@execute
                val out = RustBridge.dispatch("import_bookmarks_html", mapOf("html" to html))
                activity.runIfAlive {
                    if (out.ok) {
                        onApplied(out)
                        val b = out.data?.optInt("bookmarks_imported", 0) ?: 0
                        val f = out.data?.optInt("folders_created", 0) ?: 0
                        val dup = out.data?.optInt("skipped_duplicates", 0) ?: 0
                        Toast.makeText(
                            activity,
                            "HTML取込完了: ブックマーク $b 件 / フォルダ $f 件（重複 $dup 件スキップ）",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else if (!out.error.isNullOrBlank()) {
                        Toast.makeText(activity, out.error, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                activity.runIfAlive {
                    Toast.makeText(activity, "HTML読み込みエラー: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
