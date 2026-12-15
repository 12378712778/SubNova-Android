package com.subnova.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

data class ModelImportResult(
    val importedCount: Int,
    val hasHqTranslator: Boolean,
    val hasHqWhisper: Boolean,
    val summary: String
)

/**
 * v7.3-AllInOne-Pro Model Extractor:
 * - Stores extracted models in `noBackupFilesDir/models` (prevents OS cloud backup of GBs of weights).
 * - Synchronized with per-folder locks so `sense-voice` extraction is never blocked by 1.5B/4B weight copying,
 *   while Activity & ForegroundService never race on `.tmp` files within the same folder.
 * - Lazy extraction: live startup ONLY extracts lightweight live models (`vad`, `sense-voice`, `translator`).
 * - Chunked 500MB `.part00/.part01/...` auto-stitching for >2GB GGUF models (bypasses Android AssetManager 2GB single-file limit!).
 */
object BundledModelExtractor {

    private val folderLocks = ConcurrentHashMap<String, Any>()
    private val PART_REGEX = Regex("""^(.+\.gguf)\.part(\d+)$""", RegexOption.IGNORE_CASE)
    private val LIVE_FOLDERS = listOf("vad", "sense-voice", "translator")
    private val HQ_FOLDERS = listOf("translator-hq", "whisper-turbo", "whisper-large-v3")
    private val STALE_MODEL_SUFFIXES = listOf(".gguf", ".onnx", ".meta", ".complete")
    private const val BUNDLED_MANIFEST_NAME = ".bundled_manifest"

    private fun lockFor(folder: String): Any = folderLocks.computeIfAbsent(folder) { Any() }

    fun modelsRoot(context: Context): File {
        val dir = File(context.noBackupFilesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun subDir(context: Context, name: String): File {
        val dir = File(modelsRoot(context), name)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun existingSubDir(context: Context, name: String): File? =
        File(modelsRoot(context), name).takeIf { it.isDirectory }

    fun hasBundledOrExtractedHqTranslator(context: Context): Boolean {
        val hqDir = existingSubDir(context, "translator-hq")
        if (hqDir?.listFiles().orEmpty().any { it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() > 1024 * 1024 }) {
            return true
        }
        val bundled = runCatching { context.assets.list("models/translator-hq") }.getOrNull().orEmpty()
        return bundled.any { it.lowercase().endsWith(".gguf") || PART_REGEX.matches(it) }
    }

    /** Ultra-fast startup extraction: ONLY extracts Sakura-1.5B GGUF (VAD & SenseVoice load zero-copy via AssetManager!). */
    fun ensureTranslatorExtracted(context: Context, onProgress: (String) -> Unit) {
        extractFolders(context, listOf("translator"), onProgress)
    }

    /** Fast startup extraction: ONLY extracts live-required models (vad + sense-voice + 1.5B). */
    fun ensureLiveExtracted(context: Context, onProgress: (String) -> Unit) {
        extractFolders(context, LIVE_FOLDERS, onProgress)
    }

    /** Lazy on-demand extraction for the bundled 2.82GB 4B HQ model (stitches .part00/.part01/... seamlessly). */
    fun ensureHqExtracted(context: Context, onProgress: (String) -> Unit) {
        extractFolders(context, HQ_FOLDERS, onProgress)
    }

    fun ensureExtracted(context: Context, onProgress: (String) -> Unit) {
        ensureLiveExtracted(context, onProgress)
    }

    private fun extractFolders(context: Context, folders: List<String>, onProgress: (String) -> Unit) {
        val assetManager = context.assets
        val availableFolders = runCatching { assetManager.list("models") }.getOrNull().orEmpty().toSet()

        modelsRoot(context)
        val activeFolders = folders.filter { it in availableFolders }
        if (activeFolders.size > 1 && folders == LIVE_FOLDERS) {
            val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
            val workers = activeFolders.map { folder ->
                Thread {
                    runCatching { extractSingleFolder(context, folder, onProgress) }
                        .onFailure { errors.add(it) }
                }.apply { start() }
            }
            workers.forEach { it.join() }
            errors.firstOrNull()?.let { throw it }
            return
        }
        for (folder in activeFolders) {
            extractSingleFolder(context, folder, onProgress)
        }
    }

    fun ensureFolderExtracted(context: Context, folder: String, onProgress: (String) -> Unit = {}) {
        extractSingleFolder(context, folder, onProgress)
    }

    private fun appVersionStamp(context: Context): String {
        return runCatching {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            "${pi.longVersionCode}:${pi.lastUpdateTime}"
        }.getOrDefault("0:0")
    }

    private fun replaceAtomically(tmpFile: File, outFile: File, errMsg: String) {
        if (tmpFile.renameTo(outFile)) return
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            runCatching { tmpFile.delete() }
            throw IllegalStateException(errMsg)
        }
    }

    private fun writeMarkerAtomically(targetDir: File, markerFile: File, content: String, errMsg: String) {
        val tmpMarker = File(targetDir, "${markerFile.name}.tmp")
        try {
            tmpMarker.writeText(content)
            replaceAtomically(tmpMarker, markerFile, errMsg)
        } catch (t: Throwable) {
            runCatching { tmpMarker.delete() }
            throw t
        }
    }

    private fun copyAssetFast(assetManager: android.content.res.AssetManager, assetPath: String, out: FileOutputStream) {
        val startPos = out.channel.position()
        val usedFast = runCatching {
            val afd = assetManager.openFd(assetPath)
            val fis = try {
                afd.createInputStream()
            } catch (t: Throwable) {
                runCatching { afd.close() }
                throw t
            }
            fis.use { input ->
                val src = input.channel
                val dst = out.channel
                var pos = afd.startOffset
                var rem = afd.length
                while (rem > 0L) {
                    val n = src.transferTo(pos, rem, dst)
                    if (n <= 0L) break
                    pos += n
                    rem -= n
                }
                rem == 0L
            }
        }.getOrDefault(false)
        if (!usedFast) {
            out.channel.truncate(startPos)
            out.channel.position(startPos)
            assetManager.open(assetPath).use { input ->
                input.copyTo(out, bufferSize = 2 * 1024 * 1024)
            }
        }
    }

    private fun cleanupStaleModelFiles(targetDir: File, expectedNames: Set<String>) {
        val manifestFile = File(targetDir, BUNDLED_MANIFEST_NAME)
        val previousBundled = runCatching {
            if (manifestFile.exists()) {
                manifestFile.readLines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && it != ".." && it != "." }
                    .toSet()
            } else {
                emptySet()
            }
        }.getOrDefault(emptySet())

        // Only remove files that were previously extracted from APK assets and are no longer in current assets;
        // never delete user-imported external models added via importFromTreeUri().
        for (oldName in previousBundled) {
            if (oldName in expectedNames) continue
            val lower = oldName.lowercase()
            if (STALE_MODEL_SUFFIXES.any { lower.endsWith(it) }) {
                val target = File(targetDir, oldName)
                if (target.isFile) {
                    runCatching { target.delete() }
                }
            }
        }

        val content = expectedNames.sorted().joinToString("\n")
        val existing = runCatching {
            if (manifestFile.exists()) manifestFile.readText() else null
        }.getOrNull()
        if (existing == content) return

        val tmpManifest = File(targetDir, "$BUNDLED_MANIFEST_NAME.tmp")
        runCatching {
            tmpManifest.writeText(content)
            replaceAtomically(tmpManifest, manifestFile, "模型清单写入失败")
        }.onFailure {
            runCatching { tmpManifest.delete() }
        }
    }

    private fun extractSingleFolder(context: Context, folder: String, onProgress: (String) -> Unit) {
        synchronized(lockFor(folder)) {
            val assetManager = context.assets
            val assetDir = "models/$folder"
            val files = runCatching { assetManager.list(assetDir) }.getOrNull().orEmpty()
            if (files.isEmpty()) return
            val targetDir = subDir(context, folder)

            // Group chunked files (*.gguf.part00, .part01, ...) by their base target filename
            val chunkGroups = mutableMapOf<String, MutableList<Pair<Int, String>>>()
            val regularFiles = mutableListOf<String>()

            for (fn in files) {
                val m = PART_REGEX.matchEntire(fn)
                if (m != null) {
                    val baseName = m.groupValues[1]
                    val partIdx = m.groupValues[2].toIntOrNull() ?: 0
                    chunkGroups.getOrPut(baseName) { mutableListOf() }.add(partIdx to fn)
                } else {
                    regularFiles.add(fn)
                }
            }

            val appStamp = appVersionStamp(context)

            // 1) Extract regular files: prioritize (assetName, expectedTotalBytes) + exact byte-size match
            // so unchanged 1-4GB model weights are NOT re-copied across APK upgrades.
            for (fileName in regularFiles) {
                val outFile = File(targetDir, fileName)
                val metaFile = File(targetDir, "$fileName.meta")
                val assetPath = "$assetDir/$fileName"
                val expectedLen = runCatching { assetManager.openFd(assetPath).use { it.length } }.getOrNull()
                val savedStamp = runCatching { if (metaFile.exists()) metaFile.readText().trim() else null }.getOrNull()
                val hasKnownLen = expectedLen != null && expectedLen > 0L
                val expectedStamp = if (hasKnownLen) {
                    "$fileName:$expectedLen"
                } else {
                    "$appStamp:-1"
                }
                val lengthOk = if (hasKnownLen) {
                    outFile.length() == expectedLen
                } else {
                    outFile.length() > 0L
                }
                val metaOk = if (hasKnownLen) {
                    savedStamp == expectedStamp ||
                        (savedStamp != null && savedStamp.substringAfterLast(':').toLongOrNull() == expectedLen)
                } else {
                    savedStamp == expectedStamp
                }
                if (outFile.exists() && lengthOk && metaOk) {
                    if (hasKnownLen && savedStamp != expectedStamp) {
                        runCatching {
                            writeMarkerAtomically(targetDir, metaFile, expectedStamp, "模型元数据写入失败：$fileName.meta")
                        }
                    }
                    continue
                }
                onProgress("释放模型…")
                val tmpFile = File(targetDir, "$fileName.tmp")
                try {
                    FileOutputStream(tmpFile).use { output ->
                        copyAssetFast(assetManager, assetPath, output)
                    }
                    replaceAtomically(tmpFile, outFile, "模型写入失败：$fileName")
                    writeMarkerAtomically(targetDir, metaFile, expectedStamp, "模型元数据写入失败：$fileName.meta")
                } catch (t: Throwable) {
                    runCatching { tmpFile.delete() }
                    throw t
                }
            }

            // 2) Stitch chunked >2GB models (e.g. Galtransl-v4-4B-2601-Q5_K_S.gguf.part00..05)
            // Prioritize (baseName, partCount, expectedTotalLen) + exact byte-size match across APK upgrades.
            for ((baseName, parts) in chunkGroups) {
                val outFile = File(targetDir, baseName)
                val marker = File(targetDir, "$baseName.complete")
                val sortedParts = parts.sortedBy { it.first }
                var expectedTotalLen = 0L
                var allPartLensKnown = true
                for ((_, partName) in sortedParts) {
                    val partLen = runCatching { assetManager.openFd("$assetDir/$partName").use { it.length } }.getOrNull()
                    if (partLen != null && partLen > 0L) {
                        expectedTotalLen += partLen
                    } else {
                        allPartLensKnown = false
                        break
                    }
                }
                val hasKnownTotal = allPartLensKnown && expectedTotalLen > 0L
                val expectedMarker = if (hasKnownTotal) {
                    "ok:$baseName:${sortedParts.size}:$expectedTotalLen"
                } else {
                    "ok:$appStamp:${sortedParts.size}:-1"
                }
                val savedMarker = runCatching { if (marker.exists()) marker.readText().trim() else null }.getOrNull()
                val lengthOk = if (hasKnownTotal) {
                    outFile.length() == expectedTotalLen
                } else {
                    outFile.length() > 100L * 1024 * 1024
                }
                val markerOk = if (hasKnownTotal) {
                    savedMarker == expectedMarker ||
                        (savedMarker != null &&
                            savedMarker.startsWith("ok:") &&
                            savedMarker.endsWith(":${sortedParts.size}:$expectedTotalLen"))
                } else {
                    savedMarker == expectedMarker
                }
                if (outFile.exists() && lengthOk && markerOk) {
                    if (hasKnownTotal && savedMarker != expectedMarker) {
                        runCatching {
                            writeMarkerAtomically(targetDir, marker, expectedMarker, "模型完成标记写入失败：$baseName.complete")
                        }
                    }
                    continue
                }
                checkDiskSpace(targetDir, requiredBytes = 3_200_000_000L)
                val tmpFile = File(targetDir, "$baseName.tmp")
                if (tmpFile.exists()) tmpFile.delete()
                try {
                    FileOutputStream(tmpFile).use { output ->
                        sortedParts.forEachIndexed { idx, (_, partName) ->
                            onProgress("拼装 4B 模型（${idx + 1}/${sortedParts.size}）…")
                            copyAssetFast(assetManager, "$assetDir/$partName", output)
                        }
                    }
                    replaceAtomically(tmpFile, outFile, "高配模型拼装失败：$baseName")
                    writeMarkerAtomically(targetDir, marker, expectedMarker, "模型完成标记写入失败：$baseName.complete")
                } catch (t: Throwable) {
                    runCatching { tmpFile.delete() }
                    throw t
                }
            }

            // 3) Remove obsolete .gguf/.onnx/.meta/.complete files no longer in the current assets manifest
            val expectedNames = buildSet {
                for (fileName in regularFiles) {
                    add(fileName)
                    add("$fileName.meta")
                }
                for (baseName in chunkGroups.keys) {
                    add(baseName)
                    add("$baseName.complete")
                }
            }
            cleanupStaleModelFiles(targetDir, expectedNames)
        }
    }

    private fun checkDiskSpace(dir: File, requiredBytes: Long) {
        val stat = StatFs(dir.absolutePath)
        val avail = stat.availableBytes
        if (avail < requiredBytes) {
            val needGb = String.format("%.1f", requiredBytes / 1_000_000_000.0)
            val availGb = String.format("%.1f", avail / 1_000_000_000.0)
            throw IllegalStateException("手机可用空间不足（需要约 ${needGb}GB，当前剩余 ${availGb}GB）")
        }
    }

    fun importFromTreeUri(context: Context, treeUri: Uri, defaultSubFolder: String = "translator-hq"): ModelImportResult {
        val docDir = DocumentFile.fromTreeUri(context, treeUri)
            ?: return ModelImportResult(0, false, false, "无法读取所选文件夹")
        val docFiles = docDir.listFiles().filter { it.isFile && it.name != null }
        val lowerNames = docFiles.mapNotNull { it.name?.lowercase() }
        val hasWhisperFiles = lowerNames.any {
            it.endsWith(".onnx") && (it.contains("encoder") || it.contains("decoder"))
        }
        val hasSenseVoiceOnnx = lowerNames.any {
            it.endsWith(".onnx") && !it.contains("encoder") && !it.contains("decoder")
        }
        var importedCount = 0
        var importedGguf = false
        var importedWhisper = false
        for (doc in docFiles) {
            val rawName = doc.name ?: continue
            val name = File(rawName).name
            if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                continue
            }
            val lower = name.lowercase()
            if (!lower.endsWith(".gguf") && !lower.endsWith(".onnx") && !lower.endsWith(".txt")) continue
            val targetFolder = when {
                lower.endsWith(".gguf") -> "translator-hq"
                lower.contains("encoder") || lower.contains("decoder") -> "whisper-turbo"
                lower.contains("tokens") -> {
                    when {
                        hasWhisperFiles -> "whisper-turbo"
                        hasSenseVoiceOnnx -> "sense-voice"
                        else -> defaultSubFolder
                    }
                }
                else -> defaultSubFolder
            }
            synchronized(lockFor(targetFolder)) {
                val dstDir = subDir(context, targetFolder)
                val canonicalDstPrefix = dstDir.canonicalPath + File.separator
                val outFile = File(dstDir, name)
                val tmpFile = File(dstDir, "$name.tmp")
                if (!outFile.canonicalPath.startsWith(canonicalDstPrefix) ||
                    !tmpFile.canonicalPath.startsWith(canonicalDstPrefix)
                ) {
                    return@synchronized
                }
                val docLen = doc.length()
                if (docLen > 0L) {
                    checkDiskSpace(dstDir, requiredBytes = docLen + 64L * 1024 * 1024)
                }
                if (tmpFile.exists()) runCatching { tmpFile.delete() }
                try {
                    context.contentResolver.openInputStream(doc.uri)?.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            input.copyTo(output, bufferSize = 2 * 1024 * 1024)
                        }
                    }
                    if (tmpFile.exists() && tmpFile.length() > 0L) {
                        replaceAtomically(tmpFile, outFile, "外部模型写入失败：$name")
                        importedCount++
                        if (targetFolder == "translator-hq" && lower.endsWith(".gguf")) importedGguf = true
                        if (targetFolder == "whisper-turbo") importedWhisper = true
                    } else {
                        runCatching { tmpFile.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { tmpFile.delete() }
                    throw t
                }
            }
        }
        return ModelImportResult(importedCount, importedGguf, importedWhisper, "已导入 $importedCount 个模型文件")
    }
}
