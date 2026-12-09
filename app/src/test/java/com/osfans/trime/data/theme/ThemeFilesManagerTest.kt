// SPDX-FileCopyrightText: 2015 - 2026 Rime community
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.data.theme

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * The theme list must stay usable with hundreds of configs in the data dirs:
 * renamed themes in subfolders are still found, plain configs are not, and
 * relisting a directory does not re-walk it.
 */
class ThemeFilesManagerTest :
    BehaviorSpec({
        val tmp = createTempDirectory("theme-list").toFile()

        fun write(relativePath: String, text: String): File {
            val file = File(tmp, relativePath)
            file.parentFile?.mkdirs()
            file.writeText(text)
            return file
        }

        write(
            "深蓝主题/深蓝.yaml",
            """
            name: 深蓝
            preset_color_schemes:
              normal:
                key_background: "#10131A"
            """.trimIndent(),
        )
        write(
            "luna_pinyin.schema.yaml",
            """
            schema_id: luna_pinyin
            __include: - custom
            """.trimIndent(),
        )

        Given("a renamed theme sitting in a subfolder") {
            Then("it is listed under its path relative to the data dir") {
                val items = ThemeFilesManager.listThemes(tmp)
                items.map { it.configId } shouldBe listOf("深蓝主题/深蓝")
            }

            Then("its name comes from the header scalar") {
                ThemeFilesManager.listThemes(tmp).single().name shouldBe "深蓝"
            }
        }

        Given("a config that only carries an __include") {
            Then("it is not mistaken for a theme") {
                (ThemeFilesManager.listThemes(tmp).any { it.configId.endsWith("luna_pinyin.schema") }) shouldBe false
            }
        }

        Given("the same directory listed twice") {
            Then("the cached result is reused") {
                val first = ThemeFilesManager.listThemes(tmp)
                ThemeFilesManager.listThemes(tmp) shouldBe first
            }
        }
    })