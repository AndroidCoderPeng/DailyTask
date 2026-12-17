package com.pengxh.daily.app.model

data class MqttBrokerConfig(
    val host: String?,
    val port: String?,
    val username: String?,
    val password: String?
) {
    fun isValid(): Boolean {
        val host = host ?: return false
        val port = port ?: return false
        val username = username ?: return false
        val password = password ?: return false
        if (host.isEmpty()) return port.isEmpty() && username.isEmpty() && password.isEmpty()
        if (host.isBlank() || host != host.trim()) return false
        return port.isEmpty() || port.toIntOrNull()?.let { it in 1..65535 } == true
    }
}
