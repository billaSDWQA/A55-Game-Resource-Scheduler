package dev.grs.a55

import java.util.concurrent.TimeUnit

/**
 * Reversible, load-based minimum-frequency floor controller.
 * It never raises scaling_max_freq, changes governors, or touches thermal controls.
 */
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
        return (baseline + ((maximum - baseline) * ratio).toLong())
            .coerceIn(baseline, maximum)
    }
}

internal data class TuneResult(val success: Boolean, val message: String)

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
        for (policy in listOf("policy0", "policy4")) {
            val base = cpuBaseline[policy] ?: continue
            val load = snapshot.cpuPolicyBusyPercent[policy]
            val target = TuningPolicy.targetFloor(base.first, base.second, load)
            commands += "write_cpu $policy $target ${base.first}"
        }

        val gpu = gpuBaseline
        val gpuLoad = snapshot.gpuLoadPercent
        if (gpu != null && gpuLoad != null) {
            val target = TuningPolicy.targetFloor(gpu.first, gpu.second, gpuLoad)
            commands += "write_gpu $target ${gpu.first}"
        }

        if (commands.isEmpty()) return TuneResult(false, "沒有可用的 CPU/GPU 控制節點或負載資料")
        val script = WRITE_HEADER + commands.joinToString("\n") + "\n"
        val result = runRoot(script)
        if (!result.first) return TuneResult(false, "Root 調頻寫入失敗：${result.second}")
        val failures = result.second.lineSequence().filter { it.startsWith("VERIFY_FAIL") }.toList()
        val verified = result.second.lineSequence().filter { it.startsWith("VERIFY_OK") }.toList()
        return if (failures.isEmpty() && verified.isNotEmpty()) {
            TuneResult(true, verified.joinToString("；"))
        } else {
            TuneResult(false, (failures + verified).joinToString("；").ifBlank { "沒有任何節點通過讀回驗證" })
        }
    }

    @Synchronized
    fun restore(): TuneResult {
        if (!initialized) return TuneResult(true, "尚未修改任何節點")
        val commands = mutableListOf<String>()
        cpuBaseline.forEach { (policy, pair) -> commands += "write_cpu $policy ${pair.first} ${pair.first}" }
        gpuBaseline?.let { commands += "write_gpu ${it.first} ${it.first}" }
        if (commands.isEmpty()) {
            initialized = false
            return TuneResult(true, "沒有可還原節點")
        }
        val result = runRoot(WRITE_HEADER + commands.joinToString("\n") + "\n")
        cpuBaseline.clear()
        gpuBaseline = null
        initialized = false
        return if (result.first && !result.second.contains("VERIFY_FAIL")) {
            TuneResult(true, "已還原啟動前的 CPU/GPU 最小頻率")
        } else TuneResult(false, "還原未完全成功：${result.second}")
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
echo "ROOT_UID ${'(id -u)"
for p in policy0 policy4; do
 d="/sys/devices/system/cpu/cpufreq/$p"
 [ -r "$d/scaling_min_freq" ] && [ -r "$d/scaling_max_freq" ] || continue
 echo "CPU_BASE $p $(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}(id -u)"
for p in policy0 policy4; do
 d="/sys/devices/system/cpu/cpufreq/${'p"
 [ -r "$d/scaling_min_freq" ] && [ -r "$d/scaling_max_freq" ] || continue
 echo "CPU_BASE $p $(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}p"
 [ -r "${'d/scaling_min_freq" ] && [ -r "$d/scaling_max_freq" ] || continue
 echo "CPU_BASE $p $(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}d/scaling_min_freq" ] && [ -r "${'d/scaling_max_freq" ] || continue
 echo "CPU_BASE $p $(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}d/scaling_max_freq" ] || continue
 echo "CPU_BASE ${'p $(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}p ${'(cat "$d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}(cat "${'d/scaling_min_freq") $(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}d/scaling_min_freq") ${'(cat "$d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}(cat "${'d/scaling_max_freq")"
done
g=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}d/scaling_max_freq")"
done
g=${'(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "$g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
if [ -n "${'g" ] && [ -r "$g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}g" ] && [ -r "${'g" ]; then
 m="${g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}g" ]; then
 m="${'{g%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}{g%gpu_min_clock}gpu_max_clock"
 [ -r "${'m" ] && echo "GPU_BASE $(cat "$g") $(cat "$m")"
fi
}m" ] && echo "GPU_BASE ${'(cat "$g") $(cat "$m")"
fi
}(cat "${'g") $(cat "$m")"
fi
}g") ${'(cat "$m")"
fi
}(cat "${'m")"
fi
}m")"
fi
""".trimIndent()

        val WRITE_HEADER = """
uid=${'(id -u)
[ "$uid" = "0" ] || exit 41
echo "ROOT_UID $uid"
write_cpu() {
 p="$1"; target="$2"; floor="$3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(id -u)
[ "${'uid" = "0" ] || exit 41
echo "ROOT_UID $uid"
write_cpu() {
 p="$1"; target="$2"; floor="$3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}uid" = "0" ] || exit 41
echo "ROOT_UID ${'uid"
write_cpu() {
 p="$1"; target="$2"; floor="$3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}uid"
write_cpu() {
 p="${'1"; target="$2"; floor="$3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}1"; target="${'2"; floor="$3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}2"; floor="${'3"
 case "$p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}3"
 case "${'p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/$p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p" in policy0|policy4) ;; *) echo "VERIFY_FAIL invalid_policy"; return;; esac
 f="/sys/devices/system/cpu/cpufreq/${'p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/$p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p/scaling_min_freq"
 m="/sys/devices/system/cpu/cpufreq/${'p/scaling_max_freq"
 [ -w "$f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p/scaling_max_freq"
 [ -w "${'f" ] && [ -r "$m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f" ] && [ -r "${'m" ] || { echo "VERIFY_FAIL $p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}m" ] || { echo "VERIFY_FAIL ${'p unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p unavailable"; return; }
 max=${'(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'m"); old=$(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}m"); old=${'(cat "$f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'f")
 [ "$target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f")
 [ "${'target" -ge "$floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" -ge "${'floor" ] || target="$floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}floor" ] || target="${'floor"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}floor"
 [ "${'target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" -le "${'max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}max" ] || target="${'max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}max"
 echo "${'target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" > "${'f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f"
 got=${'(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'f")
 [ "$got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f")
 [ "${'got" = "$target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}got" = "${'target" ] && echo "VERIFY_OK $p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" ] && echo "VERIFY_OK ${'p=$got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p=${'got" || echo "VERIFY_FAIL $p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}got" || echo "VERIFY_FAIL ${'p expected=$target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}p expected=${'target actual=$got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target actual=${'got"
}
write_gpu() {
 target="$1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}got"
}
write_gpu() {
 target="${'1"; floor="$2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}1"; floor="${'2"
 f=$(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}2"
 f=${'(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "$f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(find /sys -type f -name gpu_min_clock 2>/dev/null | head -n 1)
 [ -n "${'f" ] && [ -w "$f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f" ] && [ -w "${'f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f" ] || { echo "VERIFY_FAIL gpu_min_clock unavailable"; return; }
 m="${'{f%gpu_min_clock}gpu_max_clock"
 [ -r "$m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}{f%gpu_min_clock}gpu_max_clock"
 [ -r "${'m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=$(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}m" ] || { echo "VERIFY_FAIL gpu_max_clock unavailable"; return; }
 max=${'(cat "$m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'m"); old=$(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}m"); old=${'(cat "$f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'f")
 [ "$target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f")
 [ "${'target" -ge "$old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" -ge "${'old" ] || target="$old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}old" ] || target="${'old"
 [ "$target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}old"
 [ "${'target" -le "$max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" -le "${'max" ] || target="$max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}max" ] || target="${'max"
 echo "$target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}max"
 echo "${'target" > "$f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" > "${'f"
 got=$(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f"
 got=${'(cat "$f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}(cat "${'f")
 [ "$got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}f")
 [ "${'got" = "$target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}got" = "${'target" ] && echo "VERIFY_OK gpu_min_clock=$got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}target" ] && echo "VERIFY_OK gpu_min_clock=${'got" || echo "VERIFY_FAIL gpu_min_clock expected=$target actual=$got"
}
}got" || echo "VERIFY_FAIL gpu_min_clock expected=${'target actual=$got"
}
}target actual=${'got"
}
}got"
}
""".trimIndent() + "\n"
    }
}
