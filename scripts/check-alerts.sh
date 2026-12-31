#!/usr/bin/env bash
# Giết từng thứ của bản tách và xem thư cảnh báo nào tới, sau bao lâu (ADR-0030). Stack riêng, hộp thư riêng, xoá khi xong; không gửi thư ra ngoài.
# Chạy ./gradlew bootJar trước. Cần ~5 GB RAM trống.
#   services   inventory, gateway, redpanda, postgres, watchdog cùng chết rồi sống lại (~3 phút)
#   watchers   prometheus chết, rồi alertmanager chết (~2 phút)
#   mail       hòm thư chết: cảnh báo phải tới kênh chat, kèm tin nói hòm thư hỏng (~2,5 phút)
#   all        cả bản tách chết, trong lúc nhịp tim bị chặn ở Alertmanager (~4 phút)
set -euo pipefail
cd "$(dirname "$0")/.."
export PARTS=${PARTS:-"services watchers mail all"} COMPOSE_PROJECT_NAME=ticketing-check-alerts COMPOSE_PROFILES=split
export GATEWAY_PORT=28080 POSTGRES_PORT=28432 REDIS_PORT=28379 REDPANDA_PORT=28092 PROMETHEUS_PORT=28090 ALERTMANAGER_PORT=28093 MAILPIT_PORT=28025
# Đè lên .env: bài thử không được gửi thư cho người trực thật
export ALERT_EMAIL=on-call@example.invalid SMTP_HOST=mailpit:1025 SMTP_FROM=alerts@example.invalid SMTP_TLS=false SMTP_USER="" SMTP_PASSWORD="" HEARTBEAT_URL="" ALERT_CHAT_URL=http://chat:8080/
export CORE_CPUS=1.5 INVENTORY_CPUS=1.5 QUEUE_CPUS=1.5 REDIS_MEMORY=512m
trap 'docker rm -f "$COMPOSE_PROJECT_NAME-chat-1" >/dev/null 2>&1; docker compose down -v --rmi local >/dev/null 2>&1' EXIT
docker compose up -d --build postgres redis redpanda postgres-exporter redis-exporter prometheus alertmanager mailpit watchdog core inventory queue gateway >/dev/null 2>&1 \
  || { docker compose ps -a; exit 1; }
# Kênh chat giả: in ra dòng đầu của mỗi tin
docker run -d --name "$COMPOSE_PROJECT_NAME-chat-1" --network "${COMPOSE_PROJECT_NAME}_default" --network-alias chat --init python:3.12-alpine python3 -uc '
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
    def do_POST(self):
        m = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        print(m["attachments"][0]["title"] if m.get("attachments") else m["text"].split(chr(10))[0])
        self.send_response(200); self.end_headers(); self.wfile.write(b"ok")
    def log_message(self, *a): pass
HTTPServer(("", 8080), H).serve_forever()' >/dev/null
sleep 45   # Prometheus tìm thấy các service qua DNS (30 giây một lần), và nhịp tim đầu tiên đi hết đường

python3 - <<'PY'
import json, os, subprocess, sys, time, urllib.request
PROJECT, PARTS, failed = os.environ["COMPOSE_PROJECT_NAME"], os.environ["PARTS"].split(), False
def mails():
    url = f"http://localhost:{os.environ['MAILPIT_PORT']}/api/v1/messages?limit=200"
    return [(m["ID"], m["Subject"]) for m in reversed(json.load(urllib.request.urlopen(url))["messages"])]
def chats():
    out = subprocess.run(["docker", "logs", f"{PROJECT}-chat-1"], capture_output=True, text=True, check=True).stdout
    return list(enumerate(out.splitlines()))
def do(verb, *names):
    for p in [subprocess.Popen(["docker", verb, f"{PROJECT}-{n}-1"], stdout=subprocess.DEVNULL) for n in names]:
        p.wait()
seen, inbox = {i for i, _ in mails()}, mails
if seen: sys.exit(f"Chưa giết gì mà đã có thư: {mails()}")
def expect(title, seconds, *words):
    """Mỗi từ khoá đúng một thư, và không có thư nào khác."""
    global failed
    t0, left, extra = time.time(), list(words), []
    print(f"\n== {title}", flush=True)
    while left and time.time() - t0 < seconds:
        for i, subject in inbox():
            if i in seen: continue
            seen.add(i)
            print(f"  {time.time() - t0:5.1f}s  {subject}", flush=True)
            hit = next((w for w in left if w in subject), None)
            left.remove(hit) if hit else extra.append(subject)
        time.sleep(0.5)
    if left or extra:
        failed = True
        print(f"  SAI: thiếu {left}, thừa {extra}", flush=True)

if "services" in PARTS:
    dead = ("Postgres", "gateway", "inventory", "Redpanda", "canh")
    do("kill", "inventory", "gateway", "redpanda", "postgres", "watchdog")
    expect("giết inventory, gateway, redpanda, postgres, watchdog", 130, *dead)
    do("start", "postgres", "redpanda", "watchdog"); time.sleep(5); do("start", "inventory", "gateway")
    expect("bật lại", 180, *dead)
if "watchers" in PARTS:
    for name, words in (("prometheus", "Prometheus đã chết"), ("alertmanager", "Alertmanager đã chết")):
        do("kill", name); expect(f"giết {name}", 90, words)
        do("start", name); expect("bật lại", 60, "[đã hết]")
    time.sleep(25)
if "mail" in PARTS:
    inbox, seen = chats, {i for i, _ in chats()}
    if "watchers" in PARTS or "services" in PARTS:   # cùng những tin đó cũng phải đã vào kênh chat
        print(f"\nkênh chat đã nhận {len(seen)} tin trước khi hòm thư chết")
        failed |= not seen
    do("kill", "mailpit", "inventory")
    expect("giết hòm thư và inventory, xem kênh chat", 150, "inventory", "không gửi được qua email")
    do("kill", "alertmanager"); expect("giết alertmanager", 90, "Alertmanager đã chết")
    # Alertmanager bị giết thì quên đã báo những gì, nên hai chuyện đang có được nhắc lại
    do("start", "alertmanager"); expect("bật lại", 90, "[đã hết] Prometheus", "inventory", "không gửi được qua email")
    do("start", "mailpit", "inventory")
    time.sleep(90)
    inbox, seen = mails, {i for i, _ in mails()}
if "all" in PARTS:
    subprocess.run(["docker", "exec", f"{PROJECT}-alertmanager-1", "amtool", "--alertmanager.url=http://localhost:9093", "silence", "add", "alertname=Watchdog",
                    "-d", "1h", "-c", "check-alerts", "-a", "check-alerts"], check=True, stdout=subprocess.DEVNULL)
    do("kill", "core", "inventory", "queue", "gateway")
    expect("giết cả bản tách, và chặn nhịp tim", 290, "Không còn app nào", "không đi hết đường")
sys.exit(1 if failed else 0)
PY
