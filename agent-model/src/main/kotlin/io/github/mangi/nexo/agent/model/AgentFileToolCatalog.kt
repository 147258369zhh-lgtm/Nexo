package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object AgentFileToolCatalog {
    const val MAX_CURSOR_CHARS = 16_384
    val deliveryNames = AgentFileToolNames.deliveryNames
    val writeNames = AgentFileToolNames.writeNames
    val names = AgentFileToolNames.names

    fun appendTo(tools: JSONArray) {
        val limits = io.github.mangi.nexo.data.repository.RuntimeLimitsProvider.current()
        val maxDownloadMb = limits.browserDownloadMaxMb
        val maxDownloadBytes = (maxDownloadMb.toLong() * 1024L * 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        tools.put(tool("download_media", "显式下载一个完整 HTTP(S) 媒体或成果文件，完整接收并校验后登记到当前会话/会议的成果；自动归档已启用时会复制到用户选定的总目录，按 publication 和 visible_path 报告。只发送匿名 GET，不读取浏览器登录状态、Cookie或认证信息；需要登录的链接应使用对应连接器或MCP资源读取。不会扫描或自动抓取正文中的链接。默认最多8 MiB，当前可设到${maxDownloadMb} MiB；可传SHA-256校验。", properties()
            .put("url", text("明确的完整HTTP(S)下载URL；不接受用户名/密码或其他协议。", 8192))
            .put("name", text("可选的展示文件名。", 255))
            .put("max_bytes", integer("下载大小上限，默认8388608字节，最大${maxDownloadBytes}。", 1, maxDownloadBytes))
            .put("expected_sha256", text("可选的预期SHA-256摘要，64位十六进制。", 64)), listOf("url")))
        tools.put(tool("make_directory", "创建目录；create_parents=true 时补齐父目录。不会覆盖已存在的普通文件。", properties()
            .put("path", path()).put("create_parents", JSONObject().put("type", "boolean").put("default", false)), listOf("path")))
        for (name in listOf("copy_file", "move_file")) {
            tools.put(tool(name, if (name == "copy_file") "复制文件或目录；目标存在时拒绝覆盖，结果指向真实目标。" else "移动文件或目录；目标存在时拒绝覆盖。", properties()
                .put("source", path()).put("destination", path()), listOf("source", "destination")))
        }
        tools.put(tool("delete_file", "删除明确路径；递归目录删除必须显式 recursive=true。按本 Run 审批策略执行，不允许删除文件系统根目录或当前工作区根目录。", properties()
            .put("path", path()).put("recursive", JSONObject().put("type", "boolean").put("default", false)), listOf("path")))
        tools.put(tool("deliver_file", "把当前 Nexo 工作区内的一个普通文件登记到当前会话或会议室的文件；如已配置生成文件归档目录，还会尝试复制到该目录。只接受当前用户工作区内的文件，不能用于导出任意设备文件。检查 publication 和 message 了解目录复制结果。", properties()
            .put("path", path()).put("label", text("可选的展示文件名；省略时使用真实文件名。", 255)), listOf("path")))
        tools.put(tool("read_file", "读取 UTF-8 文本。已知路径直接读取；返回的 next_offset_bytes 是准确续读位置，续读同时传 expected_revision。支持 start_line 定位；超长行可分段，二进制请使用对应媒体工具。", properties()
            .put("path", path())
            .put("android_input", JSONObject().put("type", "boolean").put("description",
                "Linux 读取本轮 Android 附件时传 environment=linux、android_input=true 和原 Android path。分页继续使用原 Android path。"))
            .put("csv_summary", JSONObject().put("type", "object")
                .put("description", "核对 CSV 行数、分类小计和总计时，传入实际表头列名。设备读取整表并做精确十进制求和，返回 size_bytes、rows（不含表头）、by_group、total。与分页参数互斥。")
                .put("properties", JSONObject().put("group_by", text("分类列名。", 4096))
                    .put("sum_column", text("需要求和的数值列名。", 4096)))
                .put("required", JSONArray(listOf("group_by", "sum_column"))).put("additionalProperties", false))
            .put("offset_bytes", integer("字节起点，默认 0；续读使用上次 next_offset_bytes，不要自行推算。", 0))
            .put("max_bytes", integer("单次文本字节预算，默认 16000；为兼容旧调用接受更大值，但实际最多返回 16000 字节。", 4, 262144))
            .put("start_line", integer("可选的 1 起始行号，按行读取时 offset_bytes 应省略或为 0；远距离定位受扫描预算限制，检查 start_line_reached。", 1))
            .put("max_lines", integer("最多返回多少行，默认 200；超长单行也受字节预算限制。", 1, 2000))
            .put("include_line_hashes", JSONObject().put("type", "boolean").put("default", false).put("description", "返回最多 200 个完整行的行号与原文哈希；字节续读无法确定行首时不返回哈希。"))
            .put("expected_revision", revision()), listOf("path")))
        tools.put(tool("write_file", "创建、完整覆盖或追加 UTF-8 文件；会创建父目录。局部修改请用 edit_file。expected_revision 可防止覆盖已变化的文件；atomic 说明后端是否原子替换。", properties()
            .put("path", path()).put("content", text("完整文件内容或追加内容，UTF-8 编码后最多 512 KiB。", 524288))
            .put("append", JSONObject().put("type", "boolean").put("default", false))
            .put("expected_revision", revision()), listOf("path", "content")))
        tools.put(tool("edit_file", "宽容替换不超过 512 KiB 的 UTF-8 文件中的文本，按精确、忽略行尾空白/CRLF、唯一公共缩进偏移顺序匹配。歧义时返回行号，可用 line_hash 或 line_number 定位。", properties()
            .put("path", path())
            .put("old_text", text("单处编辑时必须提供的旧文本，与文件中内容完全一致，不可为空。", 524288).put("minLength", 1))
            .put("new_text", text("单处编辑时的替换文本；空字符串表示删除匹配片段。", 524288))
            .put("replace_all", JSONObject().put("type", "boolean").put("default", false))
            .put("line_hash", text("匹配首行原文（不含换行）SHA-256 前 12 位。", 12))
            .put("line_number", integer("可选的 1 起始行号。", 1))
            .put("edits", JSONObject().put("type", "array").put("description", "可选的批量编辑列表，按顺序在同一文件内原子应用（1 到 50 项）；与 old_text/new_text 二选一。")
                .put("minItems", 1).put("maxItems", 50)
                .put("items", JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("old_text", text("必须与当前编辑步骤中的文本完全匹配，不可为空。", 524288).put("minLength", 1))
                    .put("new_text", text("替换内容，空字符串表示删除匹配片段。", 524288))
                    .put("replace_all", JSONObject().put("type", "boolean").put("default", false))
                    .put("line_hash", text("可选的匹配行 SHA-256 前 12 位。", 12))
                    .put("line_number", integer("可选的 1 起始行号。", 1)))
                    .put("required", JSONArray(listOf("old_text", "new_text")))
                    .put("additionalProperties", false)))
            .put("expected_revision", revision()), listOf("path")))
        tools.put(tool("file_sha256", "离线计算已授权普通文件的 SHA-256；支持二进制，不返回原文，不写文件。",
            properties().put("path", path()), listOf("path")))
        tools.put(tool("stat_file", "查询已知文件或目录的规范路径、类型、大小及版本，不读取正文。", properties()
            .put("android_input", JSONObject().put("type", "boolean").put("description",
                "Linux 使用会话的 Android 文件引用前，传 environment=linux、android_input=true 和原 Android path。验证当前挂载后返回 linux_path。"))
            .put("path", path()), listOf("path")))
        tools.put(tool("list_directory", "分页列出直接子项，返回结构化条目与 next_offset。下一页使用相同路径、next_offset 和 expected_revision；has_more=false 才表示列举完成。", properties()
            .put("path", path()).put("show_hidden", JSONObject().put("type", "boolean").put("default", false))
            .put("limit", integer("原始目录单页条目数，默认 80，隐藏项过滤后可能不足此数。", 1, 200))
            .put("offset", integer("目录枚举位置，默认 0；续页使用 next_offset。", 0))
            .put("expected_revision", revision()), emptyList()))
        tools.put(tool("glob_files", "按路径模式递归查找工作目录内的文件。支持 *、?、**，默认跳过隐藏目录且不追踪目录链接。结果有界；继续查询使用原样 cursor，partial=true 时不能断言已搜索全部文件。", properties()
            .put("path", path()).put("pattern", text("相对于搜索目录的模式，例如 **/*.json。", 500).put("minLength", 1))
            .put("limit", integer("最多返回条目数，默认 80。", 1, 200))
            .put("cursor", text("上次查询返回的不透明续查游标，保持所有查询条件不变。", MAX_CURSOR_CHARS))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("pattern")))
        tools.put(tool("grep_files", "在工作目录的 UTF-8 文本中搜索字面文本或正则表达式（regex=true），返回路径、行号与匹配行（可选前后 context_lines 上下文）。默认字面区分大小写；按条目和字节预算分段扫描，可通过游标续查。", properties()
            .put("path", path()).put("query", text("要查找的字面文本，或 regex=true 时的单行正则表达式。", 500).put("minLength", 1))
            .put("glob", text("相对于目录的文件模式，默认 **/*。", 500))
            .put("limit", integer("最多返回匹配条数，默认 50。", 1, 200))
            .put("cursor", text("上次查询返回的续查游标，保持所有查询条件不变。", MAX_CURSOR_CHARS))
            .put("case_sensitive", JSONObject().put("type", "boolean").put("default", true))
            .put("regex", JSONObject().put("type", "boolean").put("default", false))
            .put("context_lines", integer("可选的匹配前后上下文行数（0 到 5），默认 0。", 0, 5))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("query")))
    }

    private fun properties(): JSONObject = JSONObject()
        .put("environment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "linux")))
            .put("description", "文件路径所属环境（默认 android）：读写或搜索 Linux 环境内的路径（如 /workspace、/workspace/mounts/<name>、/root）时必须显式传 linux；使用 Android 宿主路径时传 android。不能使用宿主 rootfs 路径代替 guest 路径。"))
        .put("identity", JSONObject().put("type", "string").put("enum", JSONArray(listOf("user", "root")))
            .put("description", "可选的宿主执行身份；Android 已确认 Root 授权时默认 root，否则 user，与终端一致。Linux 按所选后端解析，PRoot 使用 user，chroot 使用 root。"))
        .put("cwd", text("可选的工作目录；省略时与终端共用当前环境的默认工作区，实际路径见本次执行上下文。", 4096))

    private fun path(): JSONObject = text("绝对路径或相对于 cwd 的路径；仅接受文件系统路径，不接受 content URI。使用已导入文件的路径时操作的是该副本。", 4096)
    private fun revision(): JSONObject = text("上一次文件或目录结果中的 revision；不同环境和身份的版本不能混用。", 256)
    private fun text(description: String, max: Int): JSONObject = JSONObject().put("type", "string").put("description", description).put("maxLength", max)
    private fun integer(description: String, minimum: Int, maximum: Int? = null): JSONObject =
        JSONObject().put("type", "integer").put("description", description).put("minimum", minimum)
            .also { if (maximum != null) it.put("maximum", maximum) }

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
            .put("additionalProperties", false).put("required", JSONArray(required))
        return AgentToolSchema.function(name, description, schema)
    }
}
