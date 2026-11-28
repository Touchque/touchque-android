package com.touchque.sdk

import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * The shared vectors in fixtures/. The tests run in touchque/: fixtures/ sits at
 * the repository root, or one level above it when this project is part of a
 * larger checkout.
 */
internal object Fixtures {
    fun file(name: String): File = listOf("../fixtures", "../../fixtures").map { File(it, name) }.firstOrNull { it.isFile }
        ?: throw FileNotFoundException("fixtures/$name is neither at the repository root nor one level above it")

    fun json(name: String): JSONObject = JSONObject(file(name).readText())
}
