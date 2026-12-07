import base64
import io
import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

from IPython.display import HTML, display

MODEL_MODE = os.environ.get("H3_MODEL_MODE", "turbo_8step").strip() or "turbo_8step"
MODEL_PRECISION = os.environ.get("H3_MODEL_PRECISION", "auto").strip() or "auto"
ACCESS_PIN = os.environ.get("H3_ACCESS_PIN", "h3-8888").strip() or "h3-8888"
SAVE_TO_DRIVE = os.environ.get("H3_SAVE_TO_DRIVE", "0") == "1"
RAW_BASE = "https://raw.githubusercontent.com/Siger1989/MiniMaxH3Mobile/main/colab"

display(
    HTML(
        """
<div style="background:#1e293b;color:#e2e8f0;padding:12px 16px;border-radius:10px;border-left:4px solid #3b82f6;font-family:sans-serif;font-size:14px;">
  ⚡ <b>极速启动中</b>：约 15 秒内会弹出手机直连按钮（模型会在后台下载，进度直接同步到手机 App）。
</div>
"""
    )
)

print("🔍 第 1/3 步：检查 GPU 显卡...", flush=True)
gpu_res = subprocess.run(
    ["nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader"],
    capture_output=True,
    text=True,
)
if gpu_res.returncode != 0 or not gpu_res.stdout.strip():
    display(
        HTML(
            """
    <div style="background:#450a0a;color:#fecaca;padding:16px;border-radius:12px;border:1px solid #ef4444;font-family:sans-serif;">
      <h3 style="margin:0 0 8px 0;">⚠️ 当前未分配到 GPU 显卡</h3>
      <p style="margin:0;font-size:14px;">请点页面右上角 <b>「代码执行程序」→「更改运行时类型」→ 选择 A100 GPU 或 H100 GPU</b>，保存后再点一次运行即可！</p>
    </div>
    """
        )
    )
    raise RuntimeError("请先将 Colab 运行时改为 A100 / H100 GPU")
print("✅ 已连接显卡:", gpu_res.stdout.strip(), flush=True)

OUTPUT_DIR = "/content/h3_outputs"
if SAVE_TO_DRIVE:
    try:
        from google.colab import drive

        drive.mount("/content/drive", force_remount=False)
        OUTPUT_DIR = "/content/drive/MyDrive/MiniMaxH3_Videos"
    except Exception as e:
        print("ℹ️ 跳过云盘挂载:", e, flush=True)
os.makedirs(OUTPUT_DIR, exist_ok=True)

os.environ["H3_MODEL_MODE"] = MODEL_MODE
os.environ["H3_MODEL_PRECISION"] = MODEL_PRECISION
os.environ["H3_ACCESS_PIN"] = ACCESS_PIN
os.environ["H3_OUTPUT_DIR"] = OUTPUT_DIR
os.environ["DIFFSYNTH_DOWNLOAD_SOURCE"] = "huggingface"
os.environ["HF_HUB_ENABLE_HF_TRANSFER"] = "1"

print("⚡ 第 2/3 步：秒级启动 Web 网关与安全隧道...", flush=True)
os.makedirs("/content/h3_app", exist_ok=True)
urllib.request.urlretrieve(
    f"{RAW_BASE}/server.py?t={int(time.time())}", "/content/h3_app/server.py"
)

subprocess.run(
    [
        sys.executable,
        "-m",
        "pip",
        "install",
        "-q",
        "--no-warn-conflicts",
        "fastapi",
        "uvicorn[standard]",
        "python-multipart",
        "qrcode",
        "pillow",
    ],
    check=True,
)

if not Path("/usr/local/bin/cloudflared").exists():
    subprocess.run(
        [
            "wget",
            "-q",
            "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64",
            "-O",
            "/usr/local/bin/cloudflared",
        ],
        check=True,
    )
    subprocess.run(["chmod", "+x", "/usr/local/bin/cloudflared"], check=True)

subprocess.run(["pkill", "-f", "uvicorn server:app"], capture_output=True)
subprocess.run(["pkill", "-f", "cloudflared"], capture_output=True)
time.sleep(1)

env = os.environ.copy()
env["PYTHONUNBUFFERED"] = "1"
env["PORT"] = "8000"

server_log = open("/tmp/h3_server.log", "w", encoding="utf-8")
subprocess.Popen(
    [sys.executable, "-m", "uvicorn", "server:app", "--host", "127.0.0.1", "--port", "8000"],
    cwd="/content/h3_app",
    env=env,
    stdout=server_log,
    stderr=subprocess.STDOUT,
)

ready = False
for _ in range(30):
    try:
        with urllib.request.urlopen("http://127.0.0.1:8000/health", timeout=2) as r:
            if r.status == 200:
                ready = True
                break
    except Exception:
        time.sleep(0.5)

if not ready:
    print(open("/tmp/h3_server.log", encoding="utf-8", errors="ignore").read()[-2000:], flush=True)
    raise RuntimeError("本地服务启动失败")

tunnel_log_path = "/tmp/h3_tunnel.log"
tunnel_log = open(tunnel_log_path, "w", encoding="utf-8")
subprocess.Popen(
    [
        "/usr/local/bin/cloudflared",
        "tunnel",
        "--no-autoupdate",
        "--protocol",
        "http2",
        "--url",
        "http://127.0.0.1:8000",
    ],
    stdout=tunnel_log,
    stderr=subprocess.STDOUT,
)

public_url = ""
pattern = re.compile(r"https://[a-zA-Z0-9-]+\.trycloudflare\.com")
for _ in range(35):
    time.sleep(1)
    txt = open(tunnel_log_path, encoding="utf-8", errors="ignore").read()
    m = pattern.search(txt)
    if m:
        public_url = m.group(0)
        break

if not public_url:
    print(open(tunnel_log_path, encoding="utf-8", errors="ignore").read()[-1500:], flush=True)
    raise RuntimeError("公网直连通道创建失败，请重试运行")

print("🌐 第 3/3 步：验证公网通道连通性...", flush=True)
tunnel_ok = False
for _ in range(25):
    try:
        with urllib.request.urlopen(f"{public_url}/health", timeout=4) as r:
            if r.status == 200:
                tunnel_ok = True
                break
    except Exception:
        time.sleep(1)

req = urllib.request.Request(
    "http://127.0.0.1:8000/internal/public-url",
    data=json.dumps({"public_url": public_url}).encode("utf-8"),
    headers={"Content-Type": "application/json"},
    method="POST",
)
urllib.request.urlopen(req, timeout=5)

import qrcode

q_url = urllib.parse.quote(public_url, safe="")
q_pin = urllib.parse.quote(ACCESS_PIN, safe="")
connect_page = f"{public_url}/connect?token={q_pin}"
deep_link = f"minimaxh3://connect?url={q_url}&token={q_pin}"

qr_img = qrcode.make(deep_link)
buf = io.BytesIO()
qr_img.save(buf, format="PNG")
qr_b64 = base64.b64encode(buf.getvalue()).decode("ascii")

print("PUBLIC_URL:", public_url, flush=True)
print("CONNECT_PAGE:", connect_page, flush=True)
print("DEEP_LINK:", deep_link, flush=True)

display(
    HTML(
        f"""
<div style="background:#0f172a;color:#f8fafc;padding:22px;border-radius:16px;border:2px solid #3b82f6;max-width:520px;font-family:sans-serif;">
  <h2 style="margin:0 0 8px 0;color:#60a5fa;">✅ 直连通道已验通！</h2>
  <p style="margin:0 0 14px 0;font-size:14px;color:#cbd5e1;">现在就可以点下方蓝色按钮回到 <b>「H3生视频」App</b>，App 里会实时显示模型下载进度：</p>
  <a href="{connect_page}" target="_blank" style="display:block;text-align:center;background:#2563eb;color:#ffffff;padding:16px 18px;border-radius:12px;text-decoration:none;font-weight:bold;font-size:17px;margin-bottom:14px;">
    🚀 点我自动回到「H3生视频」App
  </a>
  <div style="background:#020617;padding:10px;border-radius:10px;font-size:12px;word-break:break-all;color:#93c5fd;margin-bottom:12px;">
    <b>如果没自动跳转，长按复制下面这行口令切回 App 即可：</b><br/>{deep_link}
  </div>
  <div style="display:flex;align-items:center;gap:12px;">
    <img src="data:image/png;base64,{qr_b64}" style="width:96px;height:96px;border-radius:8px;background:#fff;padding:4px;"/>
    <div style="font-size:12px;color:#94a3b8;line-height:1.6;">
      • 通道状态：<b>{"已验通 (HTTP 200)" if tunnel_ok else "传播中"}</b><br/>
      • 模型正在后台高速拉取，保持本标签页运行即可。
    </div>
  </div>
</div>
"""
    )
)

last_msg = ""
while True:
    try:
        with urllib.request.urlopen("http://127.0.0.1:8000/health", timeout=3) as r:
            st = json.loads(r.read().decode("utf-8"))
        msg = f"[{st.get('load_progress', 0)}%] {st.get('model_message')} | 队列:{st.get('queue_size')}"
        if msg != last_msg:
            print(time.strftime("%H:%M:%S"), msg, flush=True)
            last_msg = msg
    except Exception:
        pass
    time.sleep(5)
