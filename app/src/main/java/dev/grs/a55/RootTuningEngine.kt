package dev.grs.a55

import java.util.concurrent.TimeUnit

internal object TuningPolicy {
    fun targetFloor(baseline: Long, maximum: Long, loadPercent: Double?): Long {
        if (maximum <= baseline || loadPercent == null || loadPercent < 0.0) return baseline
        val ratio = when {
            loadPercent >= 85.0 -> 0.60
            loadPercent >= 70.0 -> 0.45
            loadPercent >= 50.0 -> 0.30
            loadPercent >= 35.0 -> 0.18
            else -> 0.0
        }
        return (baseline + ((maximum - baseline) * ratio).toLong()).coerceIn(baseline, maximum)
    }
}

internal data class TuneResult(val success: Boolean, val message: String)

/** Root-only reversible min-frequency floors. Never changes max clocks, governors or thermal controls. */
internal class RootTuningEngine {
    private val cpuBaseline = linkedMapOf<String, Pair<Long, Long>>()
    private var gpuBaseline: Pair<Long, Long>? = null
    private var initialized = false

    @Synchronized
    fun apply(snapshot: TelemetrySnapshot): TuneResult {
        if (!initialized) {
            val capture = runRoot(CAPTURE_SCRIPT)
            if (!capture.first) return TuneResult(false, "Root 初始化失敗：${capture.second}")
            parseBaselines(capture.second)
            initialized = true
        }
        val commands = mutableListOf<String>()
        listOf("policy0", "policy4").forEach { policy ->
            cpuBaseline[policy]?.let { base ->
                val target = TuningPolicy.targetFloor(base.first, base.second, snapshot.cpuPolicyBusyPercent[policy])
                commands += "write_cpu $policy $target ${base.first}"
            }
        }
        gpuBaseline?.let { base ->
            snapshot.gpuLoadPercent?.let { load ->
                val target = TuningPolicy.targetFloor(base.first, base.second, load)
                commands += "write_gpu $target ${base.first}"
            }
        }
        if (commands.isEmpty()) return TuneResult(false, "沒有可用控制節點或負載資料")
        val result = runRoot(WRITE_HEADER + commands.joinToString("\n") + "\n")
        if (!result.first) return TuneResult(false, "Root 調頻寫入失敗：${result.second}")
        val failures = result.second.lineSequence().filter { it.startsWith("VERIFY_FAIL") }.toList()
        val verified = result.second.lineSequence().filter { it.startsWith("VERIFY_OK") }.toList()
        return if (failures.isEmpty() && verified.isNotEmpty()) TuneResult(true, verified.joinToString("；"))
        else TuneResult(false, (failures + verified).joinToString("；").ifBlank { "沒有節點通過讀回驗證" })
    }

    @Synchronized
    fun restore(): TuneResult {
        if (!initialized) return TuneResult(true, "尚未修改節點")
        val commands = mutableListOf<String>()
        cpuBaseline.forEach { (policy, pair) -> commands += "write_cpu $policy ${pair.first} ${pair.first}" }
        gpuBaseline?.let { commands += "write_gpu ${it.first} ${it.first}" }
        val result = if (commands.isEmpty()) true to "" else runRoot(WRITE_HEADER + commands.joinToString("\n") + "\n")
        cpuBaseline.clear()
        gpuBaseline = null
        initialized = false
        return if (result.first && !result.second.contains("VERIFY_FAIL")) TuneResult(true, "已還原啟動前最小頻率")
        else TuneResult(false, "還原未完全成功：${result.second}")
    }

    private fun parseBaselines(output: String) {
        output.lineSequence().forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "CPU_BASE" -> if (p.size >= 4) {
                    val min = p[2].toLongOrNull()
                    val max = p[3].toLongOrNull()
                    if (min != null && max != null && min > 0 && max >= min) cpuBaseline[p[1]] = min to max
                }
                "GPU_BASE" -> if (p.size >= 3) {
                    val min = p[1].toLongOrNull()
                    val max = p[2].toLongOrNull()
                    if (min != null && max != null && min > 0 && max >= min) gpuBaseline = min to max
                }
            }
        }
    }

    private fun runRoot(script: String): Pair<Boolean, String> = try {
        val process = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            false to "Root 命令逾時"
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            (process.exitValue() == 0 && output.lineSequence().any { it.trim() == "ROOT_UID 0" }) to output.take(4000)
        }
    } catch (e: Exception) {
        false to (e.message ?: "無法啟動 su")
    }

    private companion object {
        val CAPTURE_SCRIPT = """
echo "ROOT_UID %D%(id -u)"
for p in policy0 policy4; do
 d="/sys/devices/system/cpu/cpufreq/%D%p"
 [ -r "%D%d/scaling_min_freq" ] && [ -r "%D%d/scaling_max_freq" ] || continue
 echo "CPU_BASE %D%p %D%(cat "%D%d/scaling_min_freq") %D%(cat "%D%d/scaling_max_freq")"
done
g=%D%(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "%D%g" ] && [ -r "%D%g" ]; then
 m="%D%{g%gpu_min_clock}gpu_max_clock"
 [ -r "%D%m" ] && echo "GPU_BASE %D%(cat "%D%g") %D%(cat "%D%m")"
fi
""".trimIndent().replace("%D%", DOLLAR)

        val WRITE_HEADER = """
uid=%D%(id -u)
[ "%D%uid" = "0" ] || exit 41
echo "ROOT_UID %D%uid"
write_cpu() {
 p="%D%1"; target="%D%2"; floor="%D%3"
 case "%D%p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/%D%p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/%D%p/scaling_max_freq"
 [ -w "%D%f" ] && [ -r "%D%m" ] || { echo "VERIFY_FAIL %D%p unavailable"; return; }
 max=%D%(cat "%D%m")
 [ "%D%target" -ge "%D%floor" ] || target="%D%floor"
 [ "%D%target" -le "%D%max" ] || target="%D%max"
 echo "%D%target" > "%D%f"
 got=%D%(cat "%D%f")
 [ "%D%got" = "%D%target" ] && echo "VERIFY_OK %D%p=%D%got" || echo "VERIFY_FAIL %D%p expected=%D%target actual=%D%got"
}
write_gpu() {
 target="%D%1"; floor="%D%2"
 f=%D%(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "%D%f" ] && [ -w "%D%f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="%D%{f%gpu_min_clock}gpu_max_clock"
 [ -r "%D%m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=%D%(cat "%D%m")
 [ "%D%target" -ge "%D%floor" ] || target="%D%floor"
 [ "%D%target" -le "%D%max" ] || target="%D%max"
 echo "%D%target" > "%D%f"
 got=%D%(cat "%D%f")
 [ "%D%got" = "%D%target" ] && echo "VERIFY_OK gpu_min_clock=%D%got" || echo "VERIFY_FAIL gpu_min_clock expected=%D%target actual=%D%got"
}
""".trimIndent().replace("%D%", DOLLAR) + "\n"

        const val DOLLAR = "$"
    }
}
