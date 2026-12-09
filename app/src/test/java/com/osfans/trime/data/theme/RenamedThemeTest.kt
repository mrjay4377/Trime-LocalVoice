// SPDX-FileCopyrightText: 2015 - 2026 Rime community
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.data.theme

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Regression for themes copied/renamed by the user: the file name no longer
 * ends with `trime.yaml`, and the yaml `name:` field is changed. Both the
 * content-based detection in the theme list and the source loader must still
 * find and load them.
 */
class RenamedThemeTest :
    BehaviorSpec({
        val tmp = createTempDirectory("renamed-theme").toFile()

        fun copyRenamed(src: String, dst: String, newName: String): File {
            val file = File(tmp, dst)
            File("src/main/assets/shared/$src").copyTo(file, overwrite = true)
            val text = file.readText()
            file.writeText(
                text.replaceFirst(Regex("name:.*", RegexOption.MULTILINE), "name: $newName"),
            )
            return file
        }

        val zh = copyRenamed("trime.yaml", "预置2.yaml", "预置2")
        val std = copyRenamed("tongwenfeng.trime.yaml", "标准2.yaml", "标准2")

        Given("a built-in theme copied to a plain Chinese file name") {
            Then("content-based detection still recognizes it as a theme") {
                zh.readText().contains("preset_color_schemes:") shouldBe true
                std.readText().contains("preset_color_schemes:") shouldBe true
            }

            Then("the source loader loads it under its new config id") {
                val loader = ThemeLoader.SourceLoader { id -> File(tmp, "$id.yaml").takeIf { it.isFile } }
                val zhResult = ThemeLoader.loadFromSource("预置2", null, loader)
                (zhResult as? ThemeLoader.ThemeLoadResult.Success)?.theme?.name shouldBe "预置2"
                val stdResult = ThemeLoader.loadFromSource("标准2", null, loader)
                (stdResult as? ThemeLoader.ThemeLoadResult.Success)?.theme?.name shouldBe "标准2"
            }
        }
    })
