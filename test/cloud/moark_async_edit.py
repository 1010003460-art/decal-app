"""模力方舟异步图像编辑（支持 mask 只改指定区域）。POST /v1/async/images/edits + 轮询 /v1/task/{id}。

用法：
  $env:MOARK_API_KEY='...'
  python test/cloud/moark_async_edit.py <model> <image> <mask> <prompt-file> <size> <out.json>
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE = "https://api.moark.com/v1"


def multipart(url, fields, files, key):
    boundary = "----dsh" + uuid.uuid4().hex
    chunks = []
    for k, v in fields.items():
        chunks.append(("--" + boundary + "\r\n").encode())
        chunks.append((f'Content-Disposition: form-data; name="{k}"\r\n\r\n').encode())
        chunks.append(str(v).encode("utf-8"))
        chunks.append(b"\r\n")
    for k, path in files.items():
        with open(path, "rb") as f:
            data = f.read()
        ct = "image/png" if path.lower().endswith(".png") else "image/jpeg"
        chunks.append(("--" + boundary + "\r\n").encode())
        chunks.append((f'Content-Disposition: form-data; name="{k}"; filename="{os.path.basename(path)}"\r\n'
                       f"Content-Type: {ct}\r\n\r\n").encode())
        chunks.append(data)
        chunks.append(b"\r\n")
    chunks.append(("--" + boundary + "--\r\n").encode())
    req = urllib.request.Request(url, data=b"".join(chunks), method="POST", headers={
        "Authorization": "Bearer " + key,
        "Content-Type": "multipart/form-data; boundary=" + boundary,
    })
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def get(url, key):
    req = urllib.request.Request(url, headers={"Authorization": "Bearer " + key})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def main():
    model, image, mask, prompt_file, size, out = sys.argv[1:7]
    key = os.environ.get("MOARK_API_KEY")
    if not key:
        print("MOARK_API_KEY not set")
        return 2
    prompt = open(prompt_file, encoding="utf-8").read()
    url = BASE + "/async/images/edits"
    st, body = multipart(url, {"model": model, "prompt": prompt, "size": size, "response_format": "url"},
                         {"image": image, "mask": mask}, key)
    print("submit:", st, body[:600])
    if st >= 300:
        open(out, "w", encoding="utf-8").write(body)
        return 1
    j = json.loads(body)
    tid = j.get("task_id") or j.get("id") or (j.get("data") or {}).get("task_id")
    if not tid:
        print("no task_id", body[:600])
        return 1
    for i in range(90):
        time.sleep(4)
        st, b = get("https://moark.com/api/v1/task/" + tid, key)
        try:
            r = json.loads(b)
        except Exception:
            print("poll", i, st, b[:200]); continue
        status = r.get("status")
        print("poll", i, status)
        if status in ("succeeded", "success", "completed", "done", "SUCCEEDED"):
            open(out, "w", encoding="utf-8").write(b)
            print("RESULT:", b[:1200])
            return 0
        if status in ("failed", "canceled", "error"):
            open(out, "w", encoding="utf-8").write(b)
            print("FAILED:", b[:1200])
            return 1
    print("timeout")
    return 1


if __name__ == "__main__":
    sys.exit(main())
