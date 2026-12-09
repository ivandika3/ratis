#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.


set -eu

DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" >/dev/null 2>&1 && pwd )"
TEST_DIR=$(mktemp -d)
trap 'rm -rf "$TEST_DIR"' EXIT
export TEST_DIR
export REAL_TAR=$(command -v tar)
export REAL_XARGS=$(command -v xargs)
mkdir -p "$TEST_DIR/bin" "$TEST_DIR/payload/spotbugs-4.8.6/bin"
printf '#!/bin/sh\nexit 0\n' > "$TEST_DIR/payload/spotbugs-4.8.6/bin/spotbugs"
"$REAL_TAR" -czf "$TEST_DIR/archive.tgz" -C "$TEST_DIR/payload" spotbugs-4.8.6

cat > "$TEST_DIR/bin/curl" <<'EOF'
#!/usr/bin/env bash
set -eu
printf '%s\n' "$@" > "$TEST_DIR/curl-args"
output=
fail=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --output|-o) output=$2; shift 2 ;;
    --fail|-f) fail=true; shift ;;
    *) shift ;;
  esac
done
emit() {
  if [[ -n "$output" ]]; then "$@" > "$output"; else "$@"; fi
}
case "$CURL_MODE" in
  success) emit cat "$TEST_DIR/archive.tgz" ;;
  http-error)
    emit printf 'HTTP error body, not an archive\n'
    if "$fail"; then exit 22; fi ;;
  interrupted) emit printf 'partial archive\n'; exit 28 ;;
esac
EOF
cat > "$TEST_DIR/bin/tar" <<'EOF'
#!/usr/bin/env bash
printf 'called\n' >> "$TEST_DIR/tar-calls"
if [[ ${TAR_EXIT_CODE:-0} -ne 0 ]]; then exit "$TAR_EXIT_CODE"; fi
exec "$REAL_TAR" "$@"
EOF
# The unchanged installer uses GNU xargs; normalize this option for a macOS test host.
cat > "$TEST_DIR/bin/xargs" <<'EOF'
#!/usr/bin/env bash
if [[ ${1:-} == -0 && ${2:-} == --no-run-if-empty ]]; then
  shift 2
  exec "$REAL_XARGS" -0 "$@"
fi
exec "$REAL_XARGS" "$@"
EOF
chmod +x "$TEST_DIR/bin/"*
export PATH="$TEST_DIR/bin:$PATH"
export SPOTBUGS_VERSION=4.8.6
export INSTALL_SCRIPT="$DIR/../checks/install/spotbugs.sh"

run_install() {
  local expected=$1
  local actual=0
  rm -rf "$TEST_DIR/install"
  mkdir "$TEST_DIR/install"
  : > "$TEST_DIR/tar-calls"
  (
    cd "$TEST_DIR/install"
    # Exercise the installer without Maven, PATH discovery, or the shared tool cache.
    _install_tool() {
      [[ $1 == spotbugs && $2 == spotbugs-4.8.6/bin ]] || return 99
      _install_spotbugs
    }
    source "$INSTALL_SCRIPT"
  ) > "$TEST_DIR/output" 2>&1 || actual=$?
  if [[ $actual -ne $expected ]]; then
    cat "$TEST_DIR/output"
    echo "Expected exit $expected, got $actual for $CURL_MODE" >&2
    exit 1
  fi
}

export CURL_MODE=http-error
run_install 22
[[ ! -s "$TEST_DIR/tar-calls" ]]
[[ -z $(ls -A "$TEST_DIR/install") ]]

export CURL_MODE=interrupted
run_install 28
[[ ! -s "$TEST_DIR/tar-calls" ]]
[[ -z $(ls -A "$TEST_DIR/install") ]]

export CURL_MODE=success
export TAR_EXIT_CODE=7
run_install 7
[[ $(wc -l < "$TEST_DIR/tar-calls") -eq 1 ]]
[[ -z $(ls -A "$TEST_DIR/install") ]]
unset TAR_EXIT_CODE
run_install 0
[[ $(wc -l < "$TEST_DIR/tar-calls") -eq 1 ]]
[[ -x "$TEST_DIR/install/spotbugs-4.8.6/bin/spotbugs" ]]
[[ $(ls -A "$TEST_DIR/install" | wc -l) -eq 1 ]]
for arg in --fail --location --silent --show-error --output; do
  grep -qx -- "$arg" "$TEST_DIR/curl-args"
done
awk 'previous == "--retry" && $0 > 0 { found = 1 } { previous = $0 } END { exit !found }' "$TEST_DIR/curl-args"
awk 'previous == "--retry-delay" && $0 > 0 { found = 1 } { previous = $0 } END { exit !found }' "$TEST_DIR/curl-args"
grep -qx 'https://repo.maven.apache.org/maven2/com/github/spotbugs/spotbugs/4.8.6/spotbugs-4.8.6.tgz' "$TEST_DIR/curl-args"

echo 'SpotBugs installer tests passed'
