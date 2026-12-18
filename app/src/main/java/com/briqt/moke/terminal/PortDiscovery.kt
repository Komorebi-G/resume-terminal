package com.briqt.moke.terminal

import org.json.JSONObject

object PortDiscovery {
    data class Service(val port: Int, val host: String, val process: String, val automatic: Boolean)

    fun parse(output: String): List<Service>? = runCatching {
        val line = output.lineSequence().lastOrNull { it.trimStart().startsWith("{") } ?: return null
        val result = JSONObject(line)
        val ports = result.getJSONArray("ports")
        (0 until ports.length()).map { i ->
            val item = ports.getJSONObject(i)
            Service(item.getInt("port"), item.getString("host"), item.getString("process"), item.getBoolean("automatic"))
        }.filter { it.port in 1..65535 }
    }.getOrNull()

    fun command(source: String): String = "python3 -I -B -c '" + source.replace("'", "'\\''") + "'"
}
