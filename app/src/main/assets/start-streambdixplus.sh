#!/data/data/com.termux/files/usr/bin/bash
# start-streambdixplus.sh - helper for the StreamBDIX+ Launcher Android app.
#
# Usage: start-streambdixplus.sh [start|status|stop]
#   start   (default) run the NEWEST StreamBDIX+ from npm unless an instance is already running
#   start-bg  same as start, but fully detached: creates the tmux session and returns at once, without
#           attaching, so Termux never has to come to the front (used by the launcher's Start button)
#   status  print machine-readable status lines (used by the app)
#   stop    send SIGTERM to a running instance (only ever on explicit request)
#   quit    close Termux completely (kills tmux and the Termux app process); the launcher runs it after "stop"
#   health [port]  request /manifest.json from the local server and print HEALTH / HTTP / MS / ADDON / ERR lines
#   latest  print LATEST=<newest version on npm> (empty if npm cannot be reached)
#   boot    used by "Start on boot": waits for the network (up to 60 s), then does start-bg
#   __run   internal: resolves the newest version on npm and runs it inside the session. Do not call directly.
#
# Duplicate protection:
#   1. a lock directory serialises concurrent starts (e.g. double taps)
#   2. a PID file written by our own runner process
#   3. a strict /proc scan for a *node* process with an argument that is exactly
#      "streambdixplus" or a path to it (this does NOT match this script or pgrep itself)
# If tmux is installed, StreamBDIX+ runs in the tmux session "streambdixplus" so that a later
# START can re-attach to the very same session instead of starting a second process.

if (( BASH_VERSINFO[0] < 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] < 4) )); then
  echo "ERROR: bash 4.4 or newer is required (found $BASH_VERSION)." >&2
  exit 30
fi

SCRIPT_VERSION="1.6.0"
SESSION_NAME="streambdixplus"
# Nothing is pinned any more: every start asks npm for the newest published version
# (the "latest" dist-tag) and runs exactly that one. If npm cannot be reached, the
# "@latest" tag is passed to npx instead, which resolves it itself (or uses its cache).
PKG_NAME="streambdixplus"
SELF_NAME="start-streambdixplus.sh"
STATE_DIR="${HOME:-/data/data/com.termux/files/home}/.streambdixplus"
PID_FILE="$STATE_DIR/runner.pid"
VERSION_FILE="$STATE_DIR/version"
STARTED_FILE="$STATE_DIR/started"
LOCK_DIR="$STATE_DIR/start.lock"
SCRIPT_PATH="$(readlink -f "$0" 2>/dev/null)"
[ -n "$SCRIPT_PATH" ] || SCRIPT_PATH="$0"

mkdir -p "$STATE_DIR" 2>/dev/null

say()   { printf '%s\n' "$*"; }
warn()  { printf '%s\n' "$*" >&2; }
pause() { if [ -t 0 ]; then printf '\n'; read -r -p "Press Enter to close... " _; fi; }
fail()  { warn "ERROR: $2"; pause; exit "$1"; }

# ---------- /proc helpers ----------

# $1 = pid, $2 = exact argument expected somewhere in its argv
cmdline_has_arg() {
  local -a argv=()
  local a
  mapfile -d '' -t argv 2>/dev/null < "/proc/$1/cmdline" || return 1
  for a in "${argv[@]}"; do
    [ "$a" = "$2" ] && return 0
  done
  return 1
}

# $1 = pid, $2 = substring expected in its command line
cmdline_contains() {
  local cl
  cl=$(tr '\0' ' ' 2>/dev/null < "/proc/$1/cmdline") || return 1
  [[ "$cl" == *"$2"* ]]
}

# Prints the PID of our runner (the "__run" process) if the PID file is valid and alive.
runner_pid() {
  local pid=""
  [ -r "$PID_FILE" ] || return 1
  read -r pid 2>/dev/null < "$PID_FILE"
  case "$pid" in ''|*[!0-9]*) return 1 ;; esac
  [ -d "/proc/$pid" ] || return 1
  cmdline_has_arg "$pid" "__run" || return 1
  printf '%s\n' "$pid"
}

# Prints PIDs of node processes that look like StreamBDIX+ (also catches manual runs).
find_node_pids() {
  local d pid a i found
  local -a args
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    args=()
    mapfile -d '' -t args 2>/dev/null < "$d/cmdline" || continue
    [ "${#args[@]}" -ge 2 ] || continue
    case "${args[0]##*/}" in node|nodejs) ;; *) continue ;; esac
    found=0
    for ((i = 1; i < ${#args[@]}; i++)); do
      a=${args[i]}
      case "$a" in
        *start-streambdixplus*) found=0; break ;;
        streambdixplus|streambdixplus@*|*/streambdixplus|*/streambdixplus/*|*/streambdixplus@*) found=1 ;;
      esac
    done
    [ "$found" = 1 ] && printf '%s\n' "$pid"
  done
}

# Prints all descendants of PID $1.
descendants_of() {
  local root="$1" d pid stat cur p qi=0
  local -A parent=()
  local -a queue=("$root")
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    read -r stat 2>/dev/null < "$d/stat" || continue
    stat=${stat##*) }
    set -- $stat
    parent[$pid]=$2
  done
  while (( qi < ${#queue[@]} )); do
    cur=${queue[qi]}
    qi=$((qi + 1))
    for p in "${!parent[@]}"; do
      if [ "${parent[$p]}" = "$cur" ]; then
        queue+=("$p")
        printf '%s\n' "$p"
      fi
    done
  done
}

collect_pids() {
  local rp
  rp=$(runner_pid)
  {
    find_node_pids
    [ -n "$rp" ] && descendants_of "$rp"
  } | sort -un
}

is_running() {
  [ -n "$(runner_pid)" ] || [ -n "$(find_node_pids)" ]
}

# ---------- lock ----------

acquire_lock() {
  local owner=""
  if mkdir "$LOCK_DIR" 2>/dev/null; then
    printf '%s\n' "$$" > "$LOCK_DIR/pid"
    return 0
  fi
  sleep 0.2
  read -r owner 2>/dev/null < "$LOCK_DIR/pid"
  if [ -n "$owner" ] && [ "$owner" != "$$" ] && [ -d "/proc/$owner" ] \
     && cmdline_contains "$owner" "$SELF_NAME"; then
    return 1   # another live instance of this script holds the lock
  fi
  rm -rf "$LOCK_DIR"   # stale lock
  if mkdir "$LOCK_DIR" 2>/dev/null; then
    printf '%s\n' "$$" > "$LOCK_DIR/pid"
    return 0
  fi
  return 1
}

release_lock() {
  local owner=""
  read -r owner 2>/dev/null < "$LOCK_DIR/pid"
  [ "$owner" = "$$" ] && rm -rf "$LOCK_DIR"
  return 0
}

# ---------- tmux helpers ----------

have_tmux()           { command -v tmux >/dev/null 2>&1; }
tmux_session_exists() { have_tmux && tmux has-session -t "=$SESSION_NAME" 2>/dev/null; }
attachable()          { [ -n "$(runner_pid)" ] && tmux_session_exists; }

remove_pid_file() {
  local p=""
  read -r p 2>/dev/null < "$PID_FILE"
  [ "$p" = "$$" ] && rm -f "$PID_FILE"
  return 0
}

# ---------- status extras (uptime, screen preview) ----------

# $1 = pid -> prints how many seconds it has been running (assumes CLK_TCK=100, true on Android)
proc_age_secs() {
  local pid="$1" stat up start
  read -r stat 2>/dev/null < "/proc/$pid/stat" || return 1
  stat=${stat##*) }
  # shellcheck disable=SC2086
  set -- $stat
  start=${20}
  read -r up _ 2>/dev/null < /proc/uptime || return 1
  up=${up%%.*}
  case "$start$up" in ''|*[!0-9]*) return 1 ;; esac
  echo $(( up - start / 100 ))
}

fmt_secs() {
  local s="$1" h m
  h=$((s / 3600)); m=$(( (s % 3600) / 60 )); s=$((s % 60))
  if [ "$h" -gt 0 ]; then printf '%dh %dm' "$h" "$m"
  elif [ "$m" -gt 0 ]; then printf '%dm %ds' "$m" "$s"
  else printf '%ds' "$s"; fi
}

# Last visible lines of the tmux session (plain text, no colours). Empty if there is no tmux session.
# No "cut -c": it counts bytes and would slice multi-byte characters in half (shown as boxes in the app).
preview_text() {
  tmux_session_exists || return 0
  { tmux capture-pane -p -J -t "=${SESSION_NAME}:" -S -40 2>/dev/null \
      || tmux capture-pane -p -J -t "${SESSION_NAME}:" -S -40 2>/dev/null; } \
    | sed '/^[[:space:]]*$/d' | tail -n 12
}

# ---------- newest version on npm ----------

# Prints the newest published version of $PKG_NAME (e.g. 1.4.2), or fails.
resolve_latest() {
  local v=""
  if command -v timeout >/dev/null 2>&1; then
    v=$(timeout 30 npm view "$PKG_NAME" version 2>/dev/null)
  else
    v=$(npm view "$PKG_NAME" version 2>/dev/null)
  fi
  v=$(printf '%s\n' "$v" | tail -n 1 | tr -d '[:space:]')
  case "$v" in
    [0-9]*.[0-9]*.[0-9]*) ;;
    *) return 1 ;;
  esac
  case "$v" in *[!0-9A-Za-z.+-]*) return 1 ;; esac
  printf '%s\n' "$v"
}

# ---------- commands ----------

cmd_run() {
  local owner="" code
  printf '%s\n' "$$" > "$PID_FILE"
  read -r owner 2>/dev/null < "$LOCK_DIR/pid"
  [ "$owner" = "$$" ] && rm -rf "$LOCK_DIR"     # direct mode: we inherited the lock via exec
  trap remove_pid_file EXIT
  # Ctrl+C reaches this shell too. Without a handler, bash kills itself as soon as the child dies
  # from SIGINT, so the "[exited]" line and "Press Enter to close..." below were never reached.
  # A trap (not "ignore") keeps default SIGINT behaviour for npx/node, which are separate processes.
  trap ':' INT
  rm -f "$STATE_DIR/last_exit"
  date +%s > "$STARTED_FILE"     # real wall-clock start; used for uptime and "Last Started"
  cd "${HOME:-/}" 2>/dev/null
  local ver spec
  say "Checking npm for the newest $PKG_NAME ..."
  if ver=$(resolve_latest); then
    spec="$PKG_NAME@$ver"
    printf '%s\n' "$ver" > "$VERSION_FILE"
    say "Newest version: $ver"
  else
    spec="$PKG_NAME@latest"
    rm -f "$VERSION_FILE"
    say "Could not reach npm to look up the version. Letting npx resolve @latest."
  fi
  say
  say "=== StreamBDIX+: running npx --yes --package=$spec $PKG_NAME ==="
  say "(Ctrl+C stops it. Inside tmux, press Ctrl+b then d to detach and leave it running.)"
  say
  npx --yes --package="$spec" "$PKG_NAME"
  code=$?
  printf '%s\n' "$code" > "$STATE_DIR/last_exit"
  remove_pid_file
  say
  say "[StreamBDIX+ exited with code $code]"
  pause
  exit "$code"
}

cmd_start() {
  if ! acquire_lock; then
    say "Another start is already in progress. Not starting a second instance."
    pause
    exit 0
  fi
  trap release_lock EXIT

  if is_running; then
    local pids
    pids=$(collect_pids | tr '\n' ' ')
    release_lock
    trap - EXIT
    say "StreamBDIX+ is already running (PID: ${pids% }). Not starting another instance."
    if attachable; then
      say "Re-attaching to the existing session..."
      sleep 1
      unset TMUX
      exec tmux attach-session -t "=$SESSION_NAME"
    fi
    say "It runs in another Termux session. Open the Termux session list to see it."
    pause
    exit 0
  fi

  command -v node >/dev/null 2>&1 || fail 20 "Node.js not found. In Termux run: pkg install nodejs"
  command -v npx  >/dev/null 2>&1 || fail 21 "npx not found. It ships with npm. In Termux run: pkg install nodejs"

  if have_tmux; then
    # Nothing is running (checked above), so a leftover session is a dead shell. Remove it.
    tmux_session_exists && tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
    # 56 columns: wide enough for URLs on one line; the launcher wraps the text to its own width.
    tmux new-session -d -x 56 -y 40 -s "$SESSION_NAME" -c "${HOME:-/}" \
      "exec $(printf '%q' "$BASH") $(printf '%q' "$SCRIPT_PATH") __run" \
      || fail 31 "Could not create the tmux session."
    local i
    for i in $(seq 1 50); do
      [ -n "$(runner_pid)" ] && break
      sleep 0.1
    done
    if [ -z "$(runner_pid)" ]; then
      tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
      fail 32 "The StreamBDIX+ runner did not start inside tmux."
    fi
    release_lock
    trap - EXIT
    unset TMUX
    exec tmux attach-session -t "=$SESSION_NAME"
  else
    say "Tip: run 'pkg install tmux' so the launcher can re-attach to this session next time."
    trap - EXIT          # exec drops traps anyway; the runner releases the lock
    exec "$BASH" "$SCRIPT_PATH" __run
  fi
}

# Like cmd_start, but never attaches: the tmux session is created detached and this script exits.
# Needs tmux (the launcher only calls it when "TMUX=installed" was reported by status).
cmd_start_bg() {
  if ! acquire_lock; then
    say "Another start is already in progress. Not starting a second instance."
    exit 0
  fi
  trap release_lock EXIT

  if is_running; then
    say "StreamBDIX+ is already running (PID: $(collect_pids | tr '\n' ' ')). Not starting another instance."
    exit 0
  fi

  command -v node >/dev/null 2>&1 || { warn "ERROR: Node.js not found. In Termux run: pkg install nodejs"; exit 20; }
  command -v npx  >/dev/null 2>&1 || { warn "ERROR: npx not found. It ships with npm. In Termux run: pkg install nodejs"; exit 21; }
  have_tmux       || { warn "ERROR: tmux not found. In Termux run: pkg install tmux"; exit 33; }

  tmux_session_exists && tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
  unset TMUX
  tmux new-session -d -x 56 -y 40 -s "$SESSION_NAME" -c "${HOME:-/}" \
    "exec $(printf '%q' "$BASH") $(printf '%q' "$SCRIPT_PATH") __run" \
    || { warn "ERROR: Could not create the tmux session."; exit 31; }
  local i
  for i in $(seq 1 50); do
    [ -n "$(runner_pid)" ] && break
    sleep 0.1
  done
  if [ -z "$(runner_pid)" ]; then
    tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
    warn "ERROR: The StreamBDIX+ runner did not start inside tmux."
    exit 32
  fi
  say "StreamBDIX+ started in the background (tmux session: $SESSION_NAME)."
  exit 0
}

cmd_status() {
  local pids rp pid age last="" np ver now st
  pids=$(collect_pids | tr '\n' ' ')
  rp=$(runner_pid)
  echo "SCRIPT=$SCRIPT_VERSION"
  if command -v node >/dev/null 2>&1; then echo "NODE=ok"; else echo "NODE=missing"; fi
  if command -v npx  >/dev/null 2>&1; then echo "NPX=ok";  else echo "NPX=missing";  fi
  if have_tmux; then echo "TMUX=installed"; else echo "TMUX=missing"; fi
  if [ -n "$pids" ] || [ -n "$rp" ]; then
    echo "STATE=RUNNING"
    pid=${rp:-${pids%% *}}
    now=$(date +%s)
    age=""
    if [ -n "$rp" ] && [ -r "$STARTED_FILE" ]; then
      read -r st 2>/dev/null < "$STARTED_FILE"
      case "$st" in ''|*[!0-9]*) ;; *) [ "$st" -le "$now" ] && age=$(( now - st )) ;; esac
    fi
    # Manual runs have no start file: fall back to /proc (can be off if the device slept).
    [ -n "$age" ] || age=$(proc_age_secs "$pid" 2>/dev/null)
    if [ -n "$age" ] && [ "$age" -ge 0 ] 2>/dev/null; then
      echo "UPTIME=$(fmt_secs "$age")"
      echo "STARTED=$(( now - age ))"
    fi
    np=$(find_node_pids | head -n 1)
    echo "NODE_PID=${np:-${pids%% *}}"
    ver=""
    [ -r "$VERSION_FILE" ] && read -r ver 2>/dev/null < "$VERSION_FILE"
    case "$ver" in ''|*[!0-9A-Za-z.+-]*) ;; *) echo "VERSION=$ver" ;; esac
  else
    echo "STATE=STOPPED"
    [ -r "$STATE_DIR/last_exit" ] && read -r last 2>/dev/null < "$STATE_DIR/last_exit"
    case "$last" in ''|*[!0-9]*) ;; *) echo "LAST_EXIT=$last" ;; esac
  fi
  echo "PIDS=${pids% }"
  if attachable; then echo "ATTACHABLE=yes"; else echo "ATTACHABLE=no"; fi
  echo "@@PREVIEW@@"
  preview_text
  exit 0
}

cmd_stop() {
  local rp pids i
  rp=$(runner_pid)
  pids=$(
    {
      find_node_pids
      [ -n "$rp" ] && descendants_of "$rp"
    } | sort -un | tr '\n' ' '
  )
  if [ -z "${pids// /}" ]; then
    say "StreamBDIX+ is not running."
    tmux_session_exists && tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
    echo "STATE=STOPPED"
    exit 0
  fi
  say "Sending SIGTERM to PID: ${pids% }"
  # shellcheck disable=SC2086
  kill -TERM $pids 2>/dev/null
  for i in $(seq 1 10); do
    sleep 1
    is_running || break
  done
  if is_running; then
    say "StreamBDIX+ did not exit within 10 s. To force it: kill -9 ${pids% }"
    echo "STATE=RUNNING"
    exit 1
  fi
  tmux_session_exists && tmux kill-session -t "=$SESSION_NAME" 2>/dev/null
  say "StreamBDIX+ stopped."
  echo "STATE=STOPPED"
  exit 0
}

# Closes Termux: stops tmux, then kills the Termux app process (the process whose argv[0] is "com.termux").
# Same Android user, so no special permission is needed. Anything still running in Termux ends with it.
cmd_quit() {
  local d pid
  local -a argv
  have_tmux && tmux kill-server 2>/dev/null
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    argv=()
    mapfile -d '' -t argv 2>/dev/null < "$d/cmdline" || continue
    [ "${argv[0]}" = "com.termux" ] && kill -9 "$pid" 2>/dev/null
  done
  exit 0
}

# Prints the newest published version, e.g. "LATEST=1.4.2". Always exits 0; the value is empty on failure.
cmd_latest() {
  local v=""
  v=$(resolve_latest) || v=""
  echo "LATEST=$v"
  exit 0
}

# Asks the local server for /manifest.json and reports how it went. Always exits 0.
# Lines: HEALTH=OK|HTTP|FAIL  HTTP=<status>  MS=<milliseconds>  ADDON=<name version>  ERR=<reason>
cmd_health() {
  local port="${1:-7001}"
  case "$port" in ''|*[!0-9]*) port=7001 ;; esac
  if ! command -v node >/dev/null 2>&1; then
    echo "HEALTH=FAIL"
    echo "ERR=node missing"
    exit 0
  fi
  node -e '
const http = require("http");
const port = Number(process.argv[1]);
const t0 = Date.now();
let done = false;
function out(k, v) { console.log(k + "=" + v); }
function fail(why) { if (done) return; done = true; out("HEALTH", "FAIL"); out("ERR", String(why).replace(/[\r\n]+/g, " ")); }
const req = http.get({ host: "127.0.0.1", port: port, path: "/manifest.json", timeout: 5000 }, function (res) {
  let body = "";
  res.setEncoding("utf8");
  res.on("data", function (c) { if (body.length < 200000) body += c; });
  res.on("end", function () {
    if (done) return;
    done = true;
    const ms = Date.now() - t0;
    let name = "";
    try { const j = JSON.parse(body); name = String(j.name || "") + (j.version ? " " + j.version : ""); } catch (e) {}
    out("HEALTH", res.statusCode === 200 ? "OK" : "HTTP");
    out("HTTP", res.statusCode);
    out("MS", ms);
    if (name) out("ADDON", name.replace(/[\r\n]+/g, " ").trim());
  });
});
req.on("timeout", function () { fail("timeout"); req.destroy(); });
req.on("error", function (e) { fail(e.code || e.message); });
' "$port"
  exit 0
}

net_up() { timeout 3 bash -c 'exec 3<>/dev/tcp/1.1.1.1/53' >/dev/null 2>&1; }

# Used by "Start on boot": give the network a moment to come up, then start detached.
cmd_boot() {
  local i
  for i in $(seq 1 30); do
    net_up && break
    sleep 2
  done
  sleep 3
  cmd_start_bg
}

case "${1:-start}" in
  start)  cmd_start ;;
  start-bg) cmd_start_bg ;;
  quit)   cmd_quit ;;
  status) cmd_status ;;
  stop)   cmd_stop ;;
  __run)  cmd_run ;;
  health) cmd_health "$2" ;;
  latest) cmd_latest ;;
  boot)   cmd_boot ;;
  *)      warn "Usage: $SELF_NAME [start|start-bg|status|stop|quit|health|latest|boot]"; exit 64 ;;
esac
