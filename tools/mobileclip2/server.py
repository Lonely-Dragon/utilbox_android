#!/usr/bin/env python3
"""Local HTTP service for MobileCLIP2-S2 young-woman / non-young-woman zero-shot classification."""

from __future__ import annotations

import argparse
import io
import json
import math
import sys
import threading
import time
import traceback
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

import numpy as np
import open_clip
import torch
import torch.nn.functional as F
from PIL import Image, UnidentifiedImageError

MODEL_NAME = "MobileCLIP2-S2"
PRETRAINED = "dfndr2b"
SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_EMBEDDINGS = SCRIPT_DIR / "embeddings" / "mobileclip2_s2_prompts.npz"
DEFAULT_LOG_FILE = SCRIPT_DIR / "logs" / "server.log"
MAX_BODY_BYTES = 10 * 1024 * 1024
ALLOWED_CONTENT_TYPES = {"image/jpeg", "image/png"}
FALLBACK_LOGIT_SCALE = 100.0


def configure_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except (AttributeError, OSError):
                pass


class JsonLogger:
    def __init__(self, path: Path) -> None:
        self._lock = threading.Lock()
        path.parent.mkdir(parents=True, exist_ok=True)
        self._file = path.open("a", encoding="utf-8", buffering=1)

    def write(self, event: str, **fields: object) -> None:
        record: dict[str, object] = {
            "time": datetime.now().astimezone().isoformat(timespec="milliseconds"),
            "event": event,
        }
        record.update(fields)
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
        with self._lock:
            print(line, flush=True)
            self._file.write(line + "\n")
            self._file.flush()

    def close(self) -> None:
        with self._lock:
            self._file.close()


def load_text_embeddings(path: Path) -> torch.Tensor:
    if not path.is_file():
        raise FileNotFoundError(path)
    with np.load(path, allow_pickle=False) as archive:
        missing = [key for key in ("positive_mean", "negative_mean") if key not in archive.files]
        if missing:
            raise ValueError(f"embedding 文件缺少字段：{', '.join(missing)}")
        positive = np.asarray(archive["positive_mean"], dtype=np.float32)
        negative = np.asarray(archive["negative_mean"], dtype=np.float32)
    if positive.ndim != 1 or negative.ndim != 1 or positive.shape != negative.shape:
        raise ValueError("positive_mean 与 negative_mean 必须是等长的 1 维向量")
    if positive.size == 0 or not np.all(np.isfinite(positive)) or not np.all(np.isfinite(negative)):
        raise ValueError("embedding 不能为空或包含 NaN/Inf")
    if np.linalg.norm(positive) < 1e-6 or np.linalg.norm(negative) < 1e-6:
        raise ValueError("embedding 不能是零向量")
    vectors = torch.from_numpy(np.stack((positive, negative), axis=0)).float()
    return F.normalize(vectors, dim=-1)


def load_model(device: str) -> tuple[torch.nn.Module, object]:
    model, _, preprocess = open_clip.create_model_and_transforms(MODEL_NAME, pretrained=PRETRAINED, device=device)
    model.eval()
    return model, preprocess


def resolve_logit_scale(model: torch.nn.Module) -> float:
    raw_scale = getattr(model, "logit_scale", None)
    if raw_scale is None:
        return FALLBACK_LOGIT_SCALE
    if not isinstance(raw_scale, torch.Tensor):
        raw_scale = torch.tensor(raw_scale, dtype=torch.float32)
    with torch.no_grad():
        scale = float(raw_scale.detach().float().exp().item())
    if not math.isfinite(scale) or scale <= 0:
        raise ValueError("模型返回了无效的 logit_scale")
    return scale


class InferenceService:
    def __init__(self, model: torch.nn.Module, preprocess: object, text_features: torch.Tensor, device: str, threshold: float) -> None:
        self.model = model
        self.preprocess = preprocess
        self.device = torch.device(device)
        self.text_features = F.normalize(text_features.float(), dim=-1).to(self.device)
        self.threshold = float(threshold)
        self.logit_scale = resolve_logit_scale(model)
        self._lock = threading.Lock()

    def infer(self, image_bytes: bytes) -> dict[str, object]:
        with Image.open(io.BytesIO(image_bytes)) as image:
            rgb = image.convert("RGB")
        with self._lock, torch.no_grad():
            tensor = self.preprocess(rgb).unsqueeze(0).to(self.device)
            image_features = F.normalize(self.model.encode_image(tensor).float(), dim=-1)
            similarities = (image_features @ self.text_features.T).squeeze(0)
            positive_similarity = float(similarities[0].item())
            negative_similarity = float(similarities[1].item())
            logits = torch.stack((similarities[0], similarities[1])).float() * self.logit_scale
            score = float(torch.softmax(logits, dim=0)[0].item())
        is_young_woman = bool(score >= self.threshold)
        return {
            "is_young_woman": is_young_woman,
            "label": "年轻女性" if is_young_woman else "非年轻女性",
            "score": round(score, 4),
            "positive_similarity": positive_similarity,
            "negative_similarity": negative_similarity,
            "threshold": self.threshold,
        }


class InferenceHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], handler: type[BaseHTTPRequestHandler], *, service: InferenceService, logger: JsonLogger) -> None:
        self.service = service
        self.logger = logger
        super().__init__(server_address, handler)


class InferenceHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "MobileCLIP2Server/1.0"
    sys_version = ""

    def log_message(self, format: str, *args: object) -> None:
        return

    def do_GET(self) -> None:
        self._dispatch("GET")

    def do_POST(self) -> None:
        self._dispatch("POST")

    def do_PUT(self) -> None:
        self._dispatch("PUT")

    def do_DELETE(self) -> None:
        self._dispatch("DELETE")

    def do_PATCH(self) -> None:
        self._dispatch("PATCH")

    def do_HEAD(self) -> None:
        self._dispatch("HEAD")

    def do_OPTIONS(self) -> None:
        self._dispatch("OPTIONS")

    def do_TRACE(self) -> None:
        self._dispatch("TRACE")

    def do_CONNECT(self) -> None:
        self._dispatch("CONNECT")

    def _request_path(self) -> str:
        raw_path = getattr(self, "path", "") or ""
        try:
            return urlsplit(raw_path).path
        except ValueError:
            return raw_path

    def _dispatch(self, method: str) -> None:
        self._started_at = time.perf_counter()
        try:
            path = self._request_path()
            if path == "/infer":
                if method == "POST":
                    self._handle_infer()
                else:
                    self._respond_error(
                        HTTPStatus.METHOD_NOT_ALLOWED,
                        "Method not allowed; use POST /infer",
                        extra_headers={"Allow": "POST"},
                        close_connection=True,
                    )
            elif path == "/health":
                if method == "GET":
                    service = self.server.service
                    self._respond(HTTPStatus.OK, {"status": "ok", "model": MODEL_NAME, "threshold": service.threshold})
                else:
                    self._respond_error(
                        HTTPStatus.METHOD_NOT_ALLOWED,
                        "Method not allowed; use GET /health",
                        extra_headers={"Allow": "GET"},
                        close_connection=True,
                    )
            else:
                self._respond_error(HTTPStatus.NOT_FOUND, "Not found", close_connection=True)
        except Exception:
            traceback.print_exc()
            try:
                self._respond_error(HTTPStatus.INTERNAL_SERVER_ERROR, "Internal server error", close_connection=True)
            except Exception:
                traceback.print_exc()

    def _read_body(self) -> tuple[bytes | None, tuple[int, str] | None]:
        transfer_encoding = self.headers.get("Transfer-Encoding", "").strip().lower()
        if transfer_encoding and transfer_encoding != "identity":
            return None, (HTTPStatus.BAD_REQUEST, "Transfer-Encoding is not supported; send raw bytes with Content-Length")
        raw_length = self.headers.get("Content-Length")
        if raw_length is None:
            return None, (HTTPStatus.LENGTH_REQUIRED, "Content-Length header is required")
        try:
            length = int(raw_length.strip())
        except (TypeError, ValueError):
            return None, (HTTPStatus.BAD_REQUEST, "Invalid Content-Length header")
        if length < 0:
            return None, (HTTPStatus.BAD_REQUEST, "Invalid Content-Length header")
        if length == 0:
            return None, (HTTPStatus.BAD_REQUEST, "Empty request body")
        if length > MAX_BODY_BYTES:
            return None, (413, f"Request body too large; maximum is {MAX_BODY_BYTES} bytes")
        body = self.rfile.read(length)
        if len(body) != length:
            return None, (HTTPStatus.BAD_REQUEST, "Incomplete request body")
        return body, None

    def _handle_infer(self) -> None:
        started_at = time.perf_counter()
        content_type = self.headers.get("Content-Type", "")
        mime_type = content_type.split(";", 1)[0].strip().lower()
        if mime_type not in ALLOWED_CONTENT_TYPES:
            self._respond_error(
                HTTPStatus.UNSUPPORTED_MEDIA_TYPE,
                "Unsupported Content-Type; expected image/jpeg or image/png",
                close_connection=True,
            )
            return
        body, error = self._read_body()
        if error is not None:
            status, message = error
            self._respond_error(status, message, close_connection=True)
            return
        assert body is not None
        try:
            result = self.server.service.infer(body)
        except (UnidentifiedImageError, Image.DecompressionBombError, OSError, ValueError, SyntaxError):
            self._respond_error(HTTPStatus.BAD_REQUEST, "Invalid or undecodable image")
            return

        latency_ms = round((time.perf_counter() - started_at) * 1000, 2)
        payload = {
            "is_young_woman": result["is_young_woman"],
            "label": result["label"],
            "score": result["score"],
            "positive_similarity": result["positive_similarity"],
            "negative_similarity": result["negative_similarity"],
            "threshold": result["threshold"],
            "latency_ms": latency_ms,
        }
        self._respond(
            HTTPStatus.OK,
            payload,
            log_fields={
                "is_young_woman": result["is_young_woman"],
                "label": result["label"],
                "score": result["score"],
                "positive_similarity": result["positive_similarity"],
                "negative_similarity": result["negative_similarity"],
                "threshold": result["threshold"],
                "latency_ms": latency_ms,
            },
        )

    def _respond_error(
        self,
        status: int,
        message: str,
        *,
        extra_headers: dict[str, str] | None = None,
        close_connection: bool = False,
    ) -> None:
        self._respond(
            status,
            {"error": message},
            extra_headers=extra_headers,
            include_body=(getattr(self, "command", "") != "HEAD"),
            close_connection=close_connection,
            log_fields={"error": message},
        )

    def send_error(self, code: int, message: str | None = None, explain: str | None = None) -> None:
        try:
            default_message = self.responses.get(code, ("Error", ""))[0]
        except Exception:
            default_message = "Error"
        self._respond_error(code, message or default_message, close_connection=True)

    def _respond(
        self,
        status: int,
        payload: dict[str, object],
        *,
        extra_headers: dict[str, str] | None = None,
        include_body: bool = True,
        close_connection: bool = False,
        log_fields: dict[str, object] | None = None,
    ) -> None:
        status_code = int(status)
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        if close_connection:
            self.close_connection = True
        try:
            self.send_response(status_code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            if close_connection:
                self.send_header("Connection", "close")
            for name, value in (extra_headers or {}).items():
                self.send_header(name, value)
            self.end_headers()
            if include_body:
                self.wfile.write(body)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass

        started_at = getattr(self, "_started_at", None)
        if started_at is None:
            started_at = time.perf_counter()
        fields: dict[str, object] = {
            "status": status_code,
            "is_young_woman": None,
            "score": None,
            "latency_ms": round((time.perf_counter() - started_at) * 1000, 2),
        }
        if log_fields:
            fields.update(log_fields)
        client_address = getattr(self, "client_address", None)
        client = client_address[0] if isinstance(client_address, tuple) and client_address else None
        self.server.logger.write(
            "request",
            method=getattr(self, "command", ""),
            path=self._request_path(),
            client=client,
            **fields,
        )


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="MobileCLIP2-S2 本地零样本二分类 HTTP 服务。")
    parser.add_argument("--host", default="0.0.0.0", help="监听地址（默认：0.0.0.0）")
    parser.add_argument("--port", type=int, default=8765, help="监听端口（默认：8765）")
    parser.add_argument("--threshold", type=float, default=0.5, help="判定为女性的概率阈值，范围 [0, 1]（默认：0.5）")
    parser.add_argument("--device", default="cpu", help="推理设备，如 cpu、cuda（默认：cpu）")
    parser.add_argument("--prompts-embeddings", type=Path, default=DEFAULT_EMBEDDINGS, help="预计算 embedding 的 .npz 路径（默认：脚本目录/embeddings/mobileclip2_s2_prompts.npz）")
    parser.add_argument("--log-file", type=Path, default=DEFAULT_LOG_FILE, help="请求日志文件（默认：脚本目录/logs/server.log）")
    args = parser.parse_args(argv)
    if not math.isfinite(args.threshold) or not 0.0 <= args.threshold <= 1.0:
        parser.error("--threshold 必须是 [0, 1] 内的有限数值")
    if not 0 <= args.port <= 65535:
        parser.error("--port 必须在 0 到 65535 之间")
    return args


def main(argv: list[str] | None = None) -> int:
    configure_stdio()
    args = parse_args(argv)
    try:
        logger = JsonLogger(args.log_file)
    except OSError as exc:
        print(f"错误：无法打开日志文件 {args.log_file}：{exc}", file=sys.stderr, flush=True)
        return 1

    try:
        embeddings_path = args.prompts_embeddings
        try:
            text_features = load_text_embeddings(embeddings_path)
        except FileNotFoundError:
            print(
                f"错误：找不到预计算的文本 embedding：{embeddings_path}\n"
                f"请先运行预计算脚本：python {SCRIPT_DIR / 'precompute_prompts.py'}",
                file=sys.stderr,
                flush=True,
            )
            logger.write("startup_error", error="missing_embeddings", embeddings=str(embeddings_path))
            return 1
        except (OSError, ValueError, KeyError) as exc:
            print(
                f"错误：无法读取文本 embedding {embeddings_path}：{exc}\n请重新运行 precompute_prompts.py。",
                file=sys.stderr,
                flush=True,
            )
            logger.write("startup_error", error=str(exc), embeddings=str(embeddings_path))
            return 1

        logger.write(
            "startup",
            message="loading_model",
            model=MODEL_NAME,
            pretrained=PRETRAINED,
            device=args.device,
            embeddings=str(embeddings_path),
        )
        try:
            model, preprocess = load_model(args.device)
            service = InferenceService(model, preprocess, text_features, args.device, args.threshold)
        except Exception as exc:
            traceback.print_exc()
            print(f"错误：加载模型失败：{exc}", file=sys.stderr, flush=True)
            logger.write("startup_error", error=f"model_load_failed: {exc}")
            return 1

        try:
            server = InferenceHTTPServer((args.host, args.port), InferenceHandler, service=service, logger=logger)
        except OSError as exc:
            print(f"错误：无法监听 {args.host}:{args.port}：{exc}", file=sys.stderr, flush=True)
            logger.write("startup_error", error=f"bind_failed: {exc}", host=args.host, port=args.port)
            return 1

        _, actual_port = server.server_address[:2]
        logger.write(
            "startup",
            message="ready",
            model=MODEL_NAME,
            pretrained=PRETRAINED,
            device=str(service.device),
            threshold=service.threshold,
            logit_scale=round(service.logit_scale, 4),
            embedding_dim=int(text_features.shape[1]),
            embeddings=str(embeddings_path),
            host=args.host,
            port=actual_port,
            log_file=str(args.log_file),
        )
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            logger.write("shutdown", message="KeyboardInterrupt")
        finally:
            server.server_close()
        return 0
    finally:
        logger.close()


if __name__ == "__main__":
    raise SystemExit(main())
