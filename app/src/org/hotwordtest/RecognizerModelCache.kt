package org.hotwordtest

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import org.json.JSONObject

/** Content signatures from the installed bundle, checked cheaply on subsequent opens. */
internal object RecognizerModelCache {
    private const val assetPrefix = "assets/models/1920/"
    private const val ledgerName = "recognizer-model-content.json"
    private val files = listOf(
        "encoder-1920ms.onnx", "decoder-1920ms.onnx", "joiner-1920ms.onnx", "tokens.txt", "bpe.vocab"
    )

    fun names(hotwords: String): List<String> = if (hotwords.isEmpty()) files.dropLast(1) else files

    data class FileIdentity(val size: Long, val modified: String, val created: String, val key: String) {
        fun json(): JSONObject = JSONObject().put("size", size).put("modified", modified)
            .put("created", created).put("file_key", key)

        fun matches(json: JSONObject?): Boolean = json != null && size == json.optLong("size", -1) &&
            modified == json.optString("modified") && created == json.optString("created") &&
            key == json.optString("file_key")
    }

    fun identity(file: File): FileIdentity {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isRegularFile && attrs.size() > 0) { "连续正文识别模型不可用" }
        return FileIdentity(attrs.size(), attrs.lastModifiedTime().toString(), attrs.creationTime().toString(),
            attrs.fileKey()?.toString().orEmpty())
    }

    private data class Fingerprints(val bytes: Long, val crc: Long, val sha: String)

    private fun fingerprint(input: InputStream, output: OutputStream? = null): Fingerprints {
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            digest.update(buffer, 0, read)
            crc.update(buffer, 0, read)
            output?.write(buffer, 0, read)
            bytes += read
        }
        return Fingerprints(bytes, crc.value, FileBatchResume.fingerprint(digest))
    }

    fun prepare(directory: File, bundle: File) {
        check(directory.isDirectory || directory.mkdirs()) { "无法创建识别模型目录" }
        val ledger = File(directory, ledgerName)
        val existing = if (ledger.isFile) runCatching { ledger.readText(Charsets.UTF_8) }.getOrNull() else null
        val old = existing?.let { runCatching { JSONObject(it).getJSONObject("files") }.getOrNull() }
        val updated = JSONObject()
        ZipFile(bundle).use { apk ->
            for (name in files) {
                val bundled = checkNotNull(apk.getEntry(assetPrefix + name)) { "安装包缺少识别模型：$name" }
                check(!bundled.isDirectory && bundled.size > 0 && bundled.crc >= 0) { "安装包识别模型无效：$name" }
                val model = File(directory, name)
                val metadata = old?.optJSONObject(name)
                val current = runCatching { identity(model) }.getOrNull()
                val previousSha = metadata?.optString("sha256")?.takeIf(::validSha)
                if (metadata != null && previousSha != null && current?.size == bundled.size && metadata.optLong("asset_crc") == bundled.crc &&
                    current.matches(metadata.optJSONObject("file"))) {
                    updated.put(name, metadata)
                    continue
                }
                val local = if (current?.size == bundled.size) model.inputStream().use { fingerprint(it) } else null
                val installed = if (local?.bytes == bundled.size && local.crc == bundled.crc) local else {
                    val pending = File.createTempFile(name, ".pending", directory)
                    try {
                        val staged = apk.getInputStream(bundled).use { input ->
                            pending.outputStream().use { output -> fingerprint(input, output).also { output.fd.sync() } }
                        }
                        check(staged.bytes == bundled.size && staged.crc == bundled.crc) { "识别模型安装校验失败：$name" }
                        Files.move(pending.toPath(), model.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        staged
                    } finally {
                        pending.delete()
                    }
                }
                updated.put(name, JSONObject().put("asset_crc", bundled.crc).put("sha256", installed.sha)
                    .put("file", identity(model).json()))
            }
        }
        val content = JSONObject().put("schema", 1).put("files", updated).toString()
        if (content != existing) FileBatchResume.writeResult(ledger, content)
    }

    /** Returns null for standalone desktop models that have no app installation ledger. */
    fun installedSignatures(directory: File, identities: Map<String, FileIdentity>): Map<String, String>? {
        val ledger = File(directory, ledgerName)
        if (!ledger.exists()) return null
        val document = JSONObject(ledger.readText(Charsets.UTF_8))
        check(document.getInt("schema") == 1) { "识别模型内容清单无效" }
        val entries = document.getJSONObject("files")
        return identities.mapValues { (name, identity) ->
            val metadata = entries.getJSONObject(name)
            val sha = metadata.getString("sha256")
            check(validSha(sha) && identity.matches(metadata.optJSONObject("file"))) { "识别模型内容清单已失效" }
            sha
        }
    }

    private fun validSha(value: String): Boolean = value.length == 64 && value.all { it in "0123456789abcdef" }
}
