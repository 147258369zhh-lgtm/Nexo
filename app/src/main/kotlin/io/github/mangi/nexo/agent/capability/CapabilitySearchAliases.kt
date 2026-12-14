package io.github.mangi.nexo.agent.capability

/** Retrieval vocabulary for existing candidates. Source tags describe routes, never readiness. */
internal object CapabilitySearchAliases {
    private val purposes = mapOf(
        "terminal" to "linux ubuntu debian shell bash python python3 fastapi flask uvicorn node npm pip uv git 端口 port localhost 127.0.0.1 nexo cli nexo命令 pdf ffmpeg pandoc tex 编程 脚本 终端 命令 文档转换 视频转码 视频压缩 音频提取 安装依赖",
        "terminal_job" to "linux ubuntu shell python node 后台任务 长任务 后台脚本 任务日志",
        "terminal_daemon" to "linux ubuntu web server fastapi uvicorn vite node 端口 18000 后台服务 常驻进程 守护进程 本地服务",
        "skills_list" to "skills 技能库 列出技能 查找技能",
        "skills_read" to "skills 阅读技能 使用说明 指令",
        "skills_read_resource" to "skills 技能资源 参考资料",
        "web_search" to "web search 联网搜索 网页检索 网上查资料",
        "fetch_url" to "web fetch 网页抓取 打开链接 读取网址",
        "browser_use" to "browser web 浏览器 网页 内置浏览器 打开网页 预览网页 调试本地服务 localhost 127.0.0.1 多标签页 截图 DOM console network preview_file",
        "nexo_control" to "nexo控制 宿主控制 打开插件 打开页面 切换主题 设置 状态控制 control host ui plugins.open",
        "read_file" to "files code 读取文件 查看文本 审代码 代码审计 阅读源码",
        "write_file" to "files code 写入文件 保存文本 创建文件",
        "edit_file" to "files code 编辑文件 修改代码 替换代码 patch",
        "delete_file" to "files 删除文件 移除文件",
        "list_directory" to "files code 列出目录 查看文件夹 目录结构 浏览项目",
        "stat_file" to "files 检查文件 文件状态 文件信息",
        "glob_files" to "files code find 按文件名查找 路径匹配 搜索代码文件",
        "grep_files" to "files code search 搜索文件内容 全文检索 查找代码 审计代码",
        "plan_manage" to "plan checklist 计划模式 计划清单 步骤规划 任务拆解 执行进度",
        "goal_manage" to "goal objective 持久目标 目标模式 验收条件 预算 长程任务",
        "notepad_manage" to "notepad notes 记事本 便签 草稿 记录",
        "request_user_input" to "ask question clarify popup 提问 询问用户 选择框 确认需求 弹窗 澄清",
        "deliver_file" to "交付文件 发送文件 导出成果 分享文件 workspace 产物 deliver artifact",
        "cloud_document" to "ocr embedding rerank 扫描件识字 文字识别 解析文档 提取表格 翻译 向量",
        "cloud_media" to "image video music audio draw paint edit image 文生图 生成图片 画图 画画 生图 改图 修图 P图 绘图 生成视频 图生视频 文生视频 视频理解 音乐 作曲 媒体",
        "subagent" to "subagent agent 子智能体 派发 分担 拆解 并行 调研 专家 审查 规划 编码",
        "subagent_profile" to "subagent profile 子智能体模板 专家角色 预设",
        "connector_call" to "connector 连接器 api rest graphql websocket mcp 外部服务 第三方接口 调用接口 连接服务",
        "automation_manage" to "自动化 定时任务 计划任务 周期任务 触发器 cron schedule proactive 提醒 日程自动化",
        "get_clipboard" to "剪贴板 读取剪贴板 粘贴板 clipboard paste",
        "open_uri" to "打开链接 打开网址 跳转应用 deep link deeplink uri scheme 地图导航 拨号 发邮件 intent",
        "input_text" to "输入英文 追加文本 输入数字",
        "type_text" to "输入文本 输入中文 微信发消息 打字 输入框 发送",
        "observe_screen" to "查看屏幕 观察界面 截屏 截图 虚拟屏 UI树",
        "launch_app" to "打开应用 启动应用 启动微信 虚拟屏 运行app 打开软件 launch app",
        "search_apps" to "搜索应用 查找软件 包名",
        "tap_element" to "点击元素 点击控件 按钮 发送",
        "tap" to "点击屏幕 坐标点击",
        "tap_area" to "点击区域 区域点击",
        "press_key" to "按键 返回 回车 发送 paste",
        "scroll" to "滑动 滚动 翻页",
        "scroll_element" to "滚动元素 列表滑动",
        "present_to_user" to "呈现主屏 切回主屏 虚拟屏展示",
        "release_gui" to "释放屏幕 结束控制 退出虚拟屏",
        "wait_for_text" to "等待文本 页面加载",
        "wait_for_package" to "等待应用 切换完成",
        "plugin" to "微应用 mini app miniapp 插件 插件开发 安装插件 停用插件 管理插件 调试插件 预览插件 live space plugin2",
        "mail_status" to "mail email 邮箱 邮件 账号状态 收件箱",
        "mail_check_inbox" to "mail email inbox 邮箱 邮件 收件箱 查邮件 未读邮件",
        "mail_read_message" to "mail email read 邮箱 邮件 读取邮件 查看邮件 正文",
        "mail_search" to "mail email search 邮箱 邮件 搜索邮件 查找邮件",
        "mail_send" to "mail email send 邮箱 邮件 发送邮件 写邮件 回复邮件",
        "drive_status" to "drive cloud 网盘 云盘 115 夸克 阿里云盘 存储状态",
        "drive_list_folder" to "drive cloud folder 网盘 云盘 目录 文件列表 浏览网盘",
        "drive_search" to "drive cloud search 网盘 云盘 搜索文件 查找网盘",
        "drive_download" to "drive cloud download 网盘 云盘 下载文件 保存到本地",
        "drive_upload" to "drive cloud upload 网盘 云盘 上传文件 备份到网盘",
    )

    fun purpose(id: String): String = purposes[id] ?: when {
        id.startsWith("mail_") -> "mail email 邮箱 邮件 收发邮件"
        id.startsWith("drive_") -> "drive cloud 网盘 云盘 文件管理"
        else -> ""
    }

    private val taskWords = mapOf(
        "video" to "视频", "videos" to "视频", "audio" to "音频",
        "compress" to "压缩", "compression" to "压缩", "transcode" to "转码",
        "spreadsheet" to "表格", "spreadsheets" to "表格", "workbook" to "工作簿 表格",
        "worksheet" to "工作表 表格", "sort" to "排序", "sorts" to "排序", "sorting" to "排序",
        "column" to "按列", "columns" to "按列", "deduplicate" to "去重", "dedup" to "去重",
    )
    private val englishWords = Regex("[A-Z]+(?=[A-Z][a-z])|[A-Z]?[a-z]+|[A-Z]+")

    fun taskTerms(id: String, description: String): String = englishWords.findAll("$id $description")
        .mapNotNull { taskWords[it.value.lowercase(java.util.Locale.ROOT)] }.distinct().joinToString(" ")

    fun source(id: String, namespace: String): String = when {
        id in terminalTools -> "android 安卓本机 linux 指定实例 发行版"
        id == "input_text" -> "android 安卓设备 adb 无线调试"
        id in guiNativeTools -> "android 安卓设备 虚拟屏 手机控制"
        id == "plugin" || id.startsWith("plugin__") -> "plugin2 二代插件 新版插件"
        namespace == "mcp" || id.startsWith("mcp_") -> "mcp 外部工具协议"
        namespace == "desktop" || namespace == "ssh" -> "远端电脑 远程电脑"
        id == "cloud_document" || id == "cloud_media" -> "云端 云服务"
        id == "connector_call" -> "连接器 外部接口"
        id == "browser_use" -> "内置浏览器 网页自动化"
        id == "nexo_control" -> "宿主控制 应用内操作"
        id == "automation_manage" -> "定时自动化 主动任务"
        id.startsWith("mail_") -> "邮箱 邮件连接器"
        id.startsWith("drive_") -> "云盘 网盘连接器"
        else -> ""
    }

    private val terminalTools = setOf("terminal", "terminal_job", "terminal_daemon")
    private val guiNativeTools = setOf(
        "observe_screen", "launch_app", "search_apps", "tap_element", "tap", "tap_area",
        "type_text", "press_key", "scroll", "scroll_element", "present_to_user", "release_gui",
        "wait_for_text", "wait_for_package",
    )
}
