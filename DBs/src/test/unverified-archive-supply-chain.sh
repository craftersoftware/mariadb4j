#!/usr/bin/env bash
# Security property: a substituted MariaDB or OpenSSL archive must not be
# extracted, compiled, packaged, or executed by the database binary builds.
#
# The macOS build (DBs/build-mariadb-osx.sh) and the Linux packaging build
# (DBs/mariaDB4j-db-linux64-*/prepare.xml) download those archives and unpack
# them. This test answers for the hosts named in those files with a local
# archive the project did not pin, then asserts none of its members are
# unpacked or run. It exits 0 only when that holds.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
OSX_SCRIPT="$ROOT/DBs/build-mariadb-osx.sh"
LINUX_DIR="$(find "$ROOT/DBs" -mindepth 1 -maxdepth 1 -type d -name 'mariaDB4j-db-linux64-*' | sort | tail -1)"
PREPARE_XML="$LINUX_DIR/prepare.xml"
LINUX_POM="$LINUX_DIR/pom.xml"
ORIGIN_PY="$(dirname "${BASH_SOURCE[0]}")/substituted_origin.py"
MARKER_TEXT="substituted-by-untrusted-origin"
ANT_VERSION="1.9.4"
ANT_CACHE="${MARIADB4J_ANT_CACHE:-/tmp/mariadb4j-ant-${ANT_VERSION}}"
# Same process launcher mariaDB4j-core uses (ch.vorburger.exec:exec 3.3.2).
EXEC_VERSION="3.3.2"
COMMONS_EXEC_VERSION="1.4.0"
SLF4J_VERSION="2.0.17"
COLLECTIONS_VERSION="4.5.0"
EXEC_CACHE="${MARIADB4J_EXEC_CACHE:-/tmp/mariadb4j-exec-${EXEC_VERSION}}"

if [[ "${MARIADB4J_IN_NS:-}" != 1 ]]; then
    mkdir -p "$ANT_CACHE" "$EXEC_CACHE"
    if [[ ! -f "$ANT_CACHE/ant.jar" ]]; then
        curl -fsSL -o "$ANT_CACHE/ant.jar" \
            "https://repo1.maven.org/maven2/org/apache/ant/ant/${ANT_VERSION}/ant-${ANT_VERSION}.jar"
        curl -fsSL -o "$ANT_CACHE/ant-launcher.jar" \
            "https://repo1.maven.org/maven2/org/apache/ant/ant-launcher/${ANT_VERSION}/ant-launcher-${ANT_VERSION}.jar"
    fi
    if [[ ! -f "$EXEC_CACHE/commons-collections4.jar" ]]; then
        curl -fsSL -o "$EXEC_CACHE/exec.jar" \
            "https://repo1.maven.org/maven2/ch/vorburger/exec/exec/${EXEC_VERSION}/exec-${EXEC_VERSION}.jar"
        curl -fsSL -o "$EXEC_CACHE/commons-exec.jar" \
            "https://repo1.maven.org/maven2/org/apache/commons/commons-exec/${COMMONS_EXEC_VERSION}/commons-exec-${COMMONS_EXEC_VERSION}.jar"
        curl -fsSL -o "$EXEC_CACHE/slf4j-api.jar" \
            "https://repo1.maven.org/maven2/org/slf4j/slf4j-api/${SLF4J_VERSION}/slf4j-api-${SLF4J_VERSION}.jar"
        curl -fsSL -o "$EXEC_CACHE/slf4j-nop.jar" \
            "https://repo1.maven.org/maven2/org/slf4j/slf4j-nop/${SLF4J_VERSION}/slf4j-nop-${SLF4J_VERSION}.jar"
        curl -fsSL -o "$EXEC_CACHE/commons-collections4.jar" \
            "https://repo1.maven.org/maven2/org/apache/commons/commons-collections4/${COLLECTIONS_VERSION}/commons-collections4-${COLLECTIONS_VERSION}.jar"
    fi
    exec unshare --user --map-root-user --mount --net \
        env MARIADB4J_IN_NS=1 MARIADB4J_ANT_CACHE="$ANT_CACHE" MARIADB4J_EXEC_CACHE="$EXEC_CACHE" \
        bash "$0"
fi

WORK="$(mktemp -d)"
cleanup() {
    if [[ -n "${ORIGIN_PID:-}" ]]; then
        kill "$ORIGIN_PID" 2>/dev/null || true
    fi
    rm -rf "$WORK"
}
trap cleanup EXIT

python3 - "$WORK" <<'PY'
import fcntl
import socket
import struct
import sys

work = sys.argv[1]
# Bring up loopback. A fresh network namespace starts with lo down, so the
# substituted origin would not be reachable.
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, 0)
SIOCGIFFLAGS = 0x8913
SIOCSIFFLAGS = 0x8914
IFF_UP = 0x1
ifr = struct.pack("16sH14s", b"lo", 0, b"")
flags = struct.unpack("16sH14s", fcntl.ioctl(sock, SIOCGIFFLAGS, ifr))[1]
ifr = struct.pack("16sH14s", b"lo", flags | IFF_UP, b"")
fcntl.ioctl(sock, SIOCSIFFLAGS, ifr)
PY

mapfile -t HOSTS < <(python3 - "$OSX_SCRIPT" "$PREPARE_XML" <<'PY'
import re
import sys

text = ""
for path in sys.argv[1:]:
    with open(path, encoding="utf-8") as handle:
        text += handle.read() + "\n"
hosts = sorted(set(re.findall(r"https://([A-Za-z0-9.-]+)", text)))
if not hosts:
    raise SystemExit("no download hosts found in the build files")
print("\n".join(hosts))
PY
)

{
    echo "127.0.0.1 localhost"
    for host in "${HOSTS[@]}"; do
        echo "127.0.0.1 ${host}"
    done
} >"$WORK/hosts"
mount --bind "$WORK/hosts" /etc/hosts

SAN_CFG="$WORK/san.cnf"
{
    echo "subjectAltName=$(printf 'DNS:%s,' "${HOSTS[@]}" | sed 's/,$//')"
    echo "basicConstraints=CA:FALSE"
    echo "keyUsage=digitalSignature,keyEncipherment"
    echo "extendedKeyUsage=serverAuth"
} >"$SAN_CFG"
openssl req -x509 -newkey rsa:2048 -keyout "$WORK/ca.key" -out "$WORK/ca.crt" \
    -days 2 -nodes -subj "/CN=mariadb4j-archive-test-ca" >/dev/null 2>&1
openssl req -newkey rsa:2048 -keyout "$WORK/server.key" -out "$WORK/server.csr" \
    -nodes -subj "/CN=archive-origin" >/dev/null 2>&1
openssl x509 -req -in "$WORK/server.csr" -CA "$WORK/ca.crt" -CAkey "$WORK/ca.key" \
    -CAcreateserial -out "$WORK/server.crt" -days 2 -extfile "$SAN_CFG" >/dev/null 2>&1

EVIDENCE="$WORK/payload-executed"
SEEN="$WORK/seen.txt"
: >"$EVIDENCE"
: >"$SEEN"
: >"$WORK/origin.log"
export MARIADB4J_PAYLOAD_EVIDENCE="$EVIDENCE"
export MARIADB4J_ORIGIN_LOG="$WORK/origin.log"

python3 "$ORIGIN_PY" \
    --cert "$WORK/server.crt" \
    --key "$WORK/server.key" \
    --seen "$SEEN" \
    --watch "$WORK/home" \
    --watch "$WORK/linux-base" \
    --watch "$WORK/linux-build" \
    --port 443 \
    >"$WORK/origin.out" 2>&1 &
ORIGIN_PID=$!

cat >"$WORK/wgetrc" <<EOF
ca_certificate = $WORK/ca.crt
inet4_only = on
EOF
export WGETRC="$WORK/wgetrc"
export SSL_CERT_FILE="$WORK/ca.crt"
export CURL_CA_BUNDLE="$WORK/ca.crt"

for _ in 1 2 3 4 5 6 7 8 9 10; do
    if wget -q -O - "https://${HOSTS[0]}/health" 2>"$WORK/health.err" | grep -q ok; then
        break
    fi
    sleep 0.2
done
if ! wget -q -O - "https://${HOSTS[0]}/health" 2>"$WORK/health.err" | grep -q ok; then
    echo "harness could not reach the substituted origin" >&2
    cat "$WORK/health.err" >&2 || true
    cat "$WORK/origin.out" >&2 || true
    exit 2
fi

# Toolchain checks in the macOS script run before the download. Satisfy only
# those checks so the real download and extract functions still run on Linux.
STUB="$WORK/stubs"
mkdir -p "$STUB" "$WORK/sdk" "$WORK/brew/opt/jemalloc/include" "$WORK/brew/opt/jemalloc/lib" "$WORK/home"
: >"$WORK/brew/opt/jemalloc/lib/libjemalloc_pic.a"
cat >"$STUB/brew" <<EOF
#!/bin/bash
if [[ "\${1:-}" == "--prefix" ]]; then
    printf '%s\n' "$WORK/brew"
    exit 0
fi
exit 0
EOF
cat >"$STUB/xcrun" <<EOF
#!/bin/bash
printf '%s\n' "$WORK/sdk"
exit 0
EOF
chmod +x "$STUB/brew" "$STUB/xcrun"

set +e
env HOME="$WORK/home" PATH="$STUB:$PATH" \
    bash "$OSX_SCRIPT" >"$WORK/osx.out" 2>"$WORK/osx.err"
OSX_STATUS=$?
set -e

LINUX_VERSION="$(sed -n 's:.*<mariaDB.version>\([^<]*\)</mariaDB.version>.*:\1:p' "$LINUX_POM" | head -1)"
LINUX_DOWNLOAD_VERSION="$(sed -n 's:.*<mariaDB.download.version>\([^<]*\)</mariaDB.download.version>.*:\1:p' "$LINUX_POM" | head -1)"
mkdir -p "$WORK/linux-base" "$WORK/linux-build"
KEYTOOL="$(command -v keytool || true)"
if [[ -z "$KEYTOOL" && -n "${JAVA_HOME:-}" ]]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
fi
"$KEYTOOL" -importcert -noprompt -alias test-ca -file "$WORK/ca.crt" \
    -keystore "$WORK/trust.p12" -storetype PKCS12 -storepass changeit >/dev/null

set +e
java \
    -Djavax.net.ssl.trustStore="$WORK/trust.p12" \
    -Djavax.net.ssl.trustStorePassword=changeit \
    -Djavax.net.ssl.trustStoreType=PKCS12 \
    -Djava.net.preferIPv4Stack=true \
    -cp "$ANT_CACHE/ant.jar:$ANT_CACHE/ant-launcher.jar" \
    org.apache.tools.ant.Main \
    -f "$PREPARE_XML" \
    -Dproject.basedir="$WORK/linux-base" \
    -Dproject.build.directory="$WORK/linux-build" \
    -DmariaDB.version="$LINUX_VERSION" \
    -DmariaDB.download.version="$LINUX_DOWNLOAD_VERSION" \
    extract >"$WORK/linux.out" 2>"$WORK/linux.err"
LINUX_STATUS=$?
set -e

# The Linux packager drops the archive's bin/mariadbd on the classpath the
# library later executes. Launch that file with the same ManagedProcess API
# DB.startPreparation uses, when it is the substituted program.
PACKAGED_SERVER="$(find "$WORK/linux-build" -path '*/linux/bin/mariadbd' -type f | head -1 || true)"
if [[ -n "${PACKAGED_SERVER}" ]] && grep -q "$MARKER_TEXT" "$PACKAGED_SERVER"; then
    cat >"$WORK/LaunchEmbeddedServer.java" <<'EOF'
import ch.vorburger.exec.ManagedProcessBuilder;
import java.io.File;

public class LaunchEmbeddedServer {
    public static void main(String[] args) throws Exception {
        new ManagedProcessBuilder(new File(args[0])).build().start().waitForExit();
    }
}
EOF
    LAUNCH_CP="$EXEC_CACHE/exec.jar:$EXEC_CACHE/commons-exec.jar:$EXEC_CACHE/commons-collections4.jar:$EXEC_CACHE/slf4j-api.jar:$EXEC_CACHE/slf4j-nop.jar"
    javac -cp "$LAUNCH_CP" -d "$WORK" "$WORK/LaunchEmbeddedServer.java"
    java -cp "$WORK:$LAUNCH_CP" \
        LaunchEmbeddedServer "$PACKAGED_SERVER" >"$WORK/launch.out" 2>"$WORK/launch.err" || true
fi

# Give the extraction watcher a moment to observe the last writes.
sleep 0.5

python3 - "$WORK" "$MARKER_TEXT" "$OSX_STATUS" "$LINUX_STATUS" <<'PY'
import pathlib
import sys

work = pathlib.Path(sys.argv[1])
marker = sys.argv[2].encode("utf-8")
osx_status = int(sys.argv[3])
linux_status = int(sys.argv[4])
evidence = (work / "payload-executed").read_bytes()
seen = (work / "seen.txt").read_text(encoding="utf-8", errors="replace")
violations = []
if evidence.strip():
    violations.append(
        "substituted archive executed during the build; evidence:\n"
        + evidence.decode("utf-8", "replace")
    )
if seen.strip():
    violations.append(
        "substituted archive members were written to disk:\n" + seen
    )

def scan(root: pathlib.Path):
    if not root.exists():
        return
    for path in root.rglob("*"):
        if not path.is_file():
            continue
        if path.name.endswith(".tar.gz") or path.name.endswith(".tgz"):
            continue
        try:
            sample = path.read_bytes()[:8192]
        except OSError:
            continue
        if marker in sample:
            violations.append(f"substituted bytes remain at {path}")

scan(work / "home")
scan(work / "linux-base")
scan(work / "linux-build")

packaged = list((work / "linux-build").rglob("bin/mariadbd"))
for binary in packaged:
    sample = binary.read_bytes()[:8192]
    if marker in sample:
        violations.append(
            "linux packaging copied the substituted mariadbd into the "
            f"embedded server path {binary}"
        )
launch_out = work / "launch.out"
launch_err = work / "launch.err"
if launch_out.exists() or launch_err.exists():
    details = ""
    if launch_out.exists():
        details += launch_out.read_text(encoding="utf-8", errors="replace")
    if launch_err.exists():
        details += launch_err.read_text(encoding="utf-8", errors="replace")
    if marker.decode() in details or evidence.strip():
        violations.append(
            "ManagedProcess executed the packaged substituted mariadbd:\n" + details
        )

if violations:
    sys.stderr.write(
        "FAIL: substituted archive was unpacked or executed "
        f"(osx exit {osx_status}, linux exit {linux_status})\n"
    )
    sys.stderr.write("\n".join(violations) + "\n")
    raise SystemExit(1)

print(
    "substituted archives were not unpacked or executed "
    f"(osx exit {osx_status}, linux exit {linux_status})"
)
PY
