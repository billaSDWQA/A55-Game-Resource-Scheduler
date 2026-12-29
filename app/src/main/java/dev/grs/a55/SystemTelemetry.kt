package dev.grs.a55

import java.io.File
import java.util.concurrent.TimeUnit

data class TelemetrySnapshot(
    val cpuBusyPercent: Double?,
    val cpuPolicyBusyPercent: Map<String, Double>,
    val cpuFrequenciesKHz: Map<String, Long>,
    val cpuMaxFrequenciesKHz: Map<String, Long>,
    val gpuName: String?,
    val gpuFrequencyKHz: Long?,
    val gpuMaxFrequencyKHz: Long?,
    val gpuLoadPercent: Double?,
    val accessMode: String,
    val notes: List<String>
) {
    fun display(): String = buildString {
        appendLine("CPU 整體負載：${cpuBusyPercent?.let { "%.1f%%".format(it) } ?: "等待取樣"}")
        if (cpuFrequenciesKHz.isEmpty()) appendLine("CPU 頻率：不可讀")
        else cpuFrequenciesKHz.forEach { (policy, khz) ->
            val load = cpuPolicyBusyPercent[policy]?.let { "，負載 %.1f%%".format(it) } ?: ""
            val max = cpuMaxFrequenciesKHz[policy]?.toString() ?: "?"
            appendLine("$policy：$khz / $max kHz$load")
        }
        appendLine("GPU：${gpuName ?: "未識別"}")
        appendLine("GPU 頻率：${gpuFrequencyKHz?.let { "$it / ${gpuMaxFrequencyKHz ?: "?"} kHz" } ?: "不可讀"}")
        appendLine("GPU 負載：${gpuLoadPercent?.let { "%.1f%%".format(it) } ?: "節點未公開或不可讀"}")
        appendLine("讀取方式：$accessMode")
        notes.forEach { appendLine(it) }
    }
}

/** Read-only telemetry. No sysfs writes and no clock/governor changes. */
object SystemTelemetry {
    private data class Counters(val total: Long, val idle: Long)
    private data class Policy(val current: Long, val maximum: Long?, val cpus: Set<Int>)

    private var previousAggregate: Counters? = null
    private var previousCores: Map<Int, Counters> = emptyMap()

    private const val ROOT_SCRIPT = """
echo "ROOT_UID $(id -u)"
emit_cpu() {
  awk '/^cpu[0-9]+ / { name=${'$'}1; total=0; for(i=2;i<=9 && i<=NF;i++) total+=${'$'}i; idle=${'$'}5+${'$'}6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=9 && i<=NF;i++) total+=${'$'}i; idle=${'$'}5+${'$'}6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "${'$'}f" ] || continue
  d=${'$'}(dirname "${'$'}f")
  cur=${'$'}(cat "${'$'}f" 2>/dev/null)
  max=${'$'}(cat "${'$'}d/scaling_max_freq" 2>/dev/null)
  cpus=${'$'}(cat "${'$'}d/related_cpus" 2>/dev/null)
  [ -n "${'$'}cpus" ] || cpus=${'$'}(cat "${'$'}d/affected_cpus" 2>/dev/null)
  cpus=${'$'}(echo "${'$'}cpus" | tr ' ' ',')
  [ -n "${'$'}max" ] || max="-"
  [ -n "${'$'}cpus" ] || cpus="-"
  echo "CPUFREQ ${'$'}(basename "${'$'}d") ${'$'}cur ${'$'}max ${'$'}cpus"
done
# Use the A55-verified GPU control interface, never the first generic devfreq entry.
gpu_min=${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_min" ]; then
  gpu_dir=${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}(dirname "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_min")
  gpu_max="${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_dir/gpu_max_clock"
  gpu_cur="${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_dir/gpu_clock"
  [ -r "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_min" ] && [ -r "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_max" ] && [ -r "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_cur" ] && {
    echo "GPUFREQ Xclipse_530 ${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}(cat "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_cur" 2>/dev/null) ${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}(cat "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_max" 2>/dev/null)"
  }
  # Do not infer GPU utilization from unrelated devfreq devices.
  for f in "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_dir/gpu_busy" "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_dir/gpu_busy_percentage" "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}gpu_dir/utilization"; do
    if [ -r "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}f" ]; then
      value=${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}(cat "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}f" 2>/dev/null)
      [ -n "${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}value" ] && echo "GPULOAD Xclipse_530 ${'
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}}value"
      break
    fi
  done
fi
    """

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val rootResult = runRootProbe()
        val raw = rootResult.first.orEmpty()
        if (rootResult.first == null) notes += rootResult.second

        var aggregate: Counters? = null
        val cores = linkedMapOf<Int, Counters>()
        val policies = linkedMapOf<String, Policy>()
        var gpuName: String? = null
        var gpuCurrent: Long? = null
        var gpuMaximum: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) aggregate = counters(p[1], p[2])
                "CORESTAT" -> if (p.size >= 4) {
                    val id = p[1].removePrefix("cpu").toIntOrNull()
                    val count = counters(p[2], p[3])
                    if (id != null && count != null) cores[id] = count
                }
                "CPUFREQ" -> if (p.size >= 3) {
                    val current = p[2].toLongOrNull()
                    if (current != null && current > 0) {
                        val maximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                        val cpus = TelemetryMath.parseCpuList(p.getOrNull(4).orEmpty())
                        policies[p[1]] = Policy(current, maximum, cpus)
                    }
                }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuCurrent = p[2].toLongOrNull()?.takeIf { it > 0 }
                    gpuMaximum = p.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
                }
                "GPULOAD" -> if (p.size >= 3) {
                    gpuName = gpuName ?: p[1]
                    gpuLoad = TelemetryMath.parseLoad(p.drop(2).joinToString(" "))
                }
            }
        }

        val cpuBusy = aggregate?.let { current ->
            val result = TelemetryMath.deltaPercent(current.total, current.idle, previousAggregate?.total, previousAggregate?.idle)
            previousAggregate = current
            result
        }
        val coreLoads = cores.mapNotNull { (id, current) ->
            val old = previousCores[id]
            val percent = TelemetryMath.deltaPercent(current.total, current.idle, old?.total, old?.idle)
            if (percent == null) null else id to percent
        }.toMap()
        previousCores = cores

        val policyLoads = policies.mapNotNull { (name, policy) ->
            val values = policy.cpus.mapNotNull { coreLoads[it] }
            if (values.isEmpty()) null else name to values.average()
        }.toMap()

        if (policies.isEmpty()) notes += "Root 模式下 CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "Root 模式下未找到可讀的 GPU devfreq 頻率節點。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或格式無法辨識。"

        policies.forEach { (name, policy) ->
            val load = policyLoads[name]
            val max = policy.maximum
            if (load != null && load >= 80.0 && max != null && policy.current < max * 0.65) {
                notes += "診斷 $name：Cluster 負載高但頻率低於上限 65%；這是待實機驗證的供給不足訊號，不代表已確認調度故障。"
            }
        }
        if (gpuLoad != null && gpuLoad >= 80.0 && gpuCurrent != null && gpuMaximum != null &&
            gpuCurrent < gpuMaximum * 0.65) {
            notes += "診斷 GPU：負載高但頻率低於上限 65%；需結合溫度與遊戲場景驗證。"
        }

        return TelemetrySnapshot(
            cpuBusy, policyLoads,
            policies.mapValues { it.value.current },
            policies.mapNotNull { (key, value) -> value.maximum?.let { key to it } }.toMap(),
            gpuName, gpuCurrent, gpuMaximum, gpuLoad,
            rootResult.second,
            notes
        )
    }

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
    }

    /** Every sample is collected as root; there is deliberately no unprivileged fallback. */
    private fun runRootProbe(): Pair<String?, String> = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null to "Root：等待授權或執行逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                null to "Root：su 執行失敗（請檢查 KernelSU/Magisk 授權）"
            } else if (!output.lineSequence().any { it.trim() == "ROOT_UID 0" }) {
                null to "Root：命令未取得 UID 0，拒絕使用非 Root 讀值"
            } else {
                output to "Root UID 0（唯讀）"
            }
        }
    } catch (_: Exception) {
        null to "Root：找不到 su 或啟動失敗"
    }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.take(8).sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.take(8).sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                }
            }
        } catch (_: Exception) { }

        try {
            File("/sys/devices/system/cpu/cpufreq").listFiles()?.filter { it.name.startsWith("policy") }?.forEach { dir ->
                val current = readLong(dir, "scaling_cur_freq") ?: return@forEach
                val maximum = readLong(dir, "scaling_max_freq")
                val cpus = readText(dir, "related_cpus")?.ifBlank { null }
                    ?: readText(dir, "affected_cpus")
                out.append("CPUFREQ ").append(dir.name).append(' ').append(current).append(' ')
                    .append(maximum?.toString() ?: "-").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "-").appendLine()
            }
        } catch (_: Exception) { }

        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                val name = (readText(dir, "name")?.ifBlank { null } ?: dir.name).replace(Regex("\\s+"), "_")
                val current = readLong(dir, "cur_freq") ?: readLong(dir, "current_freq")
                val maximum = readLong(dir, "max_freq")
                if (current != null) out.append("GPUFREQ ").append(name).append(' ').append(current).append(' ')
                    .append(maximum ?: "").appendLine()
                val load = listOf("gpu_busy", "busy", "utilization", "gpu_busy_percentage", "load")
                    .firstNotNullOfOrNull { readText(dir, it)?.takeIf(String::isNotBlank) }
                if (load != null) out.append("GPULOAD ").append(name).append(' ').append(load.trim()).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }

    private fun readLong(dir: File, name: String): Long? = readText(dir, name)?.toLongOrNull()
    private fun readText(dir: File, name: String): String? = try {
        File(dir, name).takeIf { it.canRead() }?.readText()?.trim()
    } catch (_: Exception) { null }
}

internal object TelemetryMath {
    fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    fun deltaPercent(total: Long, idle: Long, oldTotal: Long?, oldIdle: Long?): Double? {
        if (oldTotal == null || oldIdle == null) return null
        val totalDelta = total - oldTotal
        val idleDelta = idle - oldIdle
        if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null
        return ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseLoad(raw: String): Double? {
        val values = Regex("-?\\d+(?:\\.\\d+)?").findAll(raw).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (values.isEmpty()) return null
        if (values.size >= 2 && values[1] > 0.0) {
            return (values[0] / values[1] * 100.0).coerceIn(0.0, 100.0)
        }
        val value = values[0]
        return if (value in 0.0..1.0) value * 100.0 else value.coerceIn(0.0, 100.0)
    }
}