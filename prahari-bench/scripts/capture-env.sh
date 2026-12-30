#!/usr/bin/env bash
# Prints where a benchmark ran, for env.txt (09 §1.5). No user or host names.
# Usage: capture-env.sh <java> <JVM flags as one text>
set -euo pipefail
java=$1
flags=$2

case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*)
    powershell.exe -NoProfile -Command '
      $c = Get-CimInstance Win32_Processor | Select-Object -First 1
      $o = Get-CimInstance Win32_OperatingSystem
      $b = Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue
      $d = Get-CimInstance Win32_DiskDrive | Select-Object -First 1
      "cpu: $($c.Name.Trim()), $($c.NumberOfCores) cores, $($c.NumberOfLogicalProcessors) threads"
      "memory: {0:N1} GB, {1:N1} GB free before the first run" -f ($o.TotalVisibleMemorySize / 1MB), ($o.FreePhysicalMemory / 1MB)
      "os: $($o.Caption) $($o.Version)"
      "disk: $($d.Model)"
      "power plan: " + ((powercfg /getactivescheme) -replace ".*\((.*)\).*", "`$1")
      if ($b) { "power: " + $(if ($b.BatteryStatus -eq 1) { "battery" } else { "mains" }) }
    ' | tr -d '\r'
    ;;
  Darwin)
    echo "cpu: $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.physicalcpu) cores, $(sysctl -n hw.logicalcpu) threads"
    echo "memory: $(($(sysctl -n hw.memsize) / 1073741824)) GB"
    echo "os: macOS $(sw_vers -productVersion)"
    ;;
  *)
    echo "cpu: $(sed -n 's/^model name.*: //p' /proc/cpuinfo | head -1), $(nproc) threads"
    awk '/MemTotal/ {t = $2} /MemAvailable/ {f = $2} END {printf "memory: %.1f GB, %.1f GB free before the first run\n", t / 1048576, f / 1048576}' /proc/meminfo
    echo "os: $(. /etc/os-release && echo "$PRETTY_NAME"), kernel $(uname -r)"
    ;;
esac
echo "java: $("$java" -version 2>&1 | sed -n 2p | tr -d '\r')"
echo "jvm flags: $flags"
echo "load generator: on the same machine"
if [ -z "$(git status --porcelain -- '*.java' '*.kts' '*.toml' '*.sh' '*.proto' '*.sql' '*.yml' ':!prahari-bench/results')" ]; then changes=no; else changes=yes; fi
echo "commit: $(git rev-parse --short HEAD), uncommitted code changes: $changes"
echo "date: $(date +%F)"
