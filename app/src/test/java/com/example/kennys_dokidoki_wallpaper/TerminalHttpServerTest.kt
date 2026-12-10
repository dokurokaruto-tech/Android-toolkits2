package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
class TerminalHttpServerTest {

    private lateinit var tempRoot: File
    private lateinit var server: TerminalHttpServer

    @Before
    fun setUp() {
        tempRoot = File(System.getProperty("java.io.tmpdir"), "terminal_srv_test_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val dl = File(tempRoot, "Download").apply { mkdirs() }
        File(dl, "note.txt").writeText("hello lunar terminal", Charsets.UTF_8)
        File(dl, "bin.dat").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A))

        server = TerminalHttpServer(
            context = RuntimeEnvironment.getApplication(),
            port = 0,
            bindAllInterfaces = false,
            readOnly = true,
            token = "testtoken123",
            storageRootOverride = tempRoot
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        tempRoot.deleteRecursively()
    }

    private fun get(path: String): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:${server.boundPort}$path").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        conn.disconnect()
        return code to body
    }

    @Test
    fun unauthorizedWithoutValidToken() {
        val (code, _) = get("/health")
        assertEquals(401, code)
        val (code2, _) = get("/health?token=wrong")
        assertEquals(401, code2)
    }

    @Test
    fun healthListReadHexWorkWithValidToken() {
        val (code, body) = get("/health?token=testtoken123")
        assertEquals(200, code)
        assertTrue(JSONObject(body).getBoolean("ok"))

        val (listCode, listBody) = get("/list?path=Download&token=testtoken123")
        assertEquals(200, listCode)
        assertEquals(2, JSONObject(listBody).getInt("total"))

        val (readCode, readBody) = get("/read?path=Download/note.txt&token=testtoken123")
        assertEquals(200, readCode)
        assertEquals("hello lunar terminal", JSONObject(readBody).getString("content"))

        val (hexCode, hexBody) = get("/hex?path=Download/bin.dat&token=testtoken123")
        assertEquals(200, hexCode)
        assertTrue(JSONObject(hexBody).getString("hex").startsWith("89 50 4e 47"))
    }

    @Test
    fun pathTraversalAndReadOnlyTrashAreBlocked() {
        val (code1, _) = get("/read?path=../secret.txt&token=testtoken123")
        assertEquals(403, code1)

        val (code2, _) = get("/trash?path=Download/note.txt&ack=1&token=testtoken123")
        assertEquals(403, code2)
    }
}
