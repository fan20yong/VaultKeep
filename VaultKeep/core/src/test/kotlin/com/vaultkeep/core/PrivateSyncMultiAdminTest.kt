package com.vaultkeep.core

import com.sun.net.httpserver.HttpServer
import com.vaultkeep.core.sync.PrivateSyncClient
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class PrivateSyncMultiAdminTest {

    @Test
    fun `private sync client handles multi-admin invites role updates and clean 403 errors`() = runBlocking {
        var lastCreateBody = ""
        var lastPatchBody = ""
        var phoneIsAdmin = false

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/pairings/create") { ex ->
            lastCreateBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth == "Bearer tok_member" && !phoneIsAdmin) {
                val payload = """{"error":"仅管理员设备可签发新设备配对码"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(403, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else {
                val grantManage = lastCreateBody.contains("\"grantManage\":true")
                val payload = """{"inviteCode":"VKI-TEST1234","expiresAt":1799999999000,"vaultId":"v1","grantManage":$grantManage,"pairingBundle":"vaultkeep-pair://v1/test"}"""
                    .toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(201, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
        }
        server.createContext("/v1/devices") { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            if (method == "GET" && path == "/v1/devices") {
                val phoneScope = if (phoneIsAdmin) "read,write,manage" else "read,write,vault:v1"
                val payload = """
                    {
                      "currentDeviceIsAdmin": $phoneIsAdmin,
                      "activeConnections": 2,
                      "devices": [
                        {"deviceId":"dev_pc","name":"PC","platform":"Windows","scope":"read,write,manage","isAdmin":true,"isCurrent":false},
                        {"deviceId":"dev_phone","name":"Android","platform":"Android","scope":"$phoneScope","allowedVaultId":"${if (phoneIsAdmin) "" else "v1"}","isAdmin":$phoneIsAdmin,"isCurrent":true}
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            } else if (method == "PATCH" && path == "/v1/devices/dev_phone") {
                lastPatchBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                if (lastPatchBody.contains("\"isAdmin\":true")) {
                    phoneIsAdmin = true
                    val payload = """{"deviceId":"dev_phone","roleUpdated":true,"isAdmin":true,"scope":"read,write,manage"}"""
                        .toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                } else {
                    val payload = """{"error":"必须至少保留一台活跃的管理员设备，不可降级最后一台管理员"}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(409, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            } else {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val memberClient = PrivateSyncClient(baseUrl, "tok_member", "v1")
            val adminClient = PrivateSyncClient(baseUrl, "tok_admin", "v1")

            // 1. 普通设备查询列表 -> 识别为非管理员，且签发返回清晰中文报错（无原始 JSON）
            val listBefore = memberClient.listDevices().getOrThrow()
            assertEquals(false, listBefore.currentDeviceIsAdmin)
            val phoneBefore = listBefore.devices!!.first { it.isCurrent }
            assertFalse(phoneBefore.canManage)
            assertTrue(phoneBefore.hasRoleInfo)

            val forbidden = memberClient.createDeviceInvite("平板")
            assertTrue(forbidden.isFailure)
            val errMsg = forbidden.exceptionOrNull()?.message.orEmpty()
            assertTrue(errMsg.contains("仅管理员设备可签发新设备配对码"), "actual=$errMsg")
            assertFalse(errMsg.contains("{\"error\""), "must not leak raw JSON: $errMsg")

            // 2. 管理员为手机提权 -> 列表刷新为管理员，且可签发 grantManage=true 的管理员配对码
            val promoted = adminClient.setDeviceAdminRole("dev_phone", true).getOrThrow()
            assertTrue(promoted.isAdmin)
            assertEquals("read,write,manage", promoted.scope)
            assertTrue(lastPatchBody.contains("\"isAdmin\":true"))

            val listAfter = memberClient.listDevices().getOrThrow()
            assertEquals(true, listAfter.currentDeviceIsAdmin)
            assertTrue(listAfter.devices!!.first { it.isCurrent }.canManage)

            val inviteRes = memberClient.createDeviceInvite("主力笔记本", grantManage = true).getOrThrow()
            assertTrue(inviteRes.grantManage)
            assertTrue(lastCreateBody.contains("\"grantManage\":true"))

            // 3. 降级最后一台管理员时，正确解析 409 提示
            val demoteLast = adminClient.setDeviceAdminRole("dev_phone", false)
            assertTrue(demoteLast.isFailure)
            val conflictMsg = demoteLast.exceptionOrNull()?.message.orEmpty()
            assertTrue(conflictMsg.contains("必须至少保留一台活跃的管理员设备"), "actual=$conflictMsg")
        } finally {
            server.stop(0)
        }
    }
}
