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
    private var rootAttempted = false

    private const val ROOT_SCRIPT = """
emit_cpu() {
  awk '/^cpu[0-9]+ / { name=${'1; total=0; for(i=2;i<=NF;i++) total+=$i; idle=$5+$6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=NF;i++) total+=$i; idle=$5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}1; total=0; for(i=2;i<=NF;i++) total+=${'i; idle=$5+$6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=NF;i++) total+=$i; idle=$5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}i; idle=${'5+$6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=NF;i++) total+=$i; idle=$5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}5+${'6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=NF;i++) total+=$i; idle=$5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}6; print "CORESTAT " name " " total " " idle }' /proc/stat
}
awk '/^cpu / { total=0; for(i=2;i<=NF;i++) total+=${'i; idle=$5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}i; idle=${'5+$6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}5+${'6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "$f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}6; print "CPUSTAT " total " " idle; exit }' /proc/stat
emit_cpu
for f in /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq; do
  [ -r "${'f" ] || continue
  d=$(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" ] || continue
  d=${'(dirname "$f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(dirname "${'f")
  cur=$(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f")
  cur=${'(cat "$f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'f" 2>/dev/null)
  max=$(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" 2>/dev/null)
  max=${'(cat "$d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'d/scaling_max_freq" 2>/dev/null)
  cpus=$(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/scaling_max_freq" 2>/dev/null)
  cpus=${'(cat "$d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'d/related_cpus" 2>/dev/null)
  [ -n "$cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/related_cpus" 2>/dev/null)
  [ -n "${'cpus" ] || cpus=$(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cpus" ] || cpus=${'(cat "$d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'d/affected_cpus" 2>/dev/null)
  cpus=$(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/affected_cpus" 2>/dev/null)
  cpus=${'(echo "$cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(echo "${'cpus" | tr ' ' ',')
  echo "CPUFREQ $(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cpus" | tr ' ' ',')
  echo "CPUFREQ ${'(basename "$d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(basename "${'d") $cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d") ${'cur $max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cur ${'max $cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}max ${'cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "$d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cpus"
done
for d in /sys/class/devfreq/*; do
  [ -d "${'d" ] || continue
  n=$(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d" ] || continue
  n=${'(cat "$d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'d/name" 2>/dev/null)
  [ -n "$n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/name" 2>/dev/null)
  [ -n "${'n" ] || n=$(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}n" ] || n=${'(basename "$d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(basename "${'d")
  n=$(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d")
  n=${'(echo "$n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(echo "${'n" | tr ' ' '_')
  cur=""
  for f in "$d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}n" | tr ' ' '_')
  cur=""
  for f in "${'d/cur_freq" "$d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/cur_freq" "${'d/current_freq"; do
    if [ -r "$f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/current_freq"; do
    if [ -r "${'f" ]; then cur=$(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" ]; then cur=${'(cat "$f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'f" 2>/dev/null); [ -n "$cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" 2>/dev/null); [ -n "${'cur" ] && break; fi
  done
  max=$(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cur" ] && break; fi
  done
  max=${'(cat "$d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'d/max_freq" 2>/dev/null)
  [ -n "$cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/max_freq" 2>/dev/null)
  [ -n "${'cur" ] && echo "GPUFREQ $n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cur" ] && echo "GPUFREQ ${'n $cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}n ${'cur $max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}cur ${'max"
  for f in "$d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}max"
  for f in "${'d/gpu_busy" "$d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/gpu_busy" "${'d/busy" "$d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/busy" "${'d/utilization" "$d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/utilization" "${'d/gpu_busy_percentage" "$d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/gpu_busy_percentage" "${'d/load"; do
    if [ -r "$f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}d/load"; do
    if [ -r "${'f" ]; then
      value=$(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" ]; then
      value=${'(cat "$f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}(cat "${'f" 2>/dev/null)
      [ -n "$value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}f" 2>/dev/null)
      [ -n "${'value" ] && echo "GPULOAD $n $value"
      break
    fi
  done
done
}value" ] && echo "GPULOAD ${'n $value"
      break
    fi
  done
done
}n ${'value"
      break
    fi
  done
done
}value"
      break
    fi
  done
done
"""

    fun read(): TelemetrySnapshot {
        val notes = mutableListOf<String>()
        val ordinary = readUnprivileged()
        val needsRoot = !ordinary.contains("CPUFREQ ") || !ordinary.contains("GPUFREQ ") || ordinary.lineSequence().filter { it.startsWith("CPUFREQ ") }.any { it.split(Regex("\\s+")).size < 5 }
        val root = if (needsRoot && !rootAttempted) {
            rootAttempted = true
            runRootProbe()
        } else null
        val raw = root ?: ordinary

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
                        val cpus = parseCpuList(p.getOrNull(4).orEmpty())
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

        if (policies.isEmpty()) notes += "CPU policy 頻率節點不可讀。"
        if (policies.values.any { it.cpus.isEmpty() }) notes += "部分 CPU policy 缺少 related_cpus/affected_cpus，無法可靠計算該 Cluster 負載。"
        if (gpuCurrent == null) notes += "未找到可讀的 GPU devfreq 頻率節點。"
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
            if (root != null) "Root 唯讀" else "一般 App / 可用節點",
            notes
        )
    }

    private fun parseCpuList(raw: String): Set<Int> = raw.split(",").flatMap { token ->
        val parts = token.split("-")
        if (parts.size == 2) {
            val first = parts[0].toIntOrNull()
            val last = parts[1].toIntOrNull()
            if (first != null && last != null && last >= first && last - first <= 255) (first..last).toList() else emptyList()
        } else listOfNotNull(token.toIntOrNull())
    }.toSet()

    private fun counters(total: String, idle: String): Counters? {
        val t = total.toLongOrNull() ?: return null
        val i = idle.toLongOrNull() ?: return null
        return if (t >= i && t >= 0 && i >= 0) Counters(t, i) else null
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
            File("/proc/stat").forEachLine { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.firstOrNull() == "cpu" && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CPUSTAT ").append(values.sum()).append(' ')
                        .append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
                } else if (p.firstOrNull()?.matches(Regex("cpu[0-9]+")) == true && p.size >= 8) {
                    val values = p.drop(1).mapNotNull { it.toLongOrNull() }
                    if (values.size >= 5) out.append("CORESTAT ").append(p[0]).append(' ')
                        .append(values.sum()).append(' ').append(values[3] + (values.getOrNull(4) ?: 0)).appendLine()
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
                    .append(maximum ?: "").append(' ')
                    .append(cpus?.trim()?.split(Regex("\\s+"))?.joinToString(",") ?: "").appendLine()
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
