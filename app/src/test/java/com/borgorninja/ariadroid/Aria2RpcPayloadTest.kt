package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.aria2.Aria2RpcCodec
import com.borgorninja.ariadroid.model.TransferState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class Aria2RpcPayloadTest {
    @Test
    fun buildsJsonRpcPayloadWithSecret() {
        val uris = JSONArray().put("http://192.168.1.20:53318/files/tx1/0")
        val opts = JSONObject().put("split", "8")
        val payload = Aria2RpcCodec.buildPayload(
            method = "aria2.addUri",
            params = listOf(uris, opts),
            rpcSecret = "secret123",
            reqId = "req42",
        )

        assertEquals("2.0", payload.getString("jsonrpc"))
        assertEquals("req42", payload.getString("id"))
        assertEquals("aria2.addUri", payload.getString("method"))
        val params = payload.getJSONArray("params")
        assertEquals("token:secret123", params.getString(0))
        assertEquals("8", params.getJSONObject(2).getString("split"))
    }

    @Test
    fun parsesAria2TaskStatus() {
        val raw = JSONObject().apply {
            put("gid", "gid99")
            put("status", "active")
            put("totalLength", "2000")
            put("completedLength", "1000")
            put("downloadSpeed", "50000")
            put("connections", "8")
            put("files", JSONArray().put(JSONObject().put("path", "/sdcard/Download/video.mp4")))
        }
        val task = Aria2RpcCodec.parseTask(raw)
        assertEquals("gid99", task.id)
        assertEquals("video.mp4", task.name)
        assertEquals(TransferState.ACTIVE, task.state)
        assertEquals(0.5f, task.progressFraction, 0.001f)
        assertEquals(8, task.connections)
    }
}
