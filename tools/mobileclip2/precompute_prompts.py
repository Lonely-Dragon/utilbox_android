#!/usr/bin/env python3
"""Precompute normalized MobileCLIP2-S2 text embeddings for prompts.json."""

from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import open_clip
import torch
import torch.nn.functional as F

MODEL_NAME = "MobileCLIP2-S2"
PRETRAINED = "dfndr2b"
SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_PROMPTS = SCRIPT_DIR / "prompts.json"
DEFAULT_OUTPUT = SCRIPT_DIR / "embeddings" / "mobileclip2_s2_prompts.npz"


def configure_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except (AttributeError, OSError):
                pass


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="计算 MobileCLIP2-S2 的正/负类文本 embedding，并保存为 .npz + metadata.json。"
    )
    parser.add_argument("--prompts", type=Path, default=DEFAULT_PROMPTS, help="prompts JSON 路径（默认：脚本目录/prompts.json）")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT, help="输出 .npz 路径（默认：脚本目录/embeddings/mobileclip2_s2_prompts.npz）")
    parser.add_argument("--device", default="cpu", help="推理设备，如 cpu、cuda（默认：cpu）")
    return parser.parse_args()


def load_prompts(path: Path) -> dict[str, list[str]]:
    with path.open("r", encoding="utf-8") as handle:
        data = json.load(handle)
    if not isinstance(data, dict):
        raise ValueError("顶层必须是 JSON 对象，包含 positive 和 negative 两个列表")

    prompts: dict[str, list[str]] = {}
    for key in ("positive", "negative"):
        values = data.get(key)
        if not isinstance(values, list) or not values:
            raise ValueError(f"'{key}' 必须是非空字符串列表")
        if not all(isinstance(value, str) and value.strip() for value in values):
            raise ValueError(f"'{key}' 中的每一条必须是非空字符串")
        prompts[key] = [value.strip() for value in values]

    seen: set[str] = set()
    for values in prompts.values():
        for value in values:
            folded = value.casefold()
            if folded in seen:
                raise ValueError(f"提示词重复：{value!r}")
            seen.add(folded)
    return prompts


def encode_normalized(model: torch.nn.Module, tokenizer: object, prompts: list[str], device: str) -> torch.Tensor:
    tokens = tokenizer(prompts).to(device)
    with torch.no_grad():
        features = model.encode_text(tokens)
    return F.normalize(features.float(), dim=-1)


def main() -> int:
    configure_stdio()
    args = parse_args()
    if args.output.suffix.lower() != ".npz":
        raise SystemExit("错误：--output 必须以 .npz 结尾")

    try:
        prompts = load_prompts(args.prompts)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        raise SystemExit(f"错误：读取提示词失败（{args.prompts}）：{exc}")

    print(f"已读取提示词：正向 {len(prompts['positive'])} 条，负向 {len(prompts['negative'])} 条")
    print(f"正在加载 {MODEL_NAME}（pretrained={PRETRAINED}，device={args.device}）...")
    model, _, _ = open_clip.create_model_and_transforms(MODEL_NAME, pretrained=PRETRAINED, device=args.device)
    model.eval()
    tokenizer = open_clip.get_tokenizer(MODEL_NAME)

    positive_embeddings = encode_normalized(model, tokenizer, prompts["positive"], args.device)
    negative_embeddings = encode_normalized(model, tokenizer, prompts["negative"], args.device)
    positive_mean = F.normalize(positive_embeddings.mean(dim=0), dim=-1)
    negative_mean = F.normalize(negative_embeddings.mean(dim=0), dim=-1)

    arrays = {
        "positive_mean": positive_mean.detach().cpu().numpy().astype(np.float32, copy=False),
        "negative_mean": negative_mean.detach().cpu().numpy().astype(np.float32, copy=False),
        "positive_embeddings": positive_embeddings.detach().cpu().numpy().astype(np.float32, copy=False),
        "negative_embeddings": negative_embeddings.detach().cpu().numpy().astype(np.float32, copy=False),
    }

    args.output.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(args.output, **arrays)

    metadata_path = args.output.with_suffix(".metadata.json")
    metadata = {
        "schema_version": 1,
        "model": MODEL_NAME,
        "pretrained": PRETRAINED,
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z"),
        "dtype": "float32",
        "embedding_dim": int(positive_mean.shape[0]),
        "normalized": True,
        "pooling": "L2-normalize each prompt embedding, average within each class, then L2-normalize the class mean",
        "prompts": prompts,
        "shapes": {name: list(array.shape) for name, array in arrays.items()},
        "output_file": args.output.name,
    }
    with metadata_path.open("w", encoding="utf-8", newline="\n") as handle:
        json.dump(metadata, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print(f"embedding 维度：{positive_mean.shape[0]}，dtype=float32，已做 L2 归一化")
    print(f"已保存 embedding：{args.output}")
    print(f"已保存 metadata：{metadata_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
