import base64
import io
import json
import os
import queue
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional

# Must be set before importing diffsynth so ModelConfig resolves HuggingFace Hub
os.environ.setdefault("DIFFSYNTH_DOWNLOAD_SOURCE", "huggingface")
os.environ.setdefault("HF_HUB_ENABLE_HF_TRANSFER", "1")

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse
from pydantic import BaseModel, Field

APP_VERSION = "1.2.0"
ACCESS_PIN = os.environ.get("H3_ACCESS_PIN", "h3-8888").strip() or "h3-8888"
MODEL_MODE = os.environ.get("H3_MODEL_MODE", "turbo_8step").strip() or "turbo_8step"
OUTPUT_DIR = Path(os.environ.get("H3_OUTPUT_DIR", "/content/h3_outputs"))
MODELS_ROOT = Path(os.environ.get("H3_MODELS_ROOT", "/content/h3_app/models"))
DIFFSYNTH_DIR = Path(os.environ.get("H3_DIFFSYNTH_DIR", "/content/DiffSynth-Studio"))
PUBLIC_URL_FILE = Path(os.environ.get("H3_PUBLIC_URL_FILE", "/tmp/h3_public_url.txt"))
MOCK_MODE = os.environ.get("H3_MOCK_MODE", "0") == "1"
ANDROID_PACKAGE = "com.siger.minimaxh3"

OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
TASKS_META_FILE = OUTPUT_DIR / "tasks.json"

RESOLUTION_PRESETS = {
    ("16:9", "fast"): (832, 480),
    ("16:9", "hd"): (1280, 736),
    ("9:16", "fast"): (480, 832),
    ("9:16", "hd"): (736, 1280),
    ("1:1", "fast"): (640, 640),
    ("1:1", "hd"): (896, 896),
}

DURATION_FRAMES = {
    "short": 56,    # ~2.3s @ 24fps (17*3 + 5)
    "medium": 124,  # ~5.1s @ 24fps (17*7 + 5)
    "long": 192,    # ~8.0s @ 24fps (17*11 + 5)
}

TURBO_LORA_MAP = {
    "turbo_8step": (
        "lightx2v/Minimax-h3-Turbo",
        "minimax_h3_fl2v_turbo_8step_v1.2_768p_bf16.safetensors",
        8,
        6.0,
    ),
    "turbo_4step": (
        "lightx2v/Minimax-h3-Turbo",
        "minimax_h3_fl2v_turbo_4step_v1.3_768p_bf16.safetensors",
        4,
        6.0,
    ),
    "standard_50step": (None, None, 50, 12.0),
}

# Total expected download size in bytes (~32.0 GB NF4 + processor + optional LoRA)
EXPECTED_DOWNLOAD_BYTES = int(32.5 * (1024 ** 3))


def align_frame_count(frame_count: int) -> int:
    """MiniMax-H3 temporal alignment: snaps up to nearest 17n + 5."""
    current = max(int(frame_count), 5)
    while current % 17 != 5:
        current += 1
    return current


def get_public_url() -> str:
    env_url = os.environ.get("H3_PUBLIC_URL", "").strip().rstrip("/")
    if env_url:
        return env_url
    if PUBLIC_URL_FILE.exists():
        txt = PUBLIC_URL_FILE.read_text(encoding="utf-8", errors="ignore").strip().rstrip("/")
        if txt:
            return txt
    return ""


def set_public_url(url: str) -> str:
    clean = url.strip().rstrip("/")
    os.environ["H3_PUBLIC_URL"] = clean
    PUBLIC_URL_FILE.parent.mkdir(parents=True, exist_ok=True)
    PUBLIC_URL_FILE.write_text(clean, encoding="utf-8")
    return clean


class State:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.model_status = "loading"  # loading | ready | error
        self.load_progress = 2
        self.load_stage = "正在初始化服务..."
        self.model_message = "正在初始化推理引擎..."
        self.gpu_name = "检测中..."
        self.vram_total_gb = 0.0
        self.vram_used_gb = 0.0
        self.pipe = None
        self.active_task_id: Optional[str] = None
        self.tasks: Dict[str, Dict[str, Any]] = {}
        self.task_queue: "queue.Queue[str]" = queue.Queue()
        self._load_tasks_from_disk()

    def set_load(self, progress: int, stage: str, message: Optional[str] = None) -> None:
        with self.lock:
            self.load_progress = max(0, min(100, int(progress)))
            self.load_stage = stage
            self.model_message = message if message is not None else stage

    def _load_tasks_from_disk(self) -> None:
        if not TASKS_META_FILE.exists():
            return
        try:
            raw = json.loads(TASKS_META_FILE.read_text(encoding="utf-8"))
            if isinstance(raw, list):
                for item in raw:
                    tid = item.get("task_id")
                    if not tid:
                        continue
                    if item.get("status") in ("queued", "running"):
                        item["status"] = "failed"
                        item["stage"] = "服务重启，任务已中断"
                        item["error"] = "Colab server restarted before completion"
                    mp4 = OUTPUT_DIR / f"{tid}.mp4"
                    if item.get("status") == "done" and not mp4.exists():
                        continue
                    self.tasks[tid] = item
        except Exception:
            pass

    def save_tasks_to_disk(self) -> None:
        try:
            items = sorted(
                self.tasks.values(),
                key=lambda x: x.get("created_at", 0),
                reverse=True,
            )[:100]
            tmp = TASKS_META_FILE.with_suffix(".tmp")
            tmp.write_text(json.dumps(items, ensure_ascii=False, indent=2), encoding="utf-8")
            tmp.replace(TASKS_META_FILE)
        except Exception:
            pass


STATE = State()


def _refresh_gpu_stats() -> None:
    if MOCK_MODE:
        STATE.gpu_name = "Mock NVIDIA A100-SXM4-80GB"
        STATE.vram_total_gb = 80.0
        STATE.vram_used_gb = 12.4
        return
    try:
        import torch

        if torch.cuda.is_available():
            props = torch.cuda.get_device_properties(0)
            free_b, total_b = torch.cuda.mem_get_info(0)
            STATE.gpu_name = props.name
            STATE.vram_total_gb = round(total_b / (1024 ** 3), 1)
            STATE.vram_used_gb = round((total_b - free_b) / (1024 ** 3), 1)
            return
    except Exception:
        pass
    try:
        res = subprocess.run(
            ["nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader"],
            capture_output=True,
            text=True,
            timeout=3,
        )
        if res.returncode == 0 and res.stdout.strip():
            parts = [p.strip() for p in res.stdout.strip().splitlines()[0].split(",")]
            STATE.gpu_name = parts[0]
            if len(parts) > 1 and "MiB" in parts[1]:
                STATE.vram_total_gb = round(float(parts[1].replace("MiB", "").strip()) / 1024.0, 1)
    except Exception:
        pass


def _decode_b64_image(b64_str: str, width: int, height: int):
    from PIL import Image, ImageOps

    if "," in b64_str and b64_str.strip().startswith("data:"):
        b64_str = b64_str.split(",", 1)[1]
    raw = base64.b64decode(b64_str)
    img = Image.open(io.BytesIO(raw)).convert("RGB")
    return ImageOps.fit(img, (width, height), method=Image.Resampling.LANCZOS)


def _create_mock_mp4(path: Path, width: int, height: int, num_frames: int) -> None:
    try:
        import numpy as np
        import imageio.v2 as imageio

        frames = []
        total = min(max(num_frames, 12), 24)
        for i in range(total):
            arr = np.zeros((min(height, 256), min(width, 256), 3), dtype=np.uint8)
            arr[:, :, 0] = (i * 10) % 255
            arr[:, :, 1] = 80
            arr[:, :, 2] = 180
            frames.append(arr)
        imageio.mimsave(str(path), frames, fps=12)
        return
    except Exception:
        pass
    path.write_bytes(
        b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom"
        b"\x00\x00\x00\x08free\x00\x00\x00\x10mdatMOCK_H3_MP4"
    )


def _dir_size_bytes(root: Path) -> int:
    total = 0
    if not root.exists():
        return 0
    for dirpath, _, filenames in os.walk(root):
        for fn in filenames:
            try:
                total += os.path.getsize(os.path.join(dirpath, fn))
            except OSError:
                pass
    return total


def _ensure_ml_environment() -> None:
    """Installs DiffSynth-Studio (--no-deps to preserve Colab's PyTorch) and minimal deps."""
    STATE.set_load(6, "安装推理依赖", "正在检查并安装推理依赖（约 30 秒）...")
    need_diffsynth = False
    try:
        import diffsynth  # noqa: F401
    except Exception:
        need_diffsynth = True

    if need_diffsynth:
        if not DIFFSYNTH_DIR.exists():
            STATE.set_load(8, "拉取 DiffSynth-Studio", "正在克隆 DiffSynth-Studio 引擎...")
            subprocess.run(
                [
                    "git",
                    "clone",
                    "--depth",
                    "1",
                    "https://github.com/modelscope/DiffSynth-Studio.git",
                    str(DIFFSYNTH_DIR),
                ],
                check=True,
            )
        STATE.set_load(12, "安装核心包", "正在安装轻量依赖（保留 Colab 原生 PyTorch）...")
        subprocess.run(
            [sys.executable, "-m", "pip", "install", "-q", "--no-warn-conflicts", "--no-deps", "-e", str(DIFFSYNTH_DIR)],
            check=True,
        )

    STATE.set_load(16, "安装量化与加速库", "正在安装 bitsandbytes / hf_transfer / 音视频库...")
    subprocess.run(
        [
            sys.executable,
            "-m",
            "pip",
            "install",
            "-q",
            "--no-warn-conflicts",
            "bitsandbytes",
            "hf_transfer",
            "huggingface_hub",
            "entropack",
            "modelscope",
            "ftfy",
            "av",
            "librosa",
            "einops",
            "peft",
            "accelerate",
            "safetensors",
            "imageio[ffmpeg]",
            "psutil",
        ],
        check=True,
    )
    os.environ["HF_HUB_ENABLE_HF_TRANSFER"] = "1"
    if str(DIFFSYNTH_DIR) not in sys.path:
        sys.path.insert(0, str(DIFFSYNTH_DIR))
    STATE.set_load(22, "依赖就绪", "推理环境准备完成，即将下载模型...")


def _predownload_models_with_progress() -> None:
    """Pre-downloads NF4 weights directly into MODELS_ROOT/<repo_id> with live GB/%/MBps telemetry."""
    from huggingface_hub import hf_hub_download, snapshot_download

    MODELS_ROOT.mkdir(parents=True, exist_ok=True)
    stop_event = threading.Event()
    hf_cache_dir = Path(os.environ.get("HF_HOME", str(Path.home() / ".cache" / "huggingface")))

    def _watch_download() -> None:
        prev_bytes = _dir_size_bytes(MODELS_ROOT) + _dir_size_bytes(hf_cache_dir)
        prev_t = time.time()
        while not stop_event.is_set():
            time.sleep(1.5)
            now_bytes = _dir_size_bytes(MODELS_ROOT) + _dir_size_bytes(hf_cache_dir)
            now_t = time.time()
            dt = max(now_t - prev_t, 0.5)
            speed_mbps = max(0.0, (now_bytes - prev_bytes) / dt / (1024 ** 2))
            prev_bytes = now_bytes
            prev_t = now_t

            # Cap measured bytes against expected ~32.5 GB
            ratio = min(1.0, now_bytes / float(EXPECTED_DOWNLOAD_BYTES))
            pct = 22 + int(ratio * 60)
            gb_done = now_bytes / (1024 ** 3)
            gb_total = EXPECTED_DOWNLOAD_BYTES / (1024 ** 3)
            msg = f"下载模型 {gb_done:.1f}/{gb_total:.1f} GB ({int(ratio * 100)}%)"
            if speed_mbps >= 1.0:
                msg += f" · {speed_mbps:.0f} MB/s"
            STATE.set_load(pct, "正在拉取模型权重", msg)

    watcher = threading.Thread(target=_watch_download, daemon=True)
    watcher.start()
    try:
        nf4_dir = MODELS_ROOT / "DiffSynth-Studio" / "MiniMax-H3-NF4"
        nf4_dir.mkdir(parents=True, exist_ok=True)
        for fname in (
            "audio_vae_nf4.safetensors",
            "video_vae_nf4.safetensors",
            "minimax-h3-text-encoder-nf4.safetensors",
            "minimax-h3-fl2va-nf4.safetensors",
        ):
            hf_hub_download(
                repo_id="DiffSynth-Studio/MiniMax-H3-NF4",
                filename=fname,
                local_dir=str(nf4_dir),
            )

        proc_dir = MODELS_ROOT / "MiniMaxAI" / "MiniMax-H3"
        proc_dir.mkdir(parents=True, exist_ok=True)
        snapshot_download(
            repo_id="MiniMaxAI/MiniMax-H3",
            allow_patterns=["FL2VA/processor/*"],
            local_dir=str(proc_dir),
        )

        lora_repo, lora_file, _, _ = TURBO_LORA_MAP.get(
            MODEL_MODE, TURBO_LORA_MAP["turbo_8step"]
        )
        if lora_repo and lora_file:
            lora_dir = MODELS_ROOT / "lightx2v" / "Minimax-h3-Turbo"
            lora_dir.mkdir(parents=True, exist_ok=True)
            hf_hub_download(
                repo_id=lora_repo,
                filename=lora_file,
                local_dir=str(lora_dir),
            )
    finally:
        stop_event.set()
        watcher.join(timeout=2.0)


def load_pipeline_worker() -> None:
    try:
        _refresh_gpu_stats()
        if MOCK_MODE:
            for pct, msg in (
                (20, "模拟模式: 检查依赖..."),
                (55, "模拟模式: 校验权重 18.2/32.5 GB..."),
                (85, "模拟模式: 加载进显存..."),
            ):
                STATE.set_load(pct, "模拟加载中", msg)
                time.sleep(0.3)
            with STATE.lock:
                STATE.model_status = "ready"
                STATE.load_progress = 100
                STATE.load_stage = "就绪"
                STATE.model_message = f"模拟模式就绪 ({MODEL_MODE})"
            return

        _ensure_ml_environment()
        _refresh_gpu_stats()

        import psutil
        import torch

        if not torch.cuda.is_available():
            raise RuntimeError("未检测到 CUDA GPU，请在 Colab 菜单：代码执行程序 -> 更改运行时类型 -> 选择 A100 或 H100 GPU。")

        _predownload_models_with_progress()

        STATE.set_load(84, "加载模型到显卡", "正在将 MiniMax-H3 权重载入 GPU 显存...")
        from diffsynth.pipelines.minimax_h3_audio_video import (
            MiniMaxH3Pipeline,
            ModelConfig,
        )

        _, total_bytes = torch.cuda.mem_get_info("cuda")
        total_gb = total_bytes / (1024 ** 3)
        ram_gb = psutil.virtual_memory().total / (1024 ** 3)

        if total_gb >= 36.0:
            offload_dev = "cpu"
            offload_dtype = torch.bfloat16
            vram_limit = max(12.0, total_gb - 3.5)
        elif ram_gb >= 48.0:
            offload_dev = "cpu"
            offload_dtype = torch.bfloat16
            vram_limit = max(6.0, total_gb - 2.5)
        else:
            offload_dev = "disk"
            offload_dtype = "disk"
            vram_limit = max(6.0, total_gb - 2.5)

        vram_config = {
            "offload_dtype": offload_dtype,
            "offload_device": offload_dev,
            "onload_dtype": torch.bfloat16,
            "onload_device": "cpu",
            "preparing_dtype": torch.bfloat16,
            "preparing_device": "cuda",
            "computation_dtype": torch.bfloat16,
            "computation_device": "cuda",
        }

        nf4_dir = MODELS_ROOT / "DiffSynth-Studio" / "MiniMax-H3-NF4"
        proc_dir = MODELS_ROOT / "MiniMaxAI" / "MiniMax-H3" / "FL2VA" / "processor"

        pipe = MiniMaxH3Pipeline.from_pretrained(
            torch_dtype=torch.bfloat16,
            device="cuda",
            model_configs=[
                ModelConfig(path=str(nf4_dir / "minimax-h3-fl2va-nf4.safetensors"), **vram_config),
                ModelConfig(path=str(nf4_dir / "minimax-h3-text-encoder-nf4.safetensors"), **vram_config),
                ModelConfig(path=str(nf4_dir / "video_vae_nf4.safetensors"), **vram_config),
                ModelConfig(path=str(nf4_dir / "audio_vae_nf4.safetensors"), **vram_config),
            ],
            processor_config=ModelConfig(path=str(proc_dir)),
            vram_limit=vram_limit,
        )

        lora_repo, lora_file, _, _ = TURBO_LORA_MAP.get(
            MODEL_MODE, TURBO_LORA_MAP["turbo_8step"]
        )
        if lora_repo and lora_file:
            STATE.set_load(95, "加载加速 LoRA", f"正在挂载 Turbo 加速模块 ({MODEL_MODE})...")
            lora_path = MODELS_ROOT / "lightx2v" / "Minimax-h3-Turbo" / lora_file
            pipe.load_lora(pipe.dit, ModelConfig(path=str(lora_path)))

        STATE.pipe = pipe
        _refresh_gpu_stats()
        with STATE.lock:
            STATE.model_status = "ready"
            STATE.load_progress = 100
            STATE.load_stage = "就绪"
            STATE.model_message = f"模型就绪 ({MODEL_MODE} · {STATE.gpu_name})"
    except Exception as exc:
        with STATE.lock:
            STATE.model_status = "error"
            STATE.load_stage = "启动失败"
            STATE.model_message = f"模型加载失败: {exc}"


def _make_progress_wrapper(task_id: str, total_steps: int):
    def _progress_bar(iterable, *args, **kwargs):
        seq = list(iterable)
        n = max(len(seq), total_steps, 1)
        for idx, item in enumerate(seq, start=1):
            pct = 12 + int((idx / n) * 76)
            with STATE.lock:
                t = STATE.tasks.get(task_id)
                if t:
                    t["step"] = idx
                    t["total_steps"] = n
                    t["progress"] = min(pct, 89)
                    t["stage"] = f"正在渲染第 {idx}/{n} 步..."
            yield item

    return _progress_bar


def generation_worker() -> None:
    while True:
        task_id = STATE.task_queue.get()
        try:
            with STATE.lock:
                task = STATE.tasks.get(task_id)
                if not task:
                    continue
                STATE.active_task_id = task_id
                task["status"] = "running"
                task["started_at"] = time.time()
                task["progress"] = 5
                task["stage"] = "准备推理参数..."
                STATE.save_tasks_to_disk()

            while STATE.model_status == "loading":
                with STATE.lock:
                    task["stage"] = f"等待模型准备 ({STATE.load_progress}%): {STATE.model_message}"
                time.sleep(2.0)

            if STATE.model_status != "ready":
                raise RuntimeError(STATE.model_message)

            params = task["params"]
            width = int(params["width"])
            height = int(params["height"])
            num_frames = int(params["num_frames"])
            steps = int(params["steps"])
            flow_shift = float(params["flow_shift"])
            seed = int(params["seed"])
            prompt = params["prompt"]
            negative_prompt = params.get("negative_prompt") or " "
            out_path = OUTPUT_DIR / f"{task_id}.mp4"

            if MOCK_MODE:
                for idx in range(1, steps + 1):
                    time.sleep(0.35)
                    with STATE.lock:
                        task["step"] = idx
                        task["total_steps"] = steps
                        task["progress"] = 12 + int((idx / steps) * 76)
                        task["stage"] = f"正在渲染第 {idx}/{steps} 步..."
                with STATE.lock:
                    task["progress"] = 92
                    task["stage"] = "正在封装视频与立体声音频..."
                _create_mock_mp4(out_path, width, height, num_frames)
            else:
                import torch
                from diffsynth.utils.data.audio_video import write_video_audio

                keyframes = []
                keyframe_indices = []
                if params.get("first_frame_b64"):
                    keyframes.append(
                        _decode_b64_image(params["first_frame_b64"], width, height)
                    )
                    keyframe_indices.append(0)
                if params.get("last_frame_b64"):
                    keyframes.append(
                        _decode_b64_image(params["last_frame_b64"], width, height)
                    )
                    keyframe_indices.append(-1)

                with STATE.lock:
                    task["progress"] = 10
                    task["stage"] = "正在编码提示词与参考帧..."

                call_kwargs: Dict[str, Any] = {
                    "prompt": prompt,
                    "negative_prompt": negative_prompt,
                    "height": height,
                    "width": width,
                    "num_frames": num_frames,
                    "num_inference_steps": steps,
                    "seed": seed,
                    "flow_shift": flow_shift,
                    "progress_bar_cmd": _make_progress_wrapper(task_id, steps),
                }
                if keyframes:
                    call_kwargs["keyframes"] = keyframes
                    call_kwargs["keyframe_indices"] = keyframe_indices

                video, audio = STATE.pipe(**call_kwargs)

                with STATE.lock:
                    task["progress"] = 92
                    task["stage"] = "正在导出带音频 MP4..."

                write_video_audio(
                    video=video,
                    audio=audio,
                    output_path=str(out_path),
                    fps=24,
                    audio_sample_rate=32000,
                )
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()

            elapsed = round(time.time() - task["started_at"], 1)
            fsize = out_path.stat().st_size if out_path.exists() else 0
            with STATE.lock:
                task["status"] = "done"
                task["progress"] = 100
                task["stage"] = "生成完成"
                task["finished_at"] = time.time()
                task["duration_sec"] = elapsed
                task["file_size"] = fsize
                task["video_url"] = f"/api/videos/{task_id}.mp4"
                task["params"].pop("first_frame_b64", None)
                task["params"].pop("last_frame_b64", None)
                STATE.save_tasks_to_disk()
            _refresh_gpu_stats()
        except Exception as exc:
            with STATE.lock:
                task = STATE.tasks.get(task_id)
                if task:
                    task["status"] = "failed"
                    task["stage"] = "生成失败"
                    task["error"] = str(exc)
                    task["finished_at"] = time.time()
                    task["params"].pop("first_frame_b64", None)
                    task["params"].pop("last_frame_b64", None)
                    STATE.save_tasks_to_disk()
        finally:
            with STATE.lock:
                if STATE.active_task_id == task_id:
                    STATE.active_task_id = None
            STATE.task_queue.task_done()


app = FastAPI(title="MiniMax-H3 Mobile Direct Server", version=APP_VERSION)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.on_event("startup")
def _on_startup() -> None:
    threading.Thread(target=load_pipeline_worker, daemon=True).start()
    threading.Thread(target=generation_worker, daemon=True).start()


def _check_token(
    x_access_token: Optional[str] = Header(default=None, alias="X-Access-Token"),
    token: Optional[str] = Query(default=None),
) -> str:
    provided = (x_access_token or token or "").strip()
    if provided != ACCESS_PIN:
        raise HTTPException(status_code=401, detail="访问密码(PIN)不正确")
    return provided


class GenerateRequest(BaseModel):
    prompt: str = Field(..., min_length=1, max_length=2000)
    negative_prompt: Optional[str] = ""
    aspect: str = "16:9"
    quality: str = "fast"
    duration: str = "medium"
    seed: Optional[int] = None
    steps: Optional[int] = None
    first_frame_b64: Optional[str] = None
    last_frame_b64: Optional[str] = None


class PublicUrlRequest(BaseModel):
    public_url: str


@app.get("/health")
def health(
    x_access_token: Optional[str] = Header(default=None, alias="X-Access-Token"),
    token: Optional[str] = Query(default=None),
) -> Dict[str, Any]:
    _refresh_gpu_stats()
    provided = (x_access_token or token or "").strip()
    with STATE.lock:
        return {
            "ok": True,
            "version": APP_VERSION,
            "auth_ok": provided == ACCESS_PIN,
            "model_status": STATE.model_status,
            "load_progress": STATE.load_progress,
            "load_stage": STATE.load_stage,
            "model_message": STATE.model_message,
            "model_mode": MODEL_MODE,
            "gpu_name": STATE.gpu_name,
            "vram_total_gb": STATE.vram_total_gb,
            "vram_used_gb": STATE.vram_used_gb,
            "queue_size": STATE.task_queue.qsize(),
            "active_task_id": STATE.active_task_id,
            "public_url": get_public_url(),
        }


@app.post("/internal/public-url")
def update_public_url(req: PublicUrlRequest, request: Request) -> Dict[str, str]:
    client_host = request.client.host if request.client else ""
    if client_host not in ("127.0.0.1", "::1", "localhost"):
        raise HTTPException(status_code=403, detail="Localhost only")
    return {"public_url": set_public_url(req.public_url)}


@app.post("/api/generate")
def enqueue_generate(
    req: GenerateRequest, _token: str = Depends(_check_token)
) -> Dict[str, Any]:
    prompt = req.prompt.strip()
    if not prompt:
        raise HTTPException(status_code=400, detail="提示词不能为空")

    aspect = req.aspect if req.aspect in ("16:9", "9:16", "1:1") else "16:9"
    quality = req.quality if req.quality in ("fast", "hd") else "fast"
    duration = req.duration if req.duration in DURATION_FRAMES else "medium"
    width, height = RESOLUTION_PRESETS[(aspect, quality)]
    num_frames = align_frame_count(DURATION_FRAMES[duration])

    _, _, default_steps, default_shift = TURBO_LORA_MAP.get(
        MODEL_MODE, TURBO_LORA_MAP["turbo_8step"]
    )
    steps = int(req.steps) if req.steps and req.steps > 0 else default_steps
    seed = int(req.seed) if req.seed is not None and req.seed >= 0 else int(time.time()) % 1000000

    task_id = uuid.uuid4().hex[:12]
    task = {
        "task_id": task_id,
        "prompt": prompt,
        "aspect": aspect,
        "quality": quality,
        "duration": duration,
        "width": width,
        "height": height,
        "num_frames": num_frames,
        "steps": steps,
        "seed": seed,
        "has_first_frame": bool(req.first_frame_b64),
        "has_last_frame": bool(req.last_frame_b64),
        "status": "queued",
        "progress": 0,
        "step": 0,
        "total_steps": steps,
        "stage": "排队等待中...",
        "error": None,
        "created_at": time.time(),
        "started_at": None,
        "finished_at": None,
        "duration_sec": None,
        "file_size": 0,
        "video_url": None,
        "params": {
            "prompt": prompt,
            "negative_prompt": req.negative_prompt or " ",
            "width": width,
            "height": height,
            "num_frames": num_frames,
            "steps": steps,
            "flow_shift": default_shift,
            "seed": seed,
            "first_frame_b64": req.first_frame_b64,
            "last_frame_b64": req.last_frame_b64,
        },
    }

    with STATE.lock:
        STATE.tasks[task_id] = task
        STATE.save_tasks_to_disk()
    STATE.task_queue.put(task_id)

    return {
        "task_id": task_id,
        "status": "queued",
        "position": STATE.task_queue.qsize(),
    }


def _public_task_view(t: Dict[str, Any]) -> Dict[str, Any]:
    return {k: v for k, v in t.items() if k != "params"}


@app.get("/api/tasks")
def list_tasks(_token: str = Depends(_check_token)) -> Dict[str, Any]:
    with STATE.lock:
        items = sorted(
            [_public_task_view(t) for t in STATE.tasks.values()],
            key=lambda x: x.get("created_at", 0),
            reverse=True,
        )[:30]
    return {"tasks": items}


@app.get("/api/tasks/{task_id}")
def get_task(task_id: str, _token: str = Depends(_check_token)) -> Dict[str, Any]:
    with STATE.lock:
        task = STATE.tasks.get(task_id)
        if not task:
            raise HTTPException(status_code=404, detail="任务不存在")
        return _public_task_view(task)


@app.get("/api/videos/{task_id}.mp4")
def download_video(task_id: str, _token: str = Depends(_check_token)):
    safe_id = "".join(ch for ch in task_id if ch.isalnum() or ch in ("-", "_"))
    mp4 = OUTPUT_DIR / f"{safe_id}.mp4"
    if not mp4.exists():
        raise HTTPException(status_code=404, detail="视频文件不存在或已被清理")
    return FileResponse(
        path=str(mp4),
        media_type="video/mp4",
        filename=f"minimax_h3_{safe_id}.mp4",
    )


@app.delete("/api/tasks/{task_id}")
def delete_task(task_id: str, _token: str = Depends(_check_token)) -> Dict[str, Any]:
    safe_id = "".join(ch for ch in task_id if ch.isalnum() or ch in ("-", "_"))
    with STATE.lock:
        STATE.tasks.pop(safe_id, None)
        STATE.save_tasks_to_disk()
    mp4 = OUTPUT_DIR / f"{safe_id}.mp4"
    if mp4.exists():
        mp4.unlink(missing_ok=True)
    return {"ok": True, "deleted": safe_id}


@app.get("/connect", response_class=HTMLResponse)
def connect_bridge(request: Request, token: Optional[str] = Query(default=None)):
    """Mobile-friendly 1-tap deep link page that launches the Android APK with URL + PIN."""
    public_url = get_public_url()
    if not public_url:
        scheme = request.headers.get("x-forwarded-proto", request.url.scheme or "https")
        host = request.headers.get("host", request.url.netloc)
        public_url = f"{scheme}://{host}".rstrip("/")

    pin = (token or ACCESS_PIN).strip()
    q_url = urllib.parse.quote(public_url, safe="")
    q_pin = urllib.parse.quote(pin, safe="")
    custom_uri = f"minimaxh3://connect?url={q_url}&token={q_pin}"
    intent_uri = (
        f"intent://connect?url={q_url}&token={q_pin}"
        f"#Intent;scheme=minimaxh3;package={ANDROID_PACKAGE};end"
    )
    status_badge = (
        f"✅ 模型就绪 ({STATE.gpu_name})"
        if STATE.model_status == "ready"
        else f"⏳ {STATE.load_progress}% · {STATE.model_message}"
    )

    html = f"""<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
  <title>连接 H3 生视频 App</title>
  <style>
    body {{
      margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
      background: #0d1117; color: #f0f6fc; display: flex; min-height: 100vh;
      align-items: center; justify-content: center; padding: 20px; box-sizing: border-box;
    }}
    .card {{
      width: 100%; max-width: 420px; background: #161b22; border: 1px solid #30363d;
      border-radius: 18px; padding: 24px; box-sizing: border-box; text-align: center;
    }}
    .badge {{
      display: inline-block; padding: 6px 12px; border-radius: 999px; font-size: 13px;
      background: #1f2937; color: #7ee787; margin-bottom: 14px;
    }}
    h1 {{ font-size: 21px; margin: 0 0 8px; }}
    p {{ font-size: 14px; color: #8b949e; line-height: 1.5; margin: 0 0 18px; }}
    .btn {{
      display: block; width: 100%; padding: 15px 16px; border-radius: 12px; border: 0;
      font-size: 16px; font-weight: 700; text-decoration: none; box-sizing: border-box;
      cursor: pointer; margin-bottom: 12px;
    }}
    .btn-primary {{ background: #2f81f7; color: #ffffff; }}
    .btn-secondary {{ background: #21262d; color: #c9d1d9; border: 1px solid #30363d; }}
    .code-box {{
      background: #0d1117; border: 1px solid #30363d; border-radius: 10px;
      padding: 10px; font-size: 12px; word-break: break-all; color: #79c0ff;
      text-align: left; margin-bottom: 14px;
    }}
    #tip {{ font-size: 13px; color: #7ee787; min-height: 18px; }}
  </style>
</head>
<body>
  <div class="card">
    <div class="badge">{status_badge}</div>
    <h1>MiniMax-H3 手机直连</h1>
    <p>通道已打通！现在就会在 App 内自动显示下载与加载进度，无需等待网页。</p>
    <a class="btn btn-primary" href="{intent_uri}">🚀 一键打开 H3生视频 App</a>
    <a class="btn btn-secondary" href="{custom_uri}">备用唤起链接</a>
    <div class="code-box" id="connCode">{custom_uri}</div>
    <button class="btn btn-secondary" onclick="copyConn()">📋 复制连接口令（打开 App 自动识别）</button>
    <div id="tip"></div>
  </div>
  <script>
    setTimeout(function() {{
      try {{ window.location.href = "{intent_uri}"; }} catch (e) {{}}
    }}, 350);

    function copyConn() {{
      var txt = document.getElementById('connCode').innerText;
      if (navigator.clipboard && navigator.clipboard.writeText) {{
        navigator.clipboard.writeText(txt).then(function() {{
          document.getElementById('tip').innerText = '✅ 已复制！现在切回 H3生视频 App 即可自动连接';
        }});
      }} else {{
        var ta = document.createElement('textarea');
        ta.value = txt; document.body.appendChild(ta); ta.select();
        document.execCommand('copy'); document.body.removeChild(ta);
        document.getElementById('tip').innerText = '✅ 已复制！现在切回 H3生视频 App 即可自动连接';
      }}
    }}
  </script>
</body>
</html>"""
    return HTMLResponse(content=html)


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("PORT", "8000"))
    uvicorn.run(app, host="0.0.0.0", port=port, log_level="info")
