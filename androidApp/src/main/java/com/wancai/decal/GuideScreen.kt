package com.wancai.decal

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 界面与操作说明（对应原型 #guide）。 */
class GuideScreen(private val host: Context) : FrameLayout(host) {

    private val density = host.resources.displayMetrics.density
    private fun dp(v: Float): Int = host.dp(v)
    private val densityF: Float = density

    init {
        visibility = GONE
        setBackgroundColor(0xCC05070B.toInt())
        isClickable = true
        setOnClickListener { close() }

        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(0xF5141720.toInt(), 0x1FFFFFFF, 1f, 18f, host)
            clipToOutline = true
            isClickable = true
            setOnClickListener { }
        }
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            leftMargin = dp(12f); rightMargin = dp(12f); topMargin = dp(28f); bottomMargin = dp(28f)
        })

        val head = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(12f), dp(12f), dp(10f))
        }
        head.addView(host.tv("界面重构与操作说明", 15f, UI.TXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = host.tv("关闭", 11.5f, 0xFFA6B0C2.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
            background = roundBg(0x0FFFFFFF, 0x14FFFFFF, 1f, 9f, host)
            isClickable = true
            setOnClickListener { close() }
        }
        head.addView(closeBtn)
        panel.addView(head)
        panel.addView(View(host).apply { setBackgroundColor(0x12FFFFFF) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        val scroll = ScrollView(host).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(20f))
        }
        scroll.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        section(body, "新建项目 · 画布像素大小", listOf(
            "首次打开先进入「新建项目」页：选择常用预设或输入自定义宽高（64–8192 px），点「创建画布」进入编辑器。",
            "常用预设：手机竖屏 1080×1920 / 手机横屏 1920×1080 / 方形主图 1080×1080 / 小红书 1242×1660 / 社交 4:5 1080×1350 / A4 印刷 2480×3508。",
            "比例锁与交换：默认锁定比例，改宽自动算高；点锁解锁后可独立输入；⇄ 一键交换宽高；自定义尺寸时预设自动取消高亮。",
            "换画布：「⋯ 更多 → 新建项目」显示当前画布像素，点击可重新选尺寸创建（重置画布内容，可撤销）。",
        ))
        section(body, "画布缩放条（顶栏下方）", listOf(
            "100% = 适应画布：初始按舞台大小完整显示；滑块 25%–400%，− / ＋ 每次 ±10%。",
            "放大后可平移：拖动滑块时保持选中与选框；用右下角圆形鼠标盘按住拖动来平移画布查看细节。",
            "一键复位：点右侧百分比数字回到 100% 适应画布；新建项目自动复位。",
        ))
        section(body, "画布直接操作 · 手柄", listOf(
            "拖本体移动：直接按住任意元素拖动即可移动（限制在可摆范围内）。",
            "四角自由透视：选中元素后拖动四角手柄，单个角可独立拖出透视（像 PS 自由变换）。",
            "顶部旋转手柄：选中元素上方出现圆点，拖动即可旋转（步进 1°，范围 ±60°）。",
            "点空白处：取消选中，四角手柄与旋转手柄隐藏；点元素重新选中。",
            "点空画布 / 画布外黑场：同时收回底部工具弹窗；在空白处按住拖动则是平移画布（放大后可直接拖，不必用右下角圆盘）。",
            "双指捏合：两指都落在当前选中的元素上 → 等比缩放该元素（20%–500%，与原尺寸中心对齐、同步「大小」滑杆）；落在空白处 → 缩放画布整体视图（25%–400%，同步顶部缩放条），双指同时移动可边缩边平移。",
        ))
        section(body, "圆形鼠标盘（右下角）", listOf(
            "左半 L · 左键：轻点 = 应用并收起当前工具弹窗；没有弹窗时确认当前编辑。",
            "右半 R · 右键：轻点 = 打开快捷菜单（自动贴合 / 看原图 / 重置贴花 / 导出图片 / 界面说明）。",
            "按住拖动（位移 ≥ 8px）：调节画布整体位置，画布跟手平移，不触发左键和右键；两半变暗显示「平移」。",
            "平移范围：用顶部缩放条放大画布（>100%）后出现可平移区域，拖到边缘自动停住。平移属于视图操作，不取消当前选中。",
        ))
        section(body, "底部工具坞与抽屉", listOf(
            "工具坞四个入口：图层 / 调整 / 效果 / 文字；再点一次已打开的入口或点抽屉把手可收起。",
            "抽屉浮在画布之上，不挤压画布尺寸；打开时圆盘自动上移到抽屉上方，选中元素若被压住则自动平移视口让出来。",
            "顶部「导出」：打开导出抽屉（分辨率 4096 上限 / 2048、格式 JPEG 95% / PNG、保存到相册 Pictures/XiuGeXiaoTu）。",
            "右下角圆形完成按钮：有抽屉时收起抽屉并确认应用；无抽屉时打开导出。",
        ))
        section(body, "调整抽屉", listOf(
            "大小（0–500%，100% 在长条正中）：100% = 导入图片的原始像素尺寸，按当前中心缩放元素；旋转（-60°~60°）；表面融合（0–100%，默认 65%）；接触阴影（0–100%）。",
            "点滑杆右侧数值：单项恢复默认（100% / 0° / 65% / 0%）；右上「重置」：恢复全部调整参数并保留位置。",
            "同一滑杆连续拖动合并为一步撤销历史。",
        ))
        section(body, "效果抽屉 · 混合模式", listOf(
            "图层混合：27 种模式按 Photoshop 默认分组（正常 / 变暗 / 变亮 / 对比 / 差值 / 色彩），点选即应用并回到效果面板。",
            "遮挡：按衣物/皮肤轮廓与折边裁掉贴花溢出（默认开，关掉则贴花完整盖过衣领）。深度预览：把画布上的图片也转成灰度预览立体贴合，导出仍是正常照片。",
            "贴图去黑：均匀黑底商品图手动处理，透明 PNG 不受影响；可再次点击恢复原贴图。",
            "场景贴合：底图照片识别一次（深度凹凸、光影、缝隙/褶皱、折角转角、衣物/皮肤物体），之后添加任意元素（图片 / 文字）都能自由拖动、缩放、旋转，按当前位置实时重算贴合，不再锁死在第一次位置；只导入 1 张图时会先识别为底图，再放贴图或新建文字即可贴合。底图默认是「最底层可见图片图层」，也可选中任意图片在「效果→场景贴合」点「设为底图」显式指定（不移动图层、跨文件夹生效，文件夹外的素材同样贴合；底图请放在素材下方以免遮挡）。拖动中用低密度跟手预览，松手后精算。效果→「识别场景」可手动重跑识别（换底图后自动重跑）。选中贴花/图片图层后，下方的「表面融合」滑杆同时控制：明暗贴合、褶皱凹凸位移（纹路顺着明暗弯进褶皱）、布色渗透与彩色高光；拉到 0 就回到纯贴花。效果→「柔化描边」可把贴花自带的深色外描边融入图案（不改原图，可随时关回）。文字图层同样走曲面贴合：先渲染成透明位图再套用同一套光影/褶皱/轮廓，始终所见即所得，可随时重新编辑文字内容、颜色与描边；默认用中明度印刷色+无硬描边，字号滑杆直接改变实际字大小。",
        ))
        section(body, "文字抽屉", listOf(
            "文字是独立的文字图层（像 PS 文字层）：点底部「文字」时若当前没有文字图层，会自动新建一个「文字」图层并选中；也可在面板里点「＋ 新建文字」再建一个。",
            "内容（≤12 字）、字号（0–500，默认 100）、字重（粗体开关）、填充（单色 / 渐变 + 色板 + 渐变角度）、描边（无 / 单色 / 渐变 + 宽度 0–20 + 色板 + 角度）；「调整→大小」0–500%，100% 在长条正中，左半缩小、右半放大。",
            "修改实时预览在画布上；「应用文字」保留文字图层并回到画布，可继续拖动 / 缩放 / 旋转 / 调层级 / 混合 / 导出；「取消」撤回本次文字修改；「恢复默认」回到初始样式。",
        ))
        section(body, "图层抽屉 · 文件夹 · 背景", listOf(
            "图层列表：第 1 行最上层；文件夹可展开/折叠（点箭头），眼睛图标控制显隐（父文件夹隐藏时子项同步隐藏）。",
            "添加图片：点「＋ 添加图片」直接打开系统相册，可多选，最多 5 张；每张生成一个图片图层并置顶。",
            "文件夹：点「＋ 文件夹」新建，点动作区「编组」把当前元素收进新文件夹；按住行尾 ≡ 拖动可排序，拖到文件夹行中部即放进文件夹。",
            "动作区：置顶 / 上移 / 下移 / 置底 / 复制 / 删除 / ＋文件夹 / 编组 / 重命名；长按图层行也可重命名。",
            "删除文件夹：先点「删除」出现两态确认——「连同内容删除」或「仅删文件夹」（内容上移到上层）。",
            "所有元素都可删除，删空后画布为空提示，可撤销恢复。",
            "背景：「＋ 添加背景」展开 4 个预设单色（白 / 蓝 / 绿 / 黑）；当前背景卡可查看并点垃圾桶删除（透明棋盘格）；场景背景使用内置场景插画。",
        ))
        section(body, "撤销 / 重做（上一步 / 下一步）", listOf(
            "顶栏箭头：撤销 = 上一步，重做 = 下一步；无历史时置灰；执行后提示「已撤销 / 已重做 · 动作名」。",
            "会记录的操作：添加图片、新建文件夹、编组、重命名、复制、删除、层级调整（按钮与拖动）、显隐、折叠、拖动/角点/旋转、4 条调整滑杆与单项恢复默认、重置调整、新建文字图层、文字全部修改与应用/取消/重置、混合模式、遮挡/深度/去黑、自动贴合、背景增删、重置全部。",
            "连续滑杆与连续输入合并为一步；最多保留 60 步。",
        ))
        section(body, "导出", listOf(
            "分辨率：长边上限 4096 或 2048（只缩小不放大，按画布原始像素等比计算）。",
            "格式：JPEG 95%（不透明）/ PNG（透明画布保留透明）。",
            "保存位置：系统相册 Pictures/XiuGeXiaoTu/，导出完成后 Toast 提示尺寸与格式。",
        ))
        section(body, "我的 · 会员与设置", listOf(
            "入口：「⋯ 更多 → 我的 · 会员与设置」或新建项目页右上角「我的」。",
            "商业化（演示）：Pro 权益、订阅方案（月付 ¥18 / 年付 ¥128 / 永久 ¥298）、免费额度与增值服务；支付未接入，仅界面演示。",
            "用户设置（即时生效并持久化）：默认画布尺寸、默认背景、参考网格、默认导出分辨率与格式、导出后自动存相册（演示）、遮挡/深度/去黑默认、匿名统计、清除缓存、清除撤销历史、检查更新、界面说明、隐私协议摘要。",
        ))
    }

    private fun section(parent: LinearLayout, title: String, lines: List<String>) {
        val head = TextView(host).apply {
            text = title
            textSize = 13f
            setTextColor(0xFF9BD8FF.toInt())
            setTypeface(typeface, Typeface.BOLD)
        }
        parent.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f); bottomMargin = dp(5f)
        })
        for (line in lines) {
            val tv = TextView(host).apply {
                text = "· $line"
                textSize = 11.5f
                setTextColor(0xFFB7C1D0.toInt())
                setLineSpacing(dp(3f).toFloat(), 1f)
                includeFontPadding = false
            }
            parent.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4f)
            })
        }
    }

    fun open() {
        visibility = VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(180).start()
    }

    fun close() {
        if (visibility != VISIBLE) return
        animate().alpha(0f).setDuration(140).withEndAction { visibility = GONE }.start()
    }
}
