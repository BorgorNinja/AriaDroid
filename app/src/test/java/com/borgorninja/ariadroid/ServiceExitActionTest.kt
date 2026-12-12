package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.server.LocalTransferServer
import com.borgorninja.ariadroid.service.TransferForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.nio.file.Files

class ServiceExitActionTest {
    @Test
    fun exitActionConstantIsNonBlank() {
        assertTrue(TransferForegroundService.ACTION_EXIT.isNotBlank())
        assertEquals("com.borgorninja.ariadroid.action.EXIT", TransferForegroundService.ACTION_EXIT)
    }

    @Test
    fun localTransferServerCanRestartOnSameEphemeralPort() {
        val tempDir = Files.createTempDirectory("ariadroid_restart_test").toFile()
        val ephemeralPort = ServerSocket(0).use { it.localPort }
        val server = LocalTransferServer(
            deviceId = "droid-restart-test",
            deviceName = "RestartDroid",
            downloadDir = tempDir,
            token = "0123456789abcdef0123456789abcdef",
            requestedPort = ephemeralPort,
        )

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var scope2: CoroutineScope? = null
        try {
            val firstPort = server.start(scope1, bindHost = "127.0.0.1")
            assertEquals(ephemeralPort, firstPort)
            server.stop()
            scope1.cancel()

            scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val secondPort = server.start(scope2, bindHost = "127.0.0.1")
            assertEquals(ephemeralPort, secondPort)
        } finally {
            server.stop()
            scope1.cancel()
            scope2?.cancel()
            tempDir.deleteRecursively()
        }
    }
}
