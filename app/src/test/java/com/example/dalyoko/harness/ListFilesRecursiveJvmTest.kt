package com.example.dalyoko.harness

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListFilesRecursiveJvmTest {
    @Test
    fun singleDirectoryOverTwoHundredFilesNotSilentlyTruncatedAndGlobTotalsAccurate() = runBlocking {
        val root = File(System.getProperty("java.io.tmpdir"), "glob-scan-${UUID.randomUUID()}")
        try {
            val ws = WorkspaceFiles(File(root, "ws"))
            for (i in 0 until 250) ws.restoreBytes("f%03d.txt".format(i), "content $i".toByteArray(Charsets.UTF_8))
            for (i in 0 until 30) ws.restoreBytes("sub/d%03d.dat".format(i), "dat $i".toByteArray(Charsets.UTF_8))

            val all = ws.listFilesRecursive(".", maxFiles = 10_000)
            assertEquals("250 个根目录 .txt + 30 个子目录 .dat = 280，不能被内部单目录 200 上限静默截断", 280, all.size)

            val globJson = Json.parseToJsonElement(FileGlobTool { ws }.execute("""{"pattern":"*.txt","limit":100,"offset":0}""")).jsonObject
            assertEquals(250, globJson["total"]!!.jsonPrimitive.int)
            assertEquals(100, globJson["files"]!!.jsonArray.size)
            assertEquals(true, globJson["hasMore"]?.jsonPrimitive?.boolean ?: globJson["truncated"]!!.jsonPrimitive.boolean)
            assertEquals(100, globJson["nextOffset"]!!.jsonPrimitive.int)

            val page3 = Json.parseToJsonElement(FileGlobTool { ws }.execute("""{"pattern":"*.txt","limit":100,"offset":200}""")).jsonObject
            assertEquals(50, page3["files"]!!.jsonArray.size)
            assertEquals(false, page3["truncated"]!!.jsonPrimitive.boolean)
        } finally {
            root.deleteRecursively()
        }
        Unit
    }
}
