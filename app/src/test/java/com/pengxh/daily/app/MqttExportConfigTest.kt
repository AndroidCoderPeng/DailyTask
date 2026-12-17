package com.pengxh.daily.app

import com.google.gson.Gson
import com.pengxh.daily.app.model.ExportDataModel
import com.pengxh.daily.app.model.MqttBrokerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttExportConfigTest {
    private val gson = Gson()

    @Test
    fun mqttChannelAndServerRoundTrip() {
        val config = ExportDataModel().apply {
            msgChannel = 2
            mqttConfig = MqttBrokerConfig("broker.example.com", "8883", "user", "password")
        }
        val restored = gson.fromJson(gson.toJson(config), ExportDataModel::class.java)
        assertEquals(2, restored.msgChannel)
        assertEquals(config.mqttConfig, restored.mqttConfig)
        assertTrue(restored.mqttConfig.isValid())
    }

    @Test
    fun oldBackupHasNoServerConfig() {
        val restored = gson.fromJson("""{"msgChannel":1}""", ExportDataModel::class.java)
        assertNull(restored.mqttConfig)
    }

    @Test
    fun defaultServerAndInvalidConfigs() {
        assertTrue(MqttBrokerConfig("", "", "", "").isValid())
        assertTrue(MqttBrokerConfig("broker.example.com", "", "", "").isValid())
        assertFalse(MqttBrokerConfig("", "8883", "", "").isValid())
        assertFalse(MqttBrokerConfig("broker.example.com", "65536", "", "").isValid())
        assertFalse(MqttBrokerConfig("broker.example.com", "invalid", "", "").isValid())
        assertFalse(MqttBrokerConfig("broker.example.com", "8883", null, "").isValid())
        val incomplete = gson.fromJson(
            """{"mqttConfig":{"host":"broker.example.com","port":"8883"}}""",
            ExportDataModel::class.java
        )
        assertFalse(incomplete.mqttConfig.isValid())
    }
}
