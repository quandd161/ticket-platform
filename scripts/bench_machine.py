"""In JSON mô tả máy đang chạy benchmark. Cố ý không ghi hostname/user: repo có thể công khai."""
import json
import os
import platform
import subprocess


def run(*cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=10).stdout.strip()
    except Exception:
        return None


def cpu_model():
    try:
        for line in open("/proc/cpuinfo"):
            if line.startswith("model name"):
                return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return platform.processor() or None


def mem_gb():
    try:
        for line in open("/proc/meminfo"):
            if line.startswith("MemTotal"):
                return round(int(line.split()[1]) / 1024 / 1024, 1)
    except OSError:
        return None


print(json.dumps({
    "label": os.environ.get("MACHINE_LABEL", "unknown"),
    "cpu_model": cpu_model(),
    "cpus": os.cpu_count(),
    "mem_gb": mem_gb(),
    "os": f"{platform.system()} {platform.release()}",
    "docker": run("docker", "version", "--format", "{{.Server.Version}}"),
    "git_commit": run("git", "rev-parse", "--short", "HEAD"),
    "git_dirty": bool(run("git", "status", "--porcelain")),
    "postgres_cpus": float(os.environ.get("POSTGRES_CPUS", "2")),
    "other_containers_running": len([n for n in (run("docker", "ps", "--format", "{{.Names}}") or "").splitlines()
                                     if n and not n.startswith("ticketing")]),
}, indent=2, ensure_ascii=False))
