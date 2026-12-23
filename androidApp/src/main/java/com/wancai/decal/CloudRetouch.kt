package com.wancai.decal

/**
 * 云端 AI 精修接口（预留 · 服务端模型尚未部署，当前调用会明确返回不可用）。
 *
 * 设计定位：端侧实时轨（[RetouchEngine]）负责拖滑杆时 60fps 出预览；
 * 重型模型（AI 皮肤局部重绘 / 五官修复 / 4× 超分）放云端，按需调用：
 *   · 换图时端侧只做一次 FaceMesh + 皮肤分割并缓存，供实时轨使用
 *   · 用户点「AI 云端精修」时，把「当前原图 + 美颜参数 + 人脸 ROI」上传，
 *     服务端按流水线（人脸对齐 → 局部重绘 → 掩码融合 → 超分）返回精修后的 PNG
 *   · 结果作为一层缓存写回客户端，之后拖滑杆仍在端侧实时轨预览
 *
 * 服务端规划的模型与体积（均为 Apache-2.0 / MIT 可商用）：
 *   · GFPGAN v1.4（332 MB，人脸修复）· RetinaFace + face parsing（104 + 81 MB，对齐与区域）
 *   · Real-ESRGAN x4plus（64 MB，超分）· LaMa（196 MB，去瑕疵局部重绘）
 * 注意：CodeFormer 为 S-Lab 非商用许可，不得用于本服务。
 *
 * 接入方式：服务端上线后，把 [ENDPOINT] 指向实际地址并实现 [submit] 的网络请求即可，
 * 请求/响应字段（[Request] / [Response]）就是接口契约，客户端 UI 与调用点不用改。
 */
object CloudRetouch {

    /** 占位地址：与现有云应用同域，服务端落地后替换为精修路由。 */
    const val ENDPOINT = "https://decal-app.app.workbuddy.host/.cloud/retouch/v1/enhance"

    /** 服务端是否已就绪；未就绪时面板上按钮给出明确说明，不假装能用。 */
    fun isAvailable(): Boolean = false

    /** 上传请求：原图 + 参数 + 人脸区域。图片用 base64（JPEG 95% 或 PNG）。 */
    data class Request(
        val imageBase64: String,
        val params: Map<String, Float>,
        val maxSide: Int,
        val cropFace: Boolean,
        val clientVersion: String,
    )

    /** 精修响应：成功返回整图 base64；失败给 error 文案。 */
    data class Response(
        val ok: Boolean,
        val imageBase64: String?,
        val model: String?,
        val ms: Long?,
        val error: String?,
    )

    /**
     * 提交精修任务。当前服务端未部署，固定回调不可用；上线后在此发 HTTPS 请求
     * （需登录态：复用 CloudAuth 的会话 token，服务端按账号做频率与 Pro 权益校验）。
     */
    fun submit(req: Request, cb: (Response) -> Unit) {
        cb(Response(ok = false, imageBase64 = null, model = null, ms = null, error = "云端 AI 精修接口已预留 · 服务端上线后开放"))
    }
}
