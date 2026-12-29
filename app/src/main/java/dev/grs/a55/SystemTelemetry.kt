package dev.grs.a55

import java.io.File
import java.util.concurrent.TimeUnit

data class TelemetrySnapshot(
    val cpuBusyPercent: Double?,
    val cpuFrequenciesKHz: Map<String, Long>,
    val gpuName: String?,
    val gpuFrequencyKHz: Long?,
    val gpuLoadPercent: Double?,
    val accessMode: String,
    val notes: List<String>
) {
    fun display(): String = buildString {
        appendLine("CPU 使用率：${cpuBusyPercent?.let { "%.1f%%".format(it) } ?: "不可讀"}")
        if (cpuFrequenciesKHz.isEmpty()) appendLine("CPU 頻率：不可讀")
        else cpuFrequenciesKHz.forEach { (policy, khz) -> appendLine("$policy：${khz} kHz") }
        appendLine("GPU：${gpuName ?: "未識別"}")
        appendLine("GPU 頻率：${gpuFrequencyKHz?.let { "$it kHz" } ?: "不可讀"}")
        appendLine("GPU 負載：${gpuLoadPercent?.let { "%.1f%%".format(it) } ?: "節點未公開或不可讀"}")
        appendLine("讀取方式：$accessMode")
        notes.forEach { appendLine(it) }
    }
}

/** Read-only telemetry. Never writes sysfs nodes or changes clock policy. */
object SystemTelemetry {
    private var previousCpu: Pair<Long, Long>? = null
    private var rootDenied = false

    private const val ROOT_SCRIPT = """
if [ -r /proc/stat ]; then
  awk '/^cpu / {idle=${'$'}5+${'$'}6; total=0; for(i=2;i<=NF;i++) total+=${'$'}i; print "CPUSTAT " total " " idle; exit}' /proc/stat
fi
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "${'$'}f" ] || continue
  v=${'$'}(cat "${'$'}f" 2>/dev/null) || continue
  echo "CPUFREQ ${'$'}(basename "${'$'}(dirname "${'$'}f")") ${'$'}v"
done
for d in /sys/class/devfreq/*; do
  [ -d "${'$'}d" ] || continue
  n=${'$'}(cat "${'$'}d/name" 2>/dev/null)
  [ -n "${'$'}n" ] || n=${'$'}(basename "${'$'}d")
  c=""
  for f in "${'$'}d/cur_freq" "${'$'}d/current_freq"; do
    if [ -r "${'$'}f" ]; then c=${'$'}(cat "${'$'}f" 2>/dev/null); [ -n "${'$'}c" ] && break; fi
  done
  [ -n "${'$'}c" ] && echo "GPUFREQ ${'$'}n ${'$'}c"
  for f in "${'$'}d/load" "${'$'}d/gpu_busy" "${'$'}d/busy" "${'$'}d/utilization" "${'$'}d/gpu_busy_percentage"; do
    if [ -r "${'$'}f" ]; then
      v=${'$'}(cat "${'$'}f" 2>/dev/null)
      [ -n "${'$'}v" ] && echo "GPULOAD ${'$'}n ${'$'}v"
      break
    fi
  done
done
"""

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val userRaw = readUnprivileged()
        val root = if (!rootDenied && (!userRaw.contains("CPUFREQ ") || !userRaw.contains("GPUFREQ "))) runRootProbe().also { if (it == null) rootDenied = true } else null
        val raw = root ?: userRaw
        val cpuFreq = linkedMapOf<String, Long>()
        var cpuStat: Pair<Long, Long>? = null
        var gpuName: String? = null
        var gpuFreq: Long? = null
        var gpuLoad: Double? = null

        raw.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPUSTAT" -> if (p.size >= 3) {
                    val total = p[1].toLongOrNull()
                    val idle = p[2].toLongOrNull()
                    if (total != null && idle != null) cpuStat = total to idle
                }
                "CPUFREQ" -> if (p.size >= 3) p[2].toLongOrNull()?.let { cpuFreq[p[1]] = it }
                "GPUFREQ" -> if (p.size >= 3) {
                    gpuName = p[1]
                    gpuFreq = p[2].toLongOrNull()
                }
                "GPULOAD" -> if (p.size >= 3) {
                    val number = Regex("-?\\d+(?:\\.\\d+)?").find(p.drop(2).joinToString(" "))?.value?.toDoubleOrNull()
                    if (number != null) gpuLoad = if (number in 0.0..1.0) number * 100.0 else number.coerceIn(0.0, 100.0)
                    gpuName = gpuName ?: p[1]
                }
            }
        }

        val cpuBusy = cpuStat?.let { current ->
            val old = previousCpu
            previousCpu = current
            if (old == null) null else {
                val totalDelta = current.first - old.first
                val idleDelta = current.second - old.second
                if (totalDelta <= 0) null else ((totalDelta - idleDelta).toDouble() / totalDelta * 100.0).coerceIn(0.0, 100.0)
            }
        }
        if (cpuFreq.isEmpty()) notes += "CPU cpufreq 節點不可讀或不存在。"
        if (gpuFreq == null) notes += "未找到可讀的 devfreq GPU 頻率節點；不以猜測值代替。"
        if (gpuLoad == null) notes += "GPU 負載節點未公開或不可讀。"
        return TelemetrySnapshot(cpuBusy, cpuFreq, gpuName, gpuFreq, gpuLoad,
            if (root != null) "Root（唯讀探測）" else "一般 App 權限", notes)
    }

    private fun runRootProbe(): String? = try {
        val process = ProcessBuilder("su", "-c", ROOT_SCRIPT).redirectErrorStream(true).start()
        if (!process.waitFor(1800, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            null
        } else if (process.exitValue() == 0) process.inputStream.bufferedReader().use { it.readText() } else null
    } catch (_: Exception) { null }

    private fun readUnprivileged(): String {
        val out = StringBuilder()
        try {
            val line = File("/proc/stat").useLines { lines -> lines.firstOrNull { it.startsWith("cpu ") } }
            if (line != null) {
                val values = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
                if (values.size >= 5) out.append("CPUSTAT ").append(values.sum()).append(' ')
                    .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
            }
        } catch (_: Exception) { }
        return out.toString()
    }
}
