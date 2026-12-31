"""Canh Prometheus và Alertmanager (ADR-0030). Chúng chết thì không cảnh báo nào đi được nữa, nên ở đây gửi thẳng: qua SMTP, và vào kênh chat nếu có ALERT_CHAT_URL.

Hai cách nhìn:
- hỏi /-/healthy của từng bên: thấy nhanh bên nào chết;
- cảnh báo `Watchdog` luôn kêu, đi hết đường Prometheus → Alertmanager → POST /beat: thấy cả khi hai bên còn sống mà cảnh báo không đi tới nơi.
Còn cả máy cùng chết thì phải có người ở ngoài: đặt HEARTBEAT_URL, nơi đó báo khi không nhận được nhịp nữa.
"""
import json
import os
import smtplib
import threading
import time
import urllib.request
from email.message import EmailMessage
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEAD_AFTER = 30       # giây không trả lời. Khởi động lại bình thường thì ngắn hơn
CHAIN_AFTER = 180     # Prometheus gửi lại cảnh báo mỗi phút, Alertmanager gửi tiếp mỗi 15-30 giây
REPEAT_AFTER = 1800
RETRY_AFTER = 15      # gửi thư hỏng thì thử lại
PING_EVERY = 60
TICK = 5

TARGETS = {"prometheus": "http://prometheus:9090/-/healthy", "alertmanager": "http://alertmanager:9093/-/healthy"}
WHAT = {
    "prometheus": ("Prometheus đã chết, không còn ai theo dõi hệ thống", "docker compose ps prometheus và docker compose logs --tail 50 prometheus"),
    "alertmanager": ("Alertmanager đã chết, cảnh báo không gửi đi được", "docker compose ps alertmanager và docker compose logs --tail 50 alertmanager. Trong lúc này xem cảnh báo ở http://localhost:59090/alerts"),
    "chain": ("Cảnh báo không đi hết đường từ Prometheus tới Alertmanager", "Cả hai vẫn trả lời. Có ai chặn (silence) mọi cảnh báo ở http://localhost:59093/#/silences không? Rồi xem luật có được nạp không ở http://localhost:59090/rules, và log của cả hai: docker compose logs --tail 50 prometheus alertmanager"),
}


class Watch:
    """Chỉ tính toán, không đụng mạng: mọi mốc giờ do bên gọi đưa vào."""

    def __init__(self, now):
        self.told, self.told_at, self.retry_at = [], 0, 0
        self.start(now)

    def start(self, now):
        self.tick_at = self.beat_at = self.all_alive_since = now
        self.silent_since = {}

    def beat(self, at):
        self.beat_at = max(self.beat_at, at)

    def tick(self, now, alive):
        if now - self.tick_at > 60:   # máy vừa ngủ dậy: im lặng trong lúc đó không phải là chết
            self.start(now)
        self.tick_at = now
        for name, ok in alive.items():
            if not ok:
                self.silent_since.setdefault(name, now)
            elif self.silent_since.pop(name, None) is not None and not self.silent_since:
                self.all_alive_since = now   # vừa sống lại: cho nhịp đầu tiên thời gian để tới

    def problems(self, now):
        dead = sorted(n for n, since in self.silent_since.items() if now - since >= DEAD_AFTER)
        if dead:
            return dead   # đã biết ai chết thì khỏi nói thêm là đường bị đứt
        return ["chain"] if now - max(self.beat_at, self.all_alive_since) > CHAIN_AFTER else []

    def letter(self, now):
        """Thư cần gửi lúc này: (tiêu đề, nội dung), hoặc None."""
        problems = self.problems(now)
        if now < self.retry_at or (problems == self.told and (not problems or now - self.told_at < REPEAT_AFTER)):
            return None
        if not problems:
            return "[đã hết] Prometheus và Alertmanager chạy lại rồi", "Trước đó: " + "; ".join(WHAT[p][0] for p in self.told) + ". Cảnh báo xảy ra trong lúc đó có thể đã bị bỏ lỡ."
        return "[critical] " + WHAT[problems[0]][0], "\n\n".join(f"{WHAT[p][0]}.\n{WHAT[p][1]}" for p in problems)

    def sent(self, now, ok):
        if ok:
            self.told, self.told_at = self.problems(now), now
        else:
            self.retry_at = now + RETRY_AFTER


def answers(url, timeout=3):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status < 300
    except OSError:
        return False


def send(subject, text):
    """Tới được một kênh là đủ. Luôn thử cả hai: không biết trước kênh nào đang hỏng."""
    ways = [("mail", send_mail)] + ([("chat", send_chat)] if os.environ.get("ALERT_CHAT_URL") else [])
    arrived = False
    for name, way in ways:
        try:
            way(subject, text)
            print(f"sent by {name}:", subject, flush=True)
            arrived = True
        except (OSError, ValueError, smtplib.SMTPException) as e:   # không in địa chỉ chat: ai có nó thì gửi được vào kênh
            print(f"cannot send by {name}:", subject, "-", repr(e), flush=True)
    return arrived


def send_chat(subject, text):
    body = json.dumps({"text": f"{subject}\n{text}"}).encode()   # dạng của Slack
    urllib.request.urlopen(urllib.request.Request(os.environ["ALERT_CHAT_URL"], body, {"Content-Type": "application/json"}), timeout=10).close()


def send_mail(subject, text):
    env = os.environ
    mail = EmailMessage()
    mail["Subject"], mail["From"], mail["To"] = subject, env["SMTP_FROM"], env["ALERT_EMAIL"]
    mail.set_content(text)
    host, port = env["SMTP_HOST"].rsplit(":", 1)
    with (smtplib.SMTP_SSL if port == "465" else smtplib.SMTP)(host, int(port), timeout=10) as smtp:
        if port != "465" and env.get("SMTP_TLS") == "true":
            smtp.starttls()
        if env.get("SMTP_USER"):
            smtp.login(env["SMTP_USER"], env.get("SMTP_PASSWORD", ""))
        smtp.send_message(mail)


def beats(payload):
    """Giờ Prometheus tính cảnh báo Watchdog. Không dùng giờ nhận được: Prometheus chết rồi thì Alertmanager vẫn gửi bản cũ thêm vài phút."""
    return [float(a["annotations"]["at"]) for a in payload["alerts"] if a["labels"].get("alertname") == "Watchdog" and a["status"] == "firing"]


def serve(watch):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, text=""):
            body = text.encode()
            self.send_response(status)
            self.send_header("Content-Type", "text/plain; version=0.0.4")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path != "/metrics":
                return self.reply(404)
            now = time.time()
            wrong = watch.problems(now)
            self.reply(200, "".join(f'watchdog_problem{{what="{w}"}} {int(w in wrong)}\n' for w in WHAT) + f"watchdog_beat_age_seconds {now - watch.beat_at:.1f}\n")

        def do_POST(self):
            try:
                for at in beats(json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))):
                    watch.beat(min(at, time.time()))
                self.reply(200)
            except (ValueError, KeyError, TypeError):
                self.reply(400)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("", 8080), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()


def main():
    watch = Watch(time.time())
    serve(watch)
    outside, ping_at, reached = os.environ.get("HEARTBEAT_URL"), 0, True
    while True:
        alive = {name: answers(url) for name, url in TARGETS.items()}
        now = time.time()
        watch.tick(now, alive)
        letter = watch.letter(now)
        if letter:
            watch.sent(now, send(*letter))
        # Đang có chuyện thì ngừng nhịp: thư ở trên có hỏng thì bên ngoài vẫn báo
        if outside and now >= ping_at and not watch.problems(now) and not watch.told:
            ok, ping_at = answers(outside, 10), now + PING_EVERY
            if ok != reached:
                print("heartbeat url", "answers again" if ok else "does not answer", flush=True)
            reached = ok
        time.sleep(TICK)


if __name__ == "__main__":
    main()
