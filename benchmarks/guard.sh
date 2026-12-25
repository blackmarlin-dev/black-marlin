# Sourced by each benchmark's run.sh (ADR 0046). Before load starts, checks that this machine can
# give numbers worth keeping: the CPU isn't throttled or in a power-saving mode, the load average
# has settled, and no other process is busy. A failed check stops the run unless --force was
# passed; a forced report says so at the top, with what failed.
#
#   guard_check            # after the build, before load; sets guard_status and guard_failures
#   guard_after            # after the load: notes throttling that started during the run
#   guard_settle <part>    # before each part of a run (each app of a comparison): waits for full
#                          # speed and a settled load; sets guard_part_status
#   guard_part_end <part>  # after that part's load: notes throttling that started during it
#   guard_rows             # Markdown table rows for the report: machine, memory, Java, the check
#   guard_banner           # a line for the top of a forced report, or nothing
#
# Settings, from the calling script: guard_force (true|false), guard_skip (true for smoke runs,
# whose numbers mean nothing), guard_wait (seconds to wait for the machine to settle, default 90),
# guard_cool (seconds guard_settle waits for the CPU to cool before a part, default 600).

guard_force="${guard_force:-false}"
guard_skip="${guard_skip:-false}"
guard_wait="${guard_wait:-90}"
guard_cool="${guard_cool:-600}"
guard_part_status=""
guard_status=""
guard_failures=()
guard_late=()

guard_cores() { sysctl -n hw.ncpu 2>/dev/null || nproc; }

guard_cpu() {
  sysctl -n machdep.cpu.brand_string 2>/dev/null || grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | sed 's/^ //'
}

guard_memory_gb() {
  local bytes
  bytes="$(sysctl -n hw.memsize 2>/dev/null || awk '/MemTotal/ {print $2 * 1024}' /proc/meminfo)"
  echo $(( bytes / 1073741824 ))
}

guard_java() { java -version 2>&1 | head -1; }

guard_load() {
  # The 1-minute load average.
  if [ -r /proc/loadavg ]; then
    cut -d' ' -f1 /proc/loadavg
  else
    sysctl -n vm.loadavg | tr -d '{}' | awk '{print $1}'
  fi
}

# Processes other than this run using more than 25% of a core, as "name (pct%)".
guard_busy() {
  local self="$$"
  ps -Ao pid=,ppid=,pcpu=,comm= | awk -v self="$self" '
    $1 != self && $2 != self && $3 > 25 {
      name = $4; sub(".*/", "", name)
      if (name !~ /^(ps|awk|sysctl)$/) printf "%s (%.0f%%)\n", name, $3
    }' | head -5
}

guard_throttle() {
  case "$(uname -s)" in
    Darwin)
      local therm key value cpus
      therm="$(pmset -g therm 2>/dev/null)"
      for key in CPU_Speed_Limit CPU_Scheduler_Limit; do
        value="$(echo "$therm" | awk -F'= *' -v k="$key" '$0 ~ k {print $2}' | tail -1 | tr -d ' \t')"
        if [ -n "$value" ] && [ "$value" -lt 100 ]; then
          echo "the CPU is held at ${value}% ($key in pmset -g therm): let the machine cool down"
        fi
      done
      cpus="$(echo "$therm" | awk -F'= *' '/CPU_Available_CPUs/ {print $2}' | tail -1 | tr -d ' \t')"
      if [ -n "$cpus" ] && [ "$cpus" -lt "$(guard_cores)" ]; then
        echo "only $cpus of $(guard_cores) CPUs are available (pmset -g therm): let the machine cool down"
      fi
      if pmset -g 2>/dev/null | grep -qE '^ *lowpowermode +1'; then
        echo "Low Power Mode is on: turn it off in System Settings > Battery"
      fi
      if pmset -g batt 2>/dev/null | grep -q "'Battery Power'"; then
        echo "the machine is on battery: plug it in"
      fi
      ;;
    Linux)
      local governor
      governor="$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null || true)"
      if [ -n "$governor" ] && [ "$governor" != performance ]; then
        echo "the CPU governor is $governor: set it to performance (sudo cpupower frequency-set -g performance)"
      fi
      ;;
  esac
}

guard_check() {
  guard_failures=()
  if $guard_skip; then
    guard_status="not run (smoke run)"
    return 0
  fi
  local cores limit load waited=0 busy
  cores="$(guard_cores)"
  # A quarter of the cores, at least 1.5: a laptop's background work fits, a build or a video call doesn't.
  limit="$(guard_limit)"
  load="$(guard_load)"
  busy="$(guard_busy | paste -sd ',' - | sed 's/,/, /g')"
  # The build just before this, and its Gradle daemon, stay busy for a while: CPU use is an
  # average that decays over a minute or so. Wait for the load and other processes to settle.
  while { awk -v l="$load" -v m="$limit" 'BEGIN { exit !(l > m) }' || [ -n "$busy" ]; } && [ "$waited" -lt "$guard_wait" ]; do
    [ "$waited" -eq 0 ] && echo "==> Waiting up to ${guard_wait}s for the machine to settle (load $load${busy:+; busy: $busy})"
    sleep 5
    waited=$((waited + 5))
    load="$(guard_load)"
    busy="$(guard_busy | paste -sd ',' - | sed 's/,/, /g')"
  done
  if awk -v l="$load" -v m="$limit" 'BEGIN { exit !(l > m) }'; then
    guard_failures+=("the load average is $load, above $limit for $cores cores: close other work")
  fi
  while IFS= read -r line; do
    [ -n "$line" ] && guard_failures+=("$line")
  done < <(guard_throttle)
  if [ -n "$busy" ]; then
    guard_failures+=("other processes are busy: $busy")
  fi

  if [ "${#guard_failures[@]}" -eq 0 ]; then
    guard_status="passed (load $load on $cores cores)"
    echo "==> Machine check passed (load $load on $cores cores)"
    return 0
  fi
  if $guard_force; then
    guard_status="FAILED, run with --force: $(guard_join)"
    echo "==> Machine check failed; going on because of --force:" >&2
    printf '    - %s\n' "${guard_failures[@]}" >&2
    return 0
  fi
  echo "error: this machine isn't quiet enough for numbers worth keeping:" >&2
  printf '    - %s\n' "${guard_failures[@]}" >&2
  echo "Fix those and run again, or pass --force to record a result marked as forced." >&2
  exit 1
}

# After the load: did the machine slow down during the run (heat, battery, Low Power Mode)? Load
# and busy processes aren't checked, since the run itself caused them. Such a run is still
# written, marked at the top.
guard_after() {
  $guard_skip && return 0
  local line
  while IFS= read -r line; do
    [ -n "$line" ] && guard_late+=("$line")
  done < <(guard_throttle)
  if [ "${#guard_late[@]}" -gt 0 ]; then
    echo "==> The machine wasn't at full speed by the end of the run: the report is marked" >&2
    guard_status="${guard_status}; by the end: $(printf '%s; ' "${guard_late[@]}" | sed 's/; $//')"
  fi
}

# The load average above which the machine isn't settled: a quarter of the cores, at least 1.5.
guard_limit() {
  awk -v c="$(guard_cores)" 'BEGIN { l = c / 4; if (l < 1.5) l = 1.5; print l }'
}

# Before each part of a run that compares several apps: the part before heats the CPU, and a laptop
# then slows down for minutes. Waits up to guard_cool seconds for full speed and a settled load, so
# every app starts on the same machine. Still throttled after that: stops, or with --force marks the
# report and goes on. Busy processes aren't checked: the run's own database counts as one.
guard_settle() {
  local part="$1" waited=0 throttle load limit
  if $guard_skip; then
    guard_part_status="not checked (smoke run)"
    return 0
  fi
  limit="$(guard_limit)"
  throttle="$(guard_throttle)"
  load="$(guard_load)"
  while { [ -n "$throttle" ] || awk -v l="$load" -v m="$limit" 'BEGIN { exit !(l > m) }'; } && [ "$waited" -lt "$guard_cool" ]; do
    [ "$waited" -eq 0 ] && echo "==> Cooling down before $part, up to ${guard_cool}s ($(echo "${throttle:-load $load}" | head -1))"
    sleep 10
    waited=$((waited + 10))
    throttle="$(guard_throttle)"
    load="$(guard_load)"
  done
  if [ -z "$throttle" ]; then
    # An if, not `[ ] && echo`: under set -e a failed $(...) in an assignment ends the run silently.
    guard_part_status="full speed, load $load$(if [ "$waited" -gt 0 ]; then echo ", after ${waited}s"; fi)"
    return 0
  fi
  throttle="$(echo "$throttle" | head -1)"
  if $guard_force; then
    guard_part_status="NOT full speed: $throttle"
    guard_late+=("before $part: $throttle")
    echo "==> $part starts below full speed; going on because of --force: $throttle" >&2
    return 0
  fi
  echo "error: after ${guard_cool}s, $part would start below full speed: $throttle." >&2
  echo "Give it longer with --cool <seconds>, or pass --force to record a result marked as forced." >&2
  exit 1
}

# After one part's load: did the CPU slow down during it? Marks the report, naming the part.
guard_part_end() {
  $guard_skip && return 0
  local part="$1" line late=""
  while IFS= read -r line; do
    [ -n "$line" ] && late+="${late:+; }$line"
  done < <(guard_throttle)
  if [ -n "$late" ]; then
    guard_late+=("$part, by the end of its load: $late")
    guard_part_status="${guard_part_status}; NOT full speed by the end: $late"
    echo "==> $part wasn't at full speed by the end of its load: the report is marked" >&2
  else
    guard_part_status="${guard_part_status}; full speed at the end"
  fi
}

guard_join() {
  local out="" f
  for f in "${guard_failures[@]}"; do
    out+="${out:+; }$f"
  done
  echo "$out"
}

guard_rows() {
  echo "| Machine | $(uname -sm), $(guard_cpu), $(guard_cores) cores |"
  echo "| Memory | $(guard_memory_gb) GB |"
  echo "| OS | $(uname -sr) |"
  echo "| Java | $(guard_java) |"
  echo "| Machine check | ${guard_status:-not run} |"
}

guard_banner() {
  if [ "${#guard_failures[@]}" -gt 0 ] && $guard_force; then
    echo "**Forced run: the machine check failed ($(guard_join)). Don't compare these numbers.**"
    echo
  fi
  if [ "${#guard_late[@]}" -gt 0 ]; then
    echo "**The machine wasn't at full speed throughout this run ($(printf '%s; ' "${guard_late[@]}" | sed 's/; $//')). Don't compare these numbers.**"
    echo
  fi
}
