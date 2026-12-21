#!/usr/bin/env bash
#
# Run the official MCP conformance server suites against fast-mcp-scala.
#
#   scripts/conformance.sh [jvm|js|native|scala-native] [port] [active|2026|skills]
#
# Boots the cross-platform ConformanceServer (com.tjclp.fastmcp.examples.conformance.*) over
# streamable HTTP, then drives it with the official harness installed from the committed,
# integrity-hashed lockfile in conformance/ (bun install --frozen-lockfile — never bunx). Exit code
# follows the harness (0 = all scored scenarios pass or match the platform baseline; 1 = regression /
# stale baseline), plus the two gates the modes below add on top of it.
#
# Modes: "active" (default) runs the harness's active suite at `--spec-version 2025-11-25` — 31
# scenarios / 73 checks, every one at the 2025-11-25 wire (without the flag harness 0.2.0 targets
# 2026-07-28 only and leaves 11 of them out) — with the per-platform baseline; "2026" runs `--requirements 2026-07-28` —
# exactly the scenarios that revision requires, frozen at its release (37 scored; extension/pending
# scenarios are reported but not scored by the harness) — and is the only mode that sends
# 2026-07-28 requests. The unscored scenarios are gated by this script: the harness's exit code
# ignores them, so that mode also reads its "Not scored for ..." summary and fails when one of them
# fails or when the summary is missing (all of them pass against this server); "skills" runs the
# three Skills extension scenarios (SEP-2640: sep-2640-skills-enumeration, -manifest, -directory),
# which neither of the other modes includes.
# The harness takes one --scenario per run, so that mode starts it three times against the same
# server and fails when any check of any scenario is a FAILURE, a WARNING or SKIPPED, when a
# scenario writes no checks, or when the harness exits non-zero. CI runs all three modes on every platform
# (conformance.yml, native.yml).
#
# Requires: a JDK (jvm) and Bun >= 1.4 (every platform). Bun resolution order: $FAST_MCP_BUN when
# set (must be executable — a bad pin is an error, never a silent fallback), else the Mill-managed
# Bun (fast-mcp-scala.js.bunExecutable — the same SHA-256-verified 1.4.1 that generated
# conformance/bun.lock), else PATH; anything older than 1.4 is refused. The harness is resolved
# ONLY from conformance/package.json + conformance/bun.lock: a run whose resolution differs from the
# committed lock fails before the suite starts. To bump: edit the version in conformance/package.json, then
#   "$(./mill --no-server show fast-mcp-scala.js.bunExecutable | tr -d '"')" install --cwd conformance
# and review the bun.lock diff (it, not package.json, is what --frozen-lockfile enforces).
#
# "native" runs the SAME conformance server compiled to a GraalVM native image
# (fast-mcp-scala.nativeSmoke.http.nativeImage; override with FAST_MCP_NATIVE_BIN) against the
# UNCHANGED jvm baseline — the binary is behaviorally the same server, so any divergence is a
# native-image bug to fix, never a new baseline.
#
# "scala-native" runs it as a Scala Native (LLVM) binary over the java.net.ServerSocket HTTP
# backend (fast-mcp-scala.scalaNative.conformanceLink; override with FAST_MCP_SCALA_NATIVE_BIN),
# again against the jvm baseline: the MCP semantics are the shared handler's, so any divergence is
# a socket-layer bug, never a new baseline.
set -euo pipefail

PLATFORM="${1:-jvm}"
PORT="${2:-8077}"
MODE="${3:-active}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
HARNESS_DIR="$ROOT/conformance"   # committed package.json + bun.lock: the ONLY source of the harness
BUN=""                            # resolved by resolve_bun
BUN_CACHE=""                      # fresh per-run Bun install cache, removed in cleanup
URL="http://127.0.0.1:${PORT}/mcp"
BASELINE="$ROOT/conformance/baseline-${PLATFORM}.yml"
# The GraalVM image (native) and the Scala Native binary (scala-native) serve the SAME shared
# router and streamable-HTTP handler as the JVM, so both are held to the JVM's empty baseline.
case "$PLATFORM" in
  native|scala-native) BASELINE="$ROOT/conformance/baseline-jvm.yml" ;;
esac
LOG="$(mktemp -t fmcp-conf-log.XXXXXX)"
SRV_PID=""
SRV_STOPPED=""
SRV_STOP_SECS=""
ENTRY=""

# Terminate the launched server and record HOW it died: "clean" (exited within 15s of SIGTERM)
# or "hang" (needed SIGKILL). Idempotent; used both on the normal path (so the completed log can
# be inspected afterwards) and from the EXIT trap.
stop_server() {
  [ -n "$SRV_PID" ] || return 0
  kill -TERM "$SRV_PID" 2>/dev/null || true
  local polls=0
  for _ in $(seq 1 30); do
    kill -0 "$SRV_PID" 2>/dev/null || { SRV_STOPPED="clean"; break; }
    sleep 0.5
    polls=$((polls + 1))
  done
  SRV_STOP_SECS="$((polls / 2)).$((polls % 2 * 5))"
  if [ "$SRV_STOPPED" != "clean" ]; then
    SRV_STOPPED="hang"
    kill -9 "$SRV_PID" 2>/dev/null || true
  fi
  wait "$SRV_PID" 2>/dev/null || true
  SRV_PID=""
}

cleanup() {
  stop_server
  [ -n "$ENTRY" ] && rm -f "$ENTRY" 2>/dev/null || true
  [ -n "$BUN_CACHE" ] && rm -rf "$BUN_CACHE" 2>/dev/null || true
}
trap cleanup EXIT

# Pick the Bun that runs the harness (and the JS server). conformance/bun.lock is lockfileVersion 2,
# which Bun < 1.4 cannot read (it prints UnknownLockfileVersion and then 'lockfile had changes'), so
# prefer the Mill-managed 1.4.1 — the binary that generated the lock and that js.test uses — and
# gate the fallbacks on version.
resolve_bun() {
  local b="${FAST_MCP_BUN:-}"
  if [ -n "$b" ] && [ ! -x "$b" ]; then
    # An explicit pin that does not resolve is an error, never a silent fallback to another Bun.
    echo "FAST_MCP_BUN=$b is not executable" >&2
    exit 2
  fi
  if [ -z "$b" ]; then
    b="$(./mill --no-server show fast-mcp-scala.js.bunExecutable 2>/dev/null | tr -d '"' || true)"
  fi
  if [ -z "$b" ] || [ ! -x "$b" ]; then b="$(command -v bun || true)"; fi
  [ -n "$b" ] || { echo "bun not found (Mill-managed, \$FAST_MCP_BUN, or PATH) — cannot install the conformance harness" >&2; exit 2; }
  local v; v="$("$b" --version)"
  case "$v" in
    0.*|1.[0-3].*) echo "bun $v at $b is too old for conformance/bun.lock (lockfileVersion 2 needs Bun >= 1.4); use the Mill-managed Bun or set FAST_MCP_BUN" >&2; exit 2 ;;
  esac
  BUN="$b"
  echo "→ bun $v ($BUN)" >&2
}

# Install the harness from the committed lockfile — never from a floating registry resolution.
#  * --frozen-lockfile does NOT fail when bun.lock is absent: Bun resolves from the registry and
#    installs anyway (rc=0, no lock written). The lock's presence is therefore asserted first.
#  * Bun verifies sha512 only when it EXTRACTS a tarball; a warm ~/.bun/install/cache entry for
#    name@version is reused unverified. A fresh, empty cache per run forces every tarball through
#    the integrity check (~118 small packages; a few seconds).
#  * node_modules is wiped first: a failed install leaves a partial tree behind.
install_harness() {
  if [ ! -s "$HARNESS_DIR/bun.lock" ]; then
    echo "conformance/bun.lock is missing — refusing to resolve the harness from the registry" >&2
    exit 2
  fi
  # Informational only (the lock is authoritative); best-effort so a box without python3 still installs.
  local want; want="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["dependencies"]["@modelcontextprotocol/conformance"])' "$HARNESS_DIR/package.json" 2>/dev/null || echo '?')"
  echo "→ installing conformance harness @${want} (frozen lockfile, fresh install cache)" >&2
  BUN_CACHE="$(mktemp -d -t fmcp-bun-cache.XXXXXX)"
  rm -rf "$HARNESS_DIR/node_modules"
  ( cd "$HARNESS_DIR" && BUN_INSTALL_CACHE_DIR="$BUN_CACHE" "$BUN" install --frozen-lockfile --ignore-scripts --no-summary )
}

# Exec the bin the frozen install put in node_modules/.bin — deterministically that file. `bun run
# conformance` would fall back to a same-named executable on PATH when no package bin matches, and
# `bunx` would auto-install a same-named package from the registry; neither is an acceptable sink.
# The bin's shebang is `#!/usr/bin/env node`, so the harness runs under Node exactly as before.
run_harness() {
  local bin="$HARNESS_DIR/node_modules/.bin/conformance"
  if [ ! -x "$bin" ]; then
    echo "conformance harness bin missing after frozen install ($bin)" >&2
    exit 2
  fi
  ( cd "$HARNESS_DIR" && exec "$bin" "$@" )
}

# Refuse to run if ANYTHING already listens on the port — the readiness poll below would
# otherwise happily bless a foreign server and the suite would test the wrong process.
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then
  exec 3>&- 3<&- 2>/dev/null || true
  echo "port $PORT is already in use — refusing to test an unknown server" >&2
  exit 2
fi

# Resolve Bun and install the pinned harness BEFORE any server starts: a lock/Bun failure then needs
# no teardown and cannot be confused with a server failure.
resolve_bun
install_harness

jvm_classpath() {
  ./mill --no-server show fast-mcp-scala.jvm.runClasspath 2>/dev/null |
    python3 -c "import sys,json,re; print(':'.join(re.sub(r'^q?ref:v\\d+:[0-9a-f]+:','',p) for p in json.load(sys.stdin)),end='')"
}

start_jvm() {
  echo "→ building JVM runtime classpath" >&2
  local cp; cp="$(jvm_classpath)"
  echo "→ launching ConformanceServerJvm on :$PORT" >&2
  java -cp "$cp" com.tjclp.fastmcp.examples.conformance.ConformanceServerJvm "$PORT" >"$LOG" 2>&1 &
  SRV_PID=$!
}

start_js() {
  echo "→ linking JS (fastLinkJS)" >&2
  ./mill --no-server fast-mcp-scala.js.fastLinkJS >/dev/null 2>&1
  local dest; dest="$(./mill --no-server show fast-mcp-scala.js.fastLinkJS 2>/dev/null |
    python3 -c "import sys,json,re; print(re.sub(r'^ref:v\\d+:[0-9a-f]+:','',json.load(sys.stdin)['dest']))")"
  ENTRY="$(mktemp -t fmcp-conf-entry.XXXXXX).mjs"
  printf 'import { startConformance } from "%s/main.js";\nstartConformance(Number(process.argv[2] ?? %s));\n' "$dest" "$PORT" >"$ENTRY"
  echo "→ launching ConformanceServerJs on :$PORT (Bun)" >&2
  "$BUN" run "$ENTRY" "$PORT" >"$LOG" 2>&1 &
  SRV_PID=$!
}

start_native() {
  local bin="${FAST_MCP_NATIVE_BIN:-}"
  if [ -z "$bin" ]; then
    echo "→ building native ConformanceServer (GraalVM)" >&2
    # The output is kept, and shown when the build fails: discarded, a failure here ended the
    # script (set -e) with no message at all.
    if ! ./mill --no-server fast-mcp-scala.nativeSmoke.http.nativeImage >"$LOG.build" 2>&1; then
      echo "native image build failed; last lines:" >&2
      tail -n 60 "$LOG.build" >&2
      exit 1
    fi
    bin="$(./mill --no-server show fast-mcp-scala.nativeSmoke.http.nativeImage 2>/dev/null |
      python3 -c "import sys,json,re; print(re.sub(r'^q?ref:v\\d+:[0-9a-f]+:','',json.load(sys.stdin)))")"
  fi
  [ -x "$bin" ] || { echo "native binary not found/executable: $bin" >&2; exit 1; }
  echo "→ launching native ConformanceServer on :$PORT ($bin)" >&2
  "$bin" "$PORT" >"$LOG" 2>&1 &
  SRV_PID=$!
}

start_scala_native() {
  local bin="${FAST_MCP_SCALA_NATIVE_BIN:-}"
  if [ -z "$bin" ]; then
    echo "→ linking Scala Native ConformanceServer (LLVM)" >&2
    ./mill --no-server fast-mcp-scala.scalaNative.conformanceLink >/dev/null 2>&1
    bin="$(./mill --no-server show fast-mcp-scala.scalaNative.conformanceLink 2>/dev/null |
      python3 -c "import sys,json,re; print(re.sub(r'^q?ref:v\\d+:[0-9a-f]+:','',json.load(sys.stdin)))")"
  fi
  [ -x "$bin" ] || { echo "scala-native binary not found/executable: $bin" >&2; exit 1; }
  echo "→ launching Scala Native ConformanceServer on :$PORT ($bin)" >&2
  "$bin" "$PORT" >"$LOG" 2>&1 &
  SRV_PID=$!
}

# The Skills extension scenarios (SEP-2640) of the pinned harness. They are tagged [extension]: the
# active suite and the 2026-07-28 requirement set leave them out, so they are named here.
SKILLS_SCENARIOS="sep-2640-skills-enumeration sep-2640-skills-manifest sep-2640-skills-directory"

# Run each skills scenario and judge it from the checks.json the harness writes. The harness's own
# exit code is 0 for a scenario that only warns, so the result file is what is gated on: every
# check must be SUCCESS (INFO entries carry no verdict). A SKIPPED check fails the mode too: the
# scenarios skip their checks when the server does not declare the extension or directoryRead, and
# the fixture declares both, so a skip means the gate stopped testing something.
run_skills() {
  local out rc=0 scenario
  out="$(mktemp -d -t fmcp-conf-skills.XXXXXX)"
  for scenario in $SKILLS_SCENARIOS; do
    local dir="$out/$scenario" hrc=0
    mkdir -p "$dir"
    run_harness server --url "$URL" --scenario "$scenario" -o "$dir" || hrc=$?
    python3 - "$scenario" "$dir" "$hrc" <<'PY' || rc=1
import glob, json, sys
scenario, directory, harness_rc = sys.argv[1], sys.argv[2], int(sys.argv[3])
files = glob.glob(f"{directory}/server-{scenario}-*/checks.json")
checks = [c for f in files for c in json.load(open(f))]
count = lambda status: sum(1 for c in checks if c.get("status") == status)
passed, failed, warned, skipped = count("SUCCESS"), count("FAILURE"), count("WARNING"), count("SKIPPED")
print(f"skills: {scenario}: {passed} passed, {failed} failed, {warned} warnings, {skipped} skipped (harness exit {harness_rc})")
for c in checks:
    if c.get("status") in ("FAILURE", "WARNING", "SKIPPED"):
        print(f"skills:   {c.get('status')} {c.get('id')}: {c.get('errorMessage', '')}")
ok = harness_rc == 0 and passed > 0 and failed == 0 and warned == 0 and skipped == 0
if not files:
    print(f"skills:   the harness wrote no checks.json for {scenario}")
sys.exit(0 if ok else 1)
PY
  done
  rm -rf "$out"
  return "$rc"
}

# The 2026-07-28 requirement set. The harness scores 37 scenarios and exits by them; the extension
# and pending scenarios it also runs are "not scored", and it prints
#   Not scored for 2026-07-28: <n> scenario(s) run, <m> failing. These do not affect conformance.
# followed by one line per scenario. All of them pass against this server, so a failing one is a
# regression and fails the mode. So does a run without that summary: the gate must not turn into
# nothing when a harness bump rewords it.
run_2026() {
  local out dir rc=0
  out="$(mktemp -t fmcp-conf-2026.XXXXXX)"
  dir="$(mktemp -d -t fmcp-conf-2026-checks.XXXXXX)"
  run_harness server --url "$URL" --requirements 2026-07-28 -o "$dir" | tee "$out" || rc=$?
  python3 - "$out" "$dir" <<'PY' || rc=1
import glob, json, re, sys
text = re.sub(r"\x1b\[[0-9;]*m", "", open(sys.argv[1], errors="replace").read())
summary = re.search(r"^Not scored for \S+: (\d+) scenario\(s\) run, (\d+) failing", text, re.M)
if not summary:
    print("2026: the harness printed no 'Not scored for ...' summary; the unscored scenarios cannot be gated")
    sys.exit(1)
ran, failing = int(summary.group(1)), int(summary.group(2))
failed = re.findall(r"^\s+✗ (\S+)", text[summary.end():], re.M)
print(f"2026: unscored scenarios: {ran} run, {failing} failing")
for name in failed:
    print(f"2026:   FAILURE {name}")
# The harness prints "<n> passed, 0 failed" and a tick for a scenario whose checks were all
# SKIPPED, so a skipped check looks like a pass. Every skip must be one this list explains.
EXPECTED_SKIPS = {
    # A stub in the harness itself: it never contacts the server (pending its rewrite against
    # subscriptions/listen). Pushing notifications/tasks is optional in SEP-2663.
    "tasks-status-notifications",
    # The server declares no tools/prompts listChanged capability, so there is nothing to observe.
    "sep-2575-server-sends-tools-list-changed-on-subscription",
    "sep-2575-server-sends-prompts-list-changed-on-subscription",
}
files = glob.glob(f"{sys.argv[2]}/**/checks.json", recursive=True)
if not files:
    print("2026: the harness wrote no checks.json; skipped checks cannot be gated")
    sys.exit(1)
skipped = sorted({c.get("id") for f in files for c in json.load(open(f)) if c.get("status") == "SKIPPED"})
unexpected = [s for s in skipped if s not in EXPECTED_SKIPS]
stale = sorted(EXPECTED_SKIPS - set(skipped))
print(f"2026: skipped checks: {len(skipped)} ({len(unexpected)} unexpected)")
for name in unexpected:
    print(f"2026:   SKIPPED {name}: not in EXPECTED_SKIPS (scripts/conformance.sh)")
for name in stale:
    print(f"2026:   EXPECTED_SKIPS lists {name}, which was not skipped; remove it")
sys.exit(1 if failing or failed or ran == 0 or unexpected or stale else 0)
PY
  rm -rf "$out" "$dir"
  return "$rc"
}

case "$PLATFORM" in
  jvm) start_jvm ;;
  js) start_js ;;
  native) start_native ;;
  scala-native) start_scala_native ;;
  *) echo "usage: $0 [jvm|js|native|scala-native] [port] [active|2026|skills]" >&2; exit 2 ;;
esac

echo "→ waiting for $URL" >&2
for i in $(seq 1 90); do
  # The child must still be alive AND answering — a dead child with a lingering listener (or a
  # foreign process) must never pass readiness.
  if ! kill -0 "$SRV_PID" 2>/dev/null; then
    echo "server process died during startup; log:" >&2; cat "$LOG" >&2; exit 1
  fi
  curl -s -o /dev/null "$URL" 2>/dev/null && break
  if [ "$i" -eq 90 ]; then echo "server failed to start; log:" >&2; cat "$LOG" >&2; exit 1; fi
  sleep 0.5
done

set +e
case "$MODE" in
  active)
    echo "→ conformance active suite ($PLATFORM, baseline $(basename "$BASELINE"))" >&2
    run_harness server --url "$URL" --suite active --spec-version 2025-11-25 --expected-failures "$BASELINE"
    ;;
  2026)
    echo "→ conformance 2026-07-28 requirements ($PLATFORM)" >&2
    run_2026
    ;;
  skills)
    echo "→ conformance skills extension scenarios ($PLATFORM)" >&2
    run_skills
    ;;
  *) echo "usage: $0 [jvm|js|native|scala-native] [port] [active|2026|skills]" >&2; exit 2 ;;
esac
RC=$?
set -e
# Terminate BEFORE inspecting the log, so teardown-time failures are gated too.
stop_server
echo "→ server log: $LOG" >&2
# Shutdown must actually work, on every platform: a server that survives 15s of SIGTERM is a bug
# whatever the suite said (GH #113 C3.10 — this used to be checked for the two native binaries
# only, so a JVM or Bun server pinned by a live SSE stream or a dead event loop passed the gate).
# GraalVM needs its exit handlers for this (the default for executables since GraalVM 25;
# --install-exit-handlers on older releases). Dead event loops deadlocking shutdown was exactly
# the failure SharedArenaSupport fixed. Scala Native relies on the OS default action.
if [ "$SRV_STOPPED" = "hang" ]; then
  echo "$PLATFORM FAIL: server did not exit within 15s of SIGTERM (suite verdict: $RC)" >&2
  exit 1
fi
echo "→ $PLATFORM server exited within ${SRV_STOP_SECS}s of SIGTERM" >&2
# A clean SIGTERM is not an error: the server must not log its own shutdown interrupt at ERROR
# (GH #114 D3.13 — `level=ERROR ... InterruptedException: Interrupted by thread zio-fiber-…`, one
# line per shutdown, which trips log alerting on hosted deployments).
if grep -q "level=ERROR.*InterruptedException" "$LOG"; then
  echo "$PLATFORM FAIL: the server logged its shutdown interrupt at ERROR (suite verdict: $RC)" >&2
  grep -m1 "level=ERROR.*InterruptedException" "$LOG" | cut -c1-400 >&2
  exit 1
fi
if [ "$PLATFORM" = "native" ]; then
  # Native binaries can shed threads on GraalVM UnsupportedFeatureError while the suite still
  # passes on the surviving event loops — treat any such error as a failure.
  if grep -q "UnsupportedFeatureError" "$LOG"; then
    echo "native FAIL: UnsupportedFeatureError in server log (suite verdict: $RC)" >&2
    grep -m1 -A3 "UnsupportedFeatureError" "$LOG" >&2
    exit 1
  fi
fi
exit "$RC"
