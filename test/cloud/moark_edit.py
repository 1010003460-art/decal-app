"""模力方舟（Moark）图像编辑最小调用：multipart POST /v1/images/edits。

用法：
  set MOARK_API_KEY=...   （PowerShell: $env:MOARK_API_KEY='...'）
  python test/cloud/moark_edit.py <model> <image> <prompt-file> <size> <out.json>

只用标准库（multipart 手写），不依赖 requests。
"""
import json
import os
import sys
import urllib.error
import urllib.request
import uuid

API = "https://api.moark.com/v1/images/edits"


def run(model: str, image: str, prompt: str, size: str, out: str) -> int:
    key = os.environ.get("MOARK_API_KEY")
    if not key:
        print("MOARK_API_KEY not set")
        return 2
    boundary = "----dsh" + uuid.uuid4().hex
    chunks = []

    def field(name: str, value: str):
        chunks.append(("--" + boundary + "\r\n").encode())
        chunks.append((f'Content-Disposition: form-data; name="{name}"\r\n\r\n').encode())
        chunks.append(value.encode("utf-8"))
        chunks.append(b"\r\n")

    def file_field(name: str, path: str):
        with open(path, "rb") as f:
            data = f.read()
        fname = os.path.basename(path).replace('"', "")
        chunks.append(("--" + boundary + "\r\n").encode())
        chunks.append((f'Content-Disposition: form-data; name="{name}"; filename="{fname}"\r\n'
                       "Content-Type: image/jpeg\r\n\r\n").encode())
        chunks.append(data)
        chunks.append(b"\r\n")

    field("model", model)
    field("prompt", prompt)
    if size and size not in ("-", "0", "none"):
        field("size", size)
    for k in ("width", "height"):
        if os.environ.get("MOARK_" + k.upper()):
            field(k, os.environ["MOARK_" + k.upper()])
    field("response_format", "url")
    file_field("image", image)
    chunks.append(("--" + boundary + "--\r\n").encode())
    body = b"".join(chunks)

    req = urllib.request.Request(API, data=body, method="POST", headers={
        "Authorization": "Bearer " + key,
        "Content-Type": "multipart/form-data; boundary=" + boundary,
        "Accept": "application/json",
    })
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            raw = r.read()
            status = r.status
    except urllib.error.HTTPError as e:
        raw = e.read()
        status = e.code
    except Exception as e:  # noqa
        print("request error:", repr(e))
        return 1
    text = raw.decode("utf-8", "replace")
    with open(out, "w", encoding="utf-8") as f:
        f.write(text)
    print("HTTP", status, "bytes", len(raw), "->", out)
    print(text[:1200])
    return 0 if 200 <= status < 300 else 1


if __name__ == "__main__":
    if len(sys.argv) != 6:
        print(__doc__)
        sys.exit(2)
    m, img, pf, sz, o = sys.argv[1:6]
    with open(pf, encoding="utf-8") as fh:
        pr = fh.read()
    sys.exit(run(m, img, pr, sz, o))
