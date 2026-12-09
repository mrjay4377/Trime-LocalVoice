/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import androidx.collection.LruCache
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.osfans.trime.core.data.DataManager
import com.osfans.trime.util.get
import com.osfans.trime.util.mapping
import com.osfans.trime.util.pairs
import com.osfans.trime.util.string
import timber.log.Timber
import java.io.File

object ThemeFilesManager {

    private const val SCHEMES = "preset_color_schemes"
    private const val INCLUDE = "__include"
    private const val NAME_KEY = "name"

    /**
     * Theme markers are top-level keys of the root mapping, so they sit in the
     * header of the file. Bounding the scan keeps a 50 MB dictionary yaml out of
     * memory: without it, filtering read every yaml in full, which is what made
     * the theme list stutter while the original Trime opened it instantly.
     */
    private const val MARKER_SCAN_BYTES = 512 * 1024

    /** The theme name is the `name:` scalar in the header, never the whole document. */
    private const val NAME_HEADER_LINES = 256

    private const val MARKER_NONE = 0
    private const val MARKER_SCHEMES = 1
    private const val MARKER_INCLUDE = 2

    /**
     * Lists theme candidates under [dir].
     *
     * Third-party themes are not always named `<id>.trime.yaml` and are often
     * dropped into a subfolder, so filtering by file name and scanning only the
     * top level hides perfectly valid themes. A file counts as a theme when its
     * root mapping declares `preset_color_schemes` — the same requirement the
     * loader uses to refuse a theme — which also excludes schema/dict/default
     * configs. The config id is the path relative to [dir] without `.yaml`, so
     * subfolder themes still resolve through the source loader.
     *
     * The result is cached by a stamp over the directory: opening the picker
     * again must not re-walk and re-parse anything.
     */
    fun listThemes(dir: File): MutableList<ThemeItem> {
        if (!dir.isDirectory) return mutableListOf()
        val yamlFiles = dir.walkTopDown()
            .maxDepth(4)
            .filter { it.isFile && it.name.endsWith(".yaml", ignoreCase = true) }
            .filter { file ->
                file.relativeTo(dir).path
                    .split(File.separatorChar, '/')
                    .none { part -> part == "build" || part.startsWith(".bak-") }
            }
            .toList()
        val stamp = yamlFiles.joinToString(separator = ";", prefix = dir.path) {
            "${it.path}:${it.lastModified()}:${it.length()}"
        }
        synchronized(listCache) { listCache.get(stamp)?.let { return it.toMutableList() } }

        val files = yamlFiles
            .map { file -> file to scanMarkers(file) }
            .filter { (_, kind) -> kind != MARKER_NONE }
            .filter { (file, kind) -> looksLikeTheme(dir, file, kind) }
            .map { (file, _) -> file }
            .sortedByDescending { it.lastModified() }
        val items = files
            .map { file ->
                val configId = configIdOf(dir, file)
                val name = readSourceName(configId, file)
                    ?: readDeployedName(configId)
                    ?: configId.substringAfterLast('/').removeSuffix(".trime")
                ThemeItem(configId, name)
            }.toMutableList()
        synchronized(listCache) { listCache.put(stamp, items) }
        return items
    }

    /**
     * Which theme markers, if any, appear in the header of [file]. Reads at most
     * [MARKER_SCAN_BYTES] once, as a single string, and never parses YAML.
     */
    private fun scanMarkers(file: File): Int = runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(MARKER_SCAN_BYTES)
            var total = 0
            while (total < MARKER_SCAN_BYTES) {
                val n = input.read(buffer, total, MARKER_SCAN_BYTES - total)
                if (n <= 0) break
                total += n
            }
            val text = String(buffer, 0, total, Charsets.UTF_8)
            when {
                text.contains(SCHEMES) -> MARKER_SCHEMES
                text.contains(INCLUDE) -> MARKER_INCLUDE
                else -> MARKER_NONE
            }
        }
    }.getOrDefault(MARKER_NONE)

    /** Whether the header of [file] mentions a color scheme at all. */
    private fun headerMentionsSchemes(file: File): Boolean = scanMarkers(file) == MARKER_SCHEMES

    /**
     * A theme must declare at least one color scheme, otherwise the loader
     * refuses it. Themes that get their schemes through `__include` are expanded
     * once before deciding, so an included scheme is not mistaken for a config.
     *
     * Expansion is what pulls every included keyboard in, so it only runs when
     * the marker is already visible in this file, or when a cheap header scan of
     * the included resource and of the `<id>.custom.yaml` patch also hits.
     * Every schema config carries an `__include`, and expanding all of them was
     * the second half of the stutter.
     */
    private fun looksLikeTheme(dir: File, file: File, kind: Int): Boolean = runCatching {
        val node = ThemeYaml.parser.parseToYamlNode(file.readText())
        val root = node.mapping ?: return false
        if (root.pairs.containsKey(SCHEMES)) return true
        if (kind == MARKER_SCHEMES) return expandedHasSchemes(dir, file)
        includedHasSchemes(dir, file, root)
    }.getOrElse { false }

    /** Expands the file once and reads the scheme off the resulting root. */
    private fun expandedHasSchemes(dir: File, file: File): Boolean {
        val configId = configIdOf(dir, file)
        return ThemeLoader.loadSourceNode(configId, file)?.mapping?.pairs
            ?.containsKey(SCHEMES) == true
    }

    /**
     * Cheap look-ahead for a file whose only marker is an `__include`: scan the
     * included resource and the auto-applied custom patch for a scheme, and
     * expand for real only when one of them has it.
     */
    private fun includedHasSchemes(dir: File, file: File, root: YamlMap): Boolean {
        if (!root.pairs.containsKey(INCLUDE)) return false
        val roots = listOf(dir, DataManager.userDataDir, DataManager.sharedDataDir)
        val target = includeResource(root.pairs[INCLUDE])
        if (target != null) {
            val included = ThemeLoader.findSourceFile(target, roots)
            if (included != null && headerMentionsSchemes(included)) {
                return expandedHasSchemes(dir, file)
            }
        }
        val custom = ThemeLoader.findSourceFile(configIdOf(dir, file) + ".custom", roots)
        if (custom != null && headerMentionsSchemes(custom)) return expandedHasSchemes(dir, file)
        return false
    }

    /**
     * Resource id an `__include` path points at, or null when the path stays in
     * this file: librime resolves a leading `:` and a bare path against the
     * including resource itself.
     */
    private fun includeResource(value: YamlNode?): String? {
        val raw = value?.string ?: return null
        val path = if (raw.endsWith("?")) raw.dropLast(1) else raw
        val separator = path.indexOf(':')
        return if (separator > 0) path.substring(0, separator) else null
    }

    /**
     * Reads the theme name from its source file. The header scalar is read first,
     * so a theme that `__include`s a pack of keyboards is not expanded just to
     * display a name.
     */
    private fun readSourceName(configId: String, file: File): String? {
        val headerName = runCatching {
            file.bufferedReader().useLines { lines ->
                lines.take(NAME_HEADER_LINES).firstOrNull { it.startsWith("$NAME_KEY:") }
            }?.let { ThemeYaml.parser.parseToYamlNode(it)[NAME_KEY]?.string }
        }.getOrNull()
        if (headerName != null) return headerName
        val stamp = "${file.lastModified()}:${file.length()}"
        synchronized(names) {
            names[file.path]?.takeIf { it.first == stamp }?.let { return it.second }
        }
        val name = runCatching { ThemeLoader.loadSourceNode(configId, file)?.get(NAME_KEY)?.string }
            .getOrElse { e ->
                Timber.w("Failed to decode theme file ${file.absolutePath}: ${e.message}")
                null
            }
        synchronized(names) { names.put(file.path, stamp to name) }
        return name
    }

    /** Reads the theme name from the deployed artifact, when it exists. */
    private fun readDeployedName(configId: String): String? {
        val file = File(DataManager.resolveDeployedResourcePath(configId))
        if (!file.isFile) return null
        return runCatching { ThemeYaml.parser.parseToYamlNode(file.readText())[NAME_KEY]?.string }
            .getOrElse { e ->
                Timber.w("Failed to read deployed theme ${file.absolutePath}: ${e.message}")
                null
            }
    }

    private fun configIdOf(dir: File, file: File): String = file.relativeTo(dir).path
        .removeSuffix(".yaml")
        .replace(File.separatorChar, '/')

    /** Names of the expanded source files, invalidated by their content stamp. */
    private val names = LruCache<String, Pair<String, String?>>(128)

    /** Theme lists per directory stamp, so reopening the picker is free. */
    private val listCache = LruCache<String, MutableList<ThemeItem>>(8)
}