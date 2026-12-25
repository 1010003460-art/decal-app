# 云端重绘实测（模力方舟 / Moark）

目标：本地 build 25 场景贴合之后，把贴好的黄色衬衫 MAX 印花送云端图像编辑模型重绘，检查能否达到「像本来印在布上」的视觉。

## 选型（2026-12-25 查询价）

| 模型 | 接口 | 价格 | 备注 |
|---|---|---|---|
| **Qwen-Image-Edit**（本次使用） | `POST https://api.moark.com/v1/images/edits` 同步图生图 | **0.05 元/次**（1024 档） | 中文指令 + 文字编辑 + 材质一致性较好 |
| LongCat-Image-Edit | 同上 / 异步 | 0.05 元/次 | 同价；没试 |
| Qwen-Image-Edit-2511 | 同上 / 异步 | 0.10 元/次 | 更新版 |
| FLUX.1 Kontext dev | 同上 | 0.05 元/次（1024） | 同价；没试 |

「图像编辑」类模型里 0.05 元/次是最低档；更便宜的「单图生图」类（约 0.03）不是指令编辑模型，未采用。
价格来源：https://moark.com/serverless-api?model=Qwen-Image-Edit&tab=info 等模型页，以控制台账单为准。

## 输入

- `input_app_build25_100_crop.jpg`：模拟器里 build 25 自动场景贴合（表面融合 100%）后「导出」的 1080×1920 画布，裁掉白边得到 984×1368。
- 请求参数：`model=Qwen-Image-Edit`、`width=736`、`height=1024`、`size` 不传。
  - 实测 `size=984x1368` → 400「参数无效 'size'」；`width/height` 高度 >1024 → 400「height 必须在 8 到 1024」。最终用 736×1024 成功。
- 提示词：`prompt_edit.txt`（普通融合）与 `prompt_edit_v2.txt`（强调保留位置/大小/其余像素）。

## 结果

| 文件 | 说明 |
|---|---|
| `qwen_v3.png` | 第一次成功：普通融合提示词，736×1024 |
| `qwen_v4.png` | 第二次成功：强调保持原位置/大小的提示词，736×1024 |
| `screenshots/cloud_qwen_edit_compare_v3_v4.png` | 输入 vs 重绘① vs 重绘② |
| `screenshots/cloud_qwen_edit_compare.png` | 输入 vs 重绘①（大图对比） |

### 观察

- 观感：**明显比本地贴图更真实**。印花随布料褶皱起弯，有像样的明暗和高光，衣领/门襟自然压在图案前面，像是印在缎面衬衫上；第二次（v4）缎面光泽更强。
- 漂移：模型会把整图轻微重绘——人物脸部/头发、背景有变化（脸部区域平均像素差约 45/255），**MAX 图案被放大了约 20~30%**，两次提示词强调保持大小也没完全压住。
- 分辨率：输出被限制在最长边 1024（736×1024），原始 984×1368，接 App 若不放大，清晰度会降。
- 成本：成功调用 2 次 ≈ 0.10 元；另有 2 次 400 参数错误（未进入生成，不应计费，以账单为准）。

## 复跑

PowerShell：

```powershell
$env:MOARK_API_KEY = '<你的模力方舟 key，勿写入仓库>'
$env:MOARK_WIDTH = '736'; $env:MOARK_HEIGHT = '1024'
python test/cloud/moark_edit.py 'Qwen-Image-Edit' 'test/cloud/input_app_build25_100_crop.jpg' 'test\cloud\prompt_edit.txt' '-' 'test\cloud\resp.json'
# resp.json 里 data[0].url 为结果图（临时链接约 1 天有效），下载保存
```

脚本只用 Python 标准库，key 只从环境变量读取，不写入任何文件。
