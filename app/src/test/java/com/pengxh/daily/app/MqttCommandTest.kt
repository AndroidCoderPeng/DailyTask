package com.pengxh.daily.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.pengxh.daily.app.mqtt.protocol.CommandFrame
import com.pengxh.daily.app.mqtt.protocol.CommandPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttCommandTest {

    private fun jsonOf(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

    private val validJson = """
        {"v":1,"from":"ctl-a","to":"exe-b","cmdId":"01J8Z3K4Q9",
         "cmd":"STATUS","args":{},"ts":1733900000000,"n":41}
    """.trimIndent()

    @Test
    fun parseValidFrame() {
        val frame = CommandFrame.parse(jsonOf(validJson))
        assertNotNull(frame)
        assertEquals("STATUS", frame!!.cmd)
        assertEquals(41L, frame.n)
        assertEquals(0, frame.args.size())
    }

    @Test
    fun missingFieldReturnsNull() {
        listOf("v", "from", "to", "cmdId", "cmd", "ts", "n").forEach { field ->
            val obj = jsonOf(validJson)
            obj.remove(field)
            assertNull("缺失 $field 应解析失败", CommandFrame.parse(obj))
        }
    }

    @Test
    fun unknownCommandHasNoPolicy() {
        assertNull(CommandPolicy.of("DELETE_ALL"))
        assertEquals(CommandPolicy.CLOCK_IN, CommandPolicy.of("CLOCK_IN"))
    }

    @Test
    fun clockInIsNotIdempotent() {
        assertTrue(!CommandPolicy.CLOCK_IN.idempotent)
        assertEquals(0, CommandPolicy.CLOCK_IN.autoRetryMax)
    }

    @Test
    fun helloIncludesDeviceModel() {
        val hello = CommandFrame.hello("exe-b", "Pixel 9")
        val args = hello.getAsJsonObject("args")
        assertEquals("HELLO", hello.get("cmd").asString)
        assertEquals("exe-b", args.get("execId").asString)
        assertEquals(1, args.get("proto").asInt)
        assertEquals("Pixel 9", args.get("model").asString)
    }

    @Test
    fun receiptRoundTripFields() {
        val receipt = CommandFrame.receipt(
            "exe-b",
            "ctl-a",
            "01J8Z3K4Q9",
            "ACKED",
            "已接收",
            1733900000120L,
            88L
        )
        assertEquals("ACKED", receipt.get("state").asString)
        assertEquals("01J8Z3K4Q9", receipt.get("re").asString)
        assertEquals(88L, receipt.get("n").asLong)
    }
}