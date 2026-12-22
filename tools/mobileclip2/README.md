# MobileCLIP2 本地年轻女性画面二分类工具

给安卓端“每秒一帧 JPEG”准备的本地 Python HTTP 推理服务：用 PyTorch 在 CPU 上跑 MobileCLIP2-S2 零样本二分类，判断当前画面是否偏向“年轻女性”正向语义。只依赖本目录，不修改安卓工程其他文件。

> 这是零样本语义打分，不是人脸/年龄/性别识别模型，也没有经过业务数据校准；**“年轻”是主观视觉语义，不能当作准确的年龄判定**，阈值仍需用真实抓帧校准。
>
> **业务边界（真机实测）**：当前提示词判断的是“年轻女性（含年轻女性跳舞） vs 非年轻女性”，不是“美女跳舞 vs 其他”。实测静态年轻女性小说广告（只有人像、没有舞蹈）会得到高分，并在 16 帧窗口结束时触发上滑。如果只希望跳过“年轻女性跳舞”视频，应把正/负向改为“跳舞的年轻女性 vs 非跳舞的年轻女性/其他”，重新预计算并重启服务；旧“女性”提示词的离线小样本中这样改可把静态女性广告从 0.859 降到 0.069 左右，但尚未用真实业务流验证，因此默认未切换。

## 目录

| 路径 | 说明 |
| --- | --- |
| `prompts.json` | 正/负向英文 prompt（正向 10 条、负向 14 条） |
| `precompute_prompts.py` | 计算并保存归一化文本 embedding、类均值及 metadata |
| `server.py` | 标准库 `ThreadingHTTPServer` + PyTorch 推理服务 |
| `requirements.txt` | 实测通过的固定版本（Windows CPU） |
| `embeddings/mobileclip2_s2_prompts.npz` | 已生成：正/负类均值与逐条 embedding |
| `embeddings/mobileclip2_s2_prompts.metadata.json` | 已生成：模型、prompt、shape、生成时间等 |
| `logs/server.log` | 默认请求日志（UTF-8 JSON Lines，自动创建） |

## 安装（Windows CPU，推荐 uv）

`requirements.txt` 固定了本机实测版本：Python 3.12.14、torch 2.16.0+cpu、torchvision 0.29.2+cpu、open-clip-torch 4.3.0、pillow 13.0.0、numpy 2.5.5、huggingface-hub 2.8.0、timm 1.0.32；文件内已加 PyTorch CPU 源 `https://download.pytorch.org/whl/cpu`。GPU 机器请改用与本机 CUDA 匹配的 torch/torchvision，不要直接套用 `+cpu` 版本。

```powershell
cd D:\project\MyApp\tools\mobileclip2
uv venv .venv --python 3.12
uv pip install --python .venv\Scripts\python.exe -r requirements.txt
```

用 pip 也可以：

```powershell
py -3.12 -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
```

已有验证环境时，把下文的 `.venv\Scripts\python.exe` 换成该环境的 `python.exe` 即可。**首次运行（预计算或启动服务）会从 Hugging Face 下载 MobileCLIP2-S2，约 400MB**；之后使用本地缓存，可设 `HF_HUB_OFFLINE=1` 离线加载。需要代理时在启动前设置 `HTTPS_PROXY` / `HTTP_PROXY`。

## 预计算文本 embedding

仓库已带生成好的产物，直接启动服务即可。修改 `prompts.json` 后必须重新执行，然后重启服务：

```powershell
.venv\Scripts\python.exe precompute_prompts.py
.venv\Scripts\python.exe precompute_prompts.py --prompts prompts.json --output embeddings\mobileclip2_s2_prompts.npz --device cpu
```

- 默认 `--prompts`、`--output` 相对**脚本所在目录**，可从任意 cwd 运行；显式传入的相对路径相对当前 cwd。`--output` 必须为 `.npz`，同名 `.metadata.json` 自动写在旁边，父目录自动创建。
- 使用 `open_clip.create_model_and_transforms('MobileCLIP2-S2', pretrained='dfndr2b', device=...)` 的 tokenizer 和模型，在 `torch.no_grad()` 下逐条 `encode_text` 并 L2 归一化；正/负类各自取均值后再归一化。服务端加载时也会再次归一化文本均值。
- `.npz` 内容（均为 `float32`，512 维）：`positive_mean`、`negative_mean`（各 `(512,)`），`positive_embeddings`、`negative_embeddings`（各 `(条数, 512)`，保留逐条归一化向量）。
- metadata 记录 `schema_version`、`model`、`pretrained`、`generated_at`（UTC）、`dtype`、`embedding_dim`、`normalized`、`pooling`、`prompts` 原文列表、各数组 `shapes`、`output_file`。

## 启动服务

```powershell
.venv\Scripts\python.exe server.py
# 等价于：
.venv\Scripts\python.exe server.py --host 0.0.0.0 --port 8765 --threshold 0.5 --device cpu `
  --prompts-embeddings embeddings\mobileclip2_s2_prompts.npz --log-file logs\server.log
```

- 默认监听 `0.0.0.0:8765`、`--threshold 0.5`、`--device cpu`；默认 embedding 与日志路径都相对脚本目录，显式传入的相对路径相对当前 cwd。
- 启动时先校验并加载预计算 embedding，再加载模型；模型就绪后才开始 `serve_forever()`，stdout 出现 `"message": "ready"` 即就绪（含实际 `logit_scale`）。CPU 缓存加载实测约 9 秒。
- embedding 文件不存在时不会加载模型，stderr 明确提示先运行 `precompute_prompts.py`，进程以 1 退出，并写一条 `startup_error` 日志。
- `--threshold` 只改变 `is_young_woman` / `label`，不改变 `score`。`Ctrl+C` 停止。

## curl / PowerShell 测试

Windows PowerShell 中请用 `curl.exe`（`curl` 可能是别名）：

```powershell
curl.exe -s http://127.0.0.1:8765/health

# 发送原始 JPEG/PNG 字节
curl.exe -s -X POST "http://127.0.0.1:8765/infer" `
  -H "Content-Type: image/jpeg" `
  --data-binary "@D:\path\to\frame.jpg"

# 看 HTTP 状态码和错误体，例如把类型改错
curl.exe -s -i -X POST "http://127.0.0.1:8765/infer" `
  -H "Content-Type: text/plain" --data-binary "hello"
```

`/health` 返回：

```json
{"status":"ok","model":"MobileCLIP2-S2","threshold":0.5}
```

`/infer` 成功返回（示例为本机实测的真实猫照片，字段顺序可能不同）：

```json
{"is_young_woman":false,"label":"非年轻女性","score":0.1922,"positive_similarity":0.06686065346002579,"negative_similarity":0.09256073087453842,"threshold":0.5,"latency_ms":231.45}
```

## 接口说明

所有 JSON 响应为 `application/json; charset=utf-8`（UTF-8 字节），带 `Content-Length` 与 `Cache-Control: no-store`；`HEAD` 按 HTTP 规范不返回 body。

### `GET /health`

返回 200 和 `status`、`model`（`MobileCLIP2-S2`）、`threshold`。其他方法返回 405 JSON，`Allow: GET`。

### `POST /infer`

- 请求体为**原始图片字节**，不是 multipart 表单。`Content-Type` 主类型须为 `image/jpeg` 或 `image/png`（大小写不敏感，可带 `; charset=...` 等参数）。
- 请求体上限 **10 MiB（10,485,760 字节）**，需带合法 `Content-Length`。服务拒绝 `Transfer-Encoding: chunked`。
- Pillow 完整解码并转 RGB，再由 `create_model_and_transforms` 返回的 `preprocess`（Resize 256 / CenterCrop 256 / ToTensor / 模型归一化）处理；模型 `eval()` + `torch.no_grad()`，`encode_image` 后 L2 归一化。
- 线程安全：图像预处理与整次前向共用同一把锁串行执行，`ThreadingHTTPServer` 可同时接受连接但推理不并行，避免 CPU 过载和结果竞争。

返回字段：

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `is_young_woman` | bool | 正类概率是否达到阈值 |
| `label` | string | `"年轻女性"` 或 `"非年轻女性"` |
| `score` | float | 正类概率，四舍五入到 4 位小数，范围 [0, 1] |
| `positive_similarity` | float | 图像特征与正向文本均值的余弦相似度 |
| `negative_similarity` | float | 图像特征与负向文本均值的余弦相似度 |
| `threshold` | float | 本次启动使用的阈值 |
| `latency_ms` | float | 服务端处理耗时（毫秒，2 位小数）：从进入 `/infer` 起含读请求体、图片解码、预处理、推理，不含网络传输 |

### 打分公式

图像特征 `f` 已归一化；正向、负向文本均值在加载时再次归一化，记作 `t+`、`t-`：

```text
sim_pos = f · t+        sim_neg = f · t-
scale   = exp(model.logit_scale)    # 本机实测 55.8699；模型无该参数时回退 100
p       = softmax([sim_pos, sim_neg] * scale)[0]
        = sigmoid(scale * (sim_pos - sim_neg))
is_young_woman = p >= threshold      # 用未舍入的 p 判定
score    = round(p, 4)
```

注意：MobileCLIP 的 `model.logit_scale` 是**对数温度**，实际缩放是 `exp(logit_scale)`（与 open_clip 前向一致）。启动日志 `ready` 里的 `logit_scale` 是实际生效的缩放值。两类的 logits 同时乘同一个正数，softmax 只取决于相似度差，因此两类 prompt 均值若过于相似，分数会变保守。

### 状态码

| 状态码 | 场景 |
| --- | --- |
| 200 | 健康检查或推理成功 |
| 400 | 空 body、`Content-Length` 非法、body 提前断开、非图片/截断/解码失败（`Invalid or undecodable image`） |
| 404 | 未知路径（任意方法），`{"error":"Not found"}` |
| 405 | 路径存在但方法不对：`/infer` 仅 POST，`/health` 仅 GET；带 `Allow` 响应头 |
| 411 | 缺少 `Content-Length` |
| 413 | 声明的请求体超过 10 MiB |
| 415 | 缺少或不支持的 `Content-Type` |
| 500 | 其他未预期异常（JSON 错误，不返回堆栈） |

除 `HEAD` 按 HTTP 规范无 body 外，所有 4xx/5xx 均为 UTF-8 JSON，形如 `{"error":"Empty request body"}`，不会使服务崩溃。提前拒绝（未读取完整 body）时响应带 `Connection: close`。

## 日志

每个请求同时写到 stdout 与日志文件（默认脚本目录 `logs\server.log`，自动建目录，`--log-file` 可改），**UTF-8 编码的 JSON Lines**（每行一个 JSON）。启动/关闭事件也写入同一日志；默认日志为追加模式，需要干净日志可先清空或换 `--log-file`。stdout 启动时 `reconfigure(encoding="utf-8", errors="replace")`，已在 `PYTHONIOENCODING=gbk` 环境下实测中文 `"年轻女性"`/`"非年轻女性"` 无 `UnicodeEncodeError`；若 Windows 终端仍显示乱码，是终端代码页问题，文件内容本身是 UTF-8。

请求记录示例（成功推理含完整结果；健康检查/错误请求的 `is_young_woman`、`score` 为 `null`）：

```json
{"time":"2026-12-22T16:09:36.248+08:00","event":"request","method":"POST","path":"/infer","client":"127.0.0.1","status":200,"is_woman":true,"score":0.9999,"latency_ms":284.66,"label":"女性","positive_similarity":0.24081121385097504,"negative_similarity":0.07773958146572113,"threshold":0.5}
```

## Prompt 与阈值调参

当前 `prompts.json` 设计（正向 10 条、负向 14 条，结构 `{"positive": [...], "negative": [...]}`）：

- **正向**：年轻女性、漂亮的年轻女性、有吸引力的年轻女性、微笑看镜头的年轻女性、穿裙子的年轻女性、跳舞的年轻女性、舞台上表演的年轻女舞者、二十多岁的年轻女性、视频帧中的年轻女性。
- **负向**：年长女性、中年女性、五十多岁的女性、儿童、小女孩、十几岁女孩、男性、帅哥、一群男性、山水风景、动物、日常物品、带文字的屏幕、手机 App 界面——明确把年长女性与未成年女孩排除出“年轻女性”正类。

调参建议：

1. 只改 `prompts.json`，保持英文、描述画面里**看得见**的内容；增删后重新运行 `precompute_prompts.py` 并重启服务。不要手工改 `.npz`。
2. 当前用类均值，单条过于宽泛的 prompt 会被平均稀释；按实际误判补充有区分度的负向场景（例如具体是年长女性特写、儿童、游戏画面、聊天文字界面、卡通头像等），但不要把年轻女性误放进负向。两类条数不必严格相等，但差距过大会让均值偏向一方。
3. 先跑一批有标注的真实抓帧，观察 `score` 分布再定阈值：漏判多则降低 `--threshold`，误报多则提高。默认 0.5 只是概率中点，未经业务校准；建议用 Android 端真实 JPEG（含压缩、裁切、光照、遮挡）评估，而不是只凭示意画判断。
4. `score` 是两类 prompt 相对比较后的置信度，不是校准过的真实概率。换模型、改 prompt、改归一化方式后都必须重新预计算并重新评估；`--device cuda` 需自行安装 CUDA 版 torch。

## 自测记录（仅链路冒烟，不代表准确率）

2026-12-22 切换为“年轻女性”提示词后重新预计算，在 Windows x64、CPU、默认阈值 0.5 下实测新响应字段：

| 输入 | is_young_woman | label | score | latency_ms |
| --- | --- | --- | --- | --- |
| 旧抓帧：静态年轻女性小说广告 | true | 年轻女性 | 0.6895 | 298.44 |
| 旧抓帧：女装展示画面 1 | true | 年轻女性 | 0.6125 | 252.51 |
| 旧抓帧：女装展示画面 2 | false | 非年轻女性 | 0.2089 | 279.90 |
| 旧抓帧：女装展示画面 3 | false | 非年轻女性 | 0.2505 | 267.84 |
| 旧抓帧：女装展示画面 4 | false | 非年轻女性 | 0.2722 | 277.81 |
| 旧抓帧：男性画面 | false | 非年轻女性 | 0.0184 | 261.29 |
| 旧抓帧：游戏广告画面 | false | 非年轻女性 | 0.1002 | 256.45 |
| Commons 舞蹈照片 d04 | true | 年轻女性 | 0.9927 | 272.58 |
| Commons 舞蹈照片 d01 | false | 非年轻女性 | 0.3042 | 177.75 |

以上只证明新 embedding、HTTP 响应与安卓端字段约定已切换；“年轻”是主观视觉语义，阈值 0.5 未经真实业务流校准，小样本上的正负分布不能当作准确率。旧版对异常请求、并发与日志轮转的链路测试不在本次改动范围内重复执行。
