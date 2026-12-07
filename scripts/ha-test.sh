#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、ページの作成・読み出しが続けられるか（流れは lib.sh の ha_check）.
# 加えて、全ノードが互いを生存ノードとして知っているか（Cluster）と、ほかのノードでの本文の変更が、
# 同時編集の WebSocket（ページの担当ノードにつながる）に届くか（PgBus の NOTIFY）を確かめる
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
ha_prepare() { WS=$(ha_api POST /api/workspaces "{\"name\":\"HA 試験 $(date +%H%M%S)\"}" | ha_json "d['id']"); }
ha_create() { ha_api POST "/api/workspaces/$WS/pages" "{\"title\":\"$1\"}" | ha_json "d['id']"; }
ha_read() { ha_api GET "/api/pages/$1"; }
ha_count() { ha_api GET "/api/workspaces/$WS/pages" | ha_json "len(d)"; }
ha_extra() {
  echo "== 全ノードが互いを生存ノードとして知っているか"
  local i alive page
  for i in 1 2 3; do
    alive=$(ha_retry ha_api GET /api/admin/cluster | ha_json "d['node'] + ': ' + ' '.join(sorted(d['alive']))")
    echo "$alive"
    [ "${alive#*: }" = "app1 app2 app3" ] || { echo "NG: 生存ノードが揃っていない"; return 1; }
  done
  echo "OK: どのノードも 3 台を知っている"
  echo "== ほかのノードでの本文の変更が、同時編集の WebSocket に届くか"
  page=$(ha_create "同時編集")
  echo "担当ノード: $(ha_api GET "/api/admin/cluster?page=$page" | ha_json "d['owner']")"
  # WebSocket をつないだ後、本文への追記を 3 回続けて送る（ラウンドロビンで 3 台に振られるので、担当でないノードからも送られる）.
  # 届いた Yjs の update（sync の update: 先頭が 0x00 0x02）を数える
  python3 - "$HA_BASE" "$HA_COOKIE" "$page" <<'EOF'
import base64, json, os, socket, sys, time, urllib.parse, urllib.request
base, jar, page = sys.argv[1:4]
u = urllib.parse.urlparse(base)
# curl の Cookie の保存ファイル（Netscape 形式）から Cookie を作る
cookie = "; ".join(
    f[5] + "=" + f[6]
    for f in (l.rstrip("\n").removeprefix("#HttpOnly_").split("\t") for l in open(jar))
    if len(f) == 7 and not f[0].startswith("#"))
s = socket.create_connection((u.hostname, u.port), timeout=15)
key = base64.b64encode(os.urandom(16)).decode()
s.sendall((f"GET /ws/pages/{page} HTTP/1.1\r\nHost: {u.netloc}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
           f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nOrigin: {base}\r\nCookie: {cookie}\r\n\r\n").encode())
buf = b""
while b"\r\n\r\n" not in buf:
    buf += s.recv(4096)
head, buf = buf.split(b"\r\n\r\n", 1)
if b" 101 " not in head.split(b"\r\n")[0]:
    sys.exit("NG: WebSocket につながらない: " + head.split(b"\r\n")[0].decode())

def need(n):
    global buf
    while len(buf) < n:
        b = s.recv(65536)
        if not b:
            raise EOFError("WebSocket が閉じられた")
        buf += b
    out, buf = buf[:n], buf[n:]
    return out

def frame():
    b0, b1 = need(2)
    n = b1 & 0x7F
    if n == 126: n = int.from_bytes(need(2), "big")
    elif n == 127: n = int.from_bytes(need(8), "big")
    return b0 & 0x0F, need(n)

# 最初のまとまり（役割・保存済みの内容）の終わり（sync step 2 の空の印: 00 01 02 00 00）まで読む
while frame() != (2, bytes([0, 1, 2, 0, 0])):
    pass

def append(i):
    body = json.dumps({"mode": "append", "markdown": f"- 追記 {i}"}).encode()
    req = urllib.request.Request(f"{base}/api/pages/{page}/content", data=body, method="POST", headers={
        "Content-Type": "application/json", "Origin": base, "Cookie": cookie, "X-Skiwi": "1"})
    urllib.request.urlopen(req, timeout=15).read()

for i in range(3):
    append(i)
got, end = 0, time.time() + 15
while got < 3 and time.time() < end:
    op, data = frame()
    if op == 2 and data[:2] == bytes([0, 2]):
        got += 1
s.close()
print(f"{'OK' if got >= 3 else 'NG'}: 3 回の追記のうち {got} 回が WebSocket に届いた")
sys.exit(0 if got >= 3 else 1)
EOF
  # 後の件数に入らないよう消す
  ha_api DELETE "/api/pages/$page" >/dev/null
}
ha_check
