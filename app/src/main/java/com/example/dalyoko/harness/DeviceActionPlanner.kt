package com.example.dalyoko.harness

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

data class OpenAppRequest(val app: String, val path: String?)

data class ReminderRequest(
    val hour: Int,
    val minute: Int,
    val message: String,
    val dayOffset: Int?,
    val method: String,
)

data class SaveNoteRequest(val title: String, val content: String, val targetApp: String?)

data class ComposeMessageRequest(
    val app: String,
    val text: String,
    val recipient: String?,
    val mode: String,
)

data class DialRequest(val rawNumber: String, val cleanNumber: String)

data class SmsDraftRequest(val number: String?, val text: String)

object DeviceActionPlanner {
    val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    val MEMO_KEYWORDS = setOf("备忘录", "笔记", "便签", "memo", "notes", "note")
    val MEMO_PACKAGES = listOf(
        "com.miui.notes",
        "com.huawei.notepad",
        "com.coloros.note",
        "com.vivo.notes",
        "com.samsung.android.app.notes",
        "com.google.android.keep",
        "com.android.notes",
    )

    private val aliasEntries = listOf(
        "微信" to "com.tencent.mm",
        "wechat" to "com.tencent.mm",
        "weixin" to "com.tencent.mm",
        "哔哩哔哩" to "tv.danmaku.bili",
        "b站" to "tv.danmaku.bili",
        "bilibili" to "tv.danmaku.bili",
        "bili" to "tv.danmaku.bili",
        "x" to "com.twitter.android",
        "twitter" to "com.twitter.android",
        "推特" to "com.twitter.android",
        "qq" to "com.tencent.mobileqq",
        "腾讯qq" to "com.tencent.mobileqq",
        "支付宝" to "com.eg.android.AlipayGphone",
        "alipay" to "com.eg.android.AlipayGphone",
        "淘宝" to "com.taobao.taobao",
        "taobao" to "com.taobao.taobao",
        "抖音" to "com.ss.android.ugc.aweme",
        "小红书" to "com.xingin.xhs",
        "知乎" to "com.zhihu.android",
        "微博" to "com.sina.weibo",
        "高德" to "com.autonavi.minimap",
        "高德地图" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap",
        "网易云音乐" to "com.netease.cloudmusic",
        "网易云" to "com.netease.cloudmusic",
        "qq音乐" to "com.tencent.qqmusic",
        "京东" to "com.jingdong.app.mall",
        "美团" to "com.sankuai.meituan",
        "钉钉" to "com.alibaba.android.rimet",
        "腾讯会议" to "com.tencent.wemeet.app",
    )

    fun normalizeQuery(raw: String): String = raw.trim().lowercase().replace(" ", "")

    fun aliasPackage(query: String): String? {
        val key = normalizeQuery(query)
        return aliasEntries.firstOrNull { normalizeQuery(it.first) == key }?.second
    }

    fun validateAppQuery(raw: String): String {
        val q = raw.trim()
        require(q.isNotEmpty()) { "应用名称不能为空" }
        require(q.length <= 80) { "应用名称过长（最多 80 字）" }
        return q
    }

    fun bestLabelMatch(query: String, candidates: List<Pair<String, String>>): Pair<String, String>? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val pool = candidates.filterNot { it.second == "com.example.dalyoko" || it.second.startsWith("com.example.dalyoko.") }
        pool.firstOrNull { it.first.trim().lowercase() == q }?.let { return it }
        return pool.firstOrNull { it.first.trim().lowercase().contains(q) }
    }

    fun parseOpenApp(jsonText: String): OpenAppRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val app = validateAppQuery(obj.string("app").orEmpty())
        val path = obj.string("path")?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(it.length <= 300) { "目标页面参数过长" }
        }
        return OpenAppRequest(app, path)
    }

    private fun JsonObject.intValue(name: String): Int? {
        val el = this[name] ?: return null
        val p = runCatching { el.jsonPrimitive }.getOrNull() ?: return null
        return p.intOrNull ?: p.contentOrNull?.trim()?.toIntOrNull()
    }

    fun parseReminder(jsonText: String): ReminderRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val hour = obj.intValue("hour") ?: throw IllegalArgumentException("请提供有效的提醒小时 hour（0–23）")
        val minute = obj.intValue("minute") ?: 0
        require(hour in 0..23) { "提醒小时必须在 0 到 23 之间（24 小时制）" }
        require(minute in 0..59) { "提醒分钟必须在 0 到 59 之间" }
        val message = obj.string("message")?.trim().orEmpty()
        require(message.isNotEmpty()) { "提醒内容 message 不能为空" }
        require(message.length <= 200) { "提醒内容过长（最多 200 字）" }
        val dayOffset = obj.intValue("dayOffset")
        if (dayOffset != null) require(dayOffset in 0..30) { "dayOffset 仅支持 0（今天）到 30，省略表示自动顺延" }
        val rawMethod = obj.string("method")?.trim()?.lowercase().orEmpty()
        val method = when (rawMethod) {
            "", "alarm", "clock", "闹钟" -> "alarm"
            "calendar", "日程", "日历" -> "calendar"
            else -> throw IllegalArgumentException("提醒方式 method 仅支持 alarm（系统闹钟）或 calendar（日历日程）")
        }
        return ReminderRequest(hour, minute, message, dayOffset, method)
    }

    fun computeTargetTimeMillis(
        nowMillis: Long,
        hour: Int,
        minute: Int,
        dayOffset: Int?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        require(hour in 0..23 && minute in 0..59) { "提醒时间超出有效范围" }
        require(dayOffset == null || dayOffset in 0..30) { "dayOffset 必须在 0 到 30 之间" }
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        var target = (if (dayOffset != null) now.toLocalDate().plusDays(dayOffset.toLong()) else now.toLocalDate())
            .atTime(hour, minute)
        if (dayOffset == null && !target.isAfter(now.toLocalDateTime().plusMinutes(1))) {
            target = target.plusDays(1)
        }
        return target.atZone(zone).toInstant().toEpochMilli()
    }

    private val timeFormatter = DateTimeFormatter.ofPattern("MM月dd日 HH:mm")

    fun formatTargetTime(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDateTime().format(timeFormatter)

    fun parseSaveNote(jsonText: String): SaveNoteRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val title = (obj.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名笔记").take(80)
        val content = obj.string("content").orEmpty().let {
            if (it.isBlank()) throw IllegalArgumentException("备忘录正文 content 不能为空") else it
        }
        require(content.length <= 50_000) { "备忘录正文过长（最多 50,000 字）" }
        val target = obj.string("targetApp")?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(it.length <= 80) { "目标备忘录名称过长" }
        }
        return SaveNoteRequest(title, content, target)
    }

    fun parseComposeMessage(jsonText: String): ComposeMessageRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val app = validateAppQuery(obj.string("app").orEmpty())
        val text = obj.string("text")?.trim().orEmpty()
        require(text.isNotEmpty()) { "消息内容 text 不能为空" }
        require(text.length <= 10_000) { "消息内容过长（最多 10,000 字）" }
        val recipient = obj.string("recipient")?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(it.length <= 80) { "联系人名称过长" }
        }
        val mode = when (obj.string("mode")?.trim()?.lowercase().orEmpty()) {
            "", "share", "chooser" -> "share"
            "copy_open", "copy", "open" -> "copy_open"
            else -> throw IllegalArgumentException("mode 仅支持 share（带到联系人选择）或 copy_open（复制并打开首页）")
        }
        return ComposeMessageRequest(app, text, recipient, mode)
    }

    fun cleanPhoneNumber(raw: String, optional: Boolean = false): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() && optional) return null
        require(trimmed.length <= 40) { "电话号码格式过长" }
        val clean = trimmed.filter { it !in setOf(' ', '-', '(', ')', '\t') }
        require(clean.matches(Regex("^\\+?\\d{2,20}$"))) {
            "电话号码格式不正确（仅支持数字、前导 +、空格/短横线；不支持星号井号或字母）：$trimmed"
        }
        return clean
    }

    fun parseDial(jsonText: String): DialRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val raw = obj.string("number").orEmpty()
        val clean = cleanPhoneNumber(raw) ?: throw IllegalArgumentException("电话号码不能为空")
        return DialRequest(raw.trim(), clean)
    }

    fun parseSmsDraft(jsonText: String): SmsDraftRequest {
        val obj = ToolArguments.parseObject(jsonText)
        val number = cleanPhoneNumber(obj.string("number").orEmpty(), optional = true)
        val text = obj.string("text")?.trim().orEmpty()
        require(text.isNotEmpty()) { "短信文案 text 不能为空" }
        require(text.length <= 10_000) { "短信文案过长（最多 10,000 字）" }
        return SmsDraftRequest(number, text)
    }

    fun summaryFor(toolName: String, argumentsJson: String): String? = when (toolName) {
        DeviceDialTool.TOOL_NAME -> runCatching {
            val r = parseDial(argumentsJson)
            "打开拨号键盘填入号码：${r.cleanNumber}（绝不自动拨出，需你点拨号键）"
        }.getOrNull()

        DeviceComposeSmsTool.TOOL_NAME -> runCatching {
            val r = parseSmsDraft(argumentsJson)
            "短信代写预填（收件人：${r.number ?: "待你填写"}，文案 ${r.text.length} 字，绝不自动发送）：${r.text.take(50)}"
        }.getOrNull()
        DeviceOpenAppTool.TOOL_NAME -> runCatching {
            val r = parseOpenApp(argumentsJson)
            "打开应用：${r.app}" + if (r.path != null) "（页面：${r.path}）" else ""
        }.getOrNull()

        DeviceSetReminderTool.TOOL_NAME -> runCatching {
            val r = parseReminder(argumentsJson)
            val day = when (r.dayOffset) {
                0 -> "今天"
                1 -> "明天"
                null -> "今天（若已过点自动顺延明天）"
                else -> "${r.dayOffset} 天后"
            }
            "${if (r.method == "alarm") "系统闹钟" else "日历日程"}：$day ${"%02d:%02d".format(r.hour, r.minute)} · ${r.message}"
        }.getOrNull()

        DeviceSaveNoteTool.TOOL_NAME -> runCatching {
            val r = parseSaveNote(argumentsJson)
            "存入备忘录：${r.title}（正文 ${r.content.length} 字，自动复制正文并留存本地）" +
                if (r.targetApp != null) " → 指定 ${r.targetApp}" else " → 选择备忘录应用"
        }.getOrNull()

        DeviceComposeMessageTool.TOOL_NAME -> runCatching {
            val r = parseComposeMessage(argumentsJson)
            val who = if (r.recipient != null) "给 ${r.recipient}" else ""
            "消息辅助 → ${r.app} $who（不自动代发，文案带入或复制后由你确认发送）：${r.text.take(60)}"
        }.getOrNull()

        "device_open_url" -> runCatching {
            val url = ToolArguments.parseObject(argumentsJson).string("url").orEmpty()
            "打开链接：$url"
        }.getOrNull()

        "device_share_text" -> runCatching {
            val text = ToolArguments.parseObject(argumentsJson).string("text").orEmpty()
            "打开系统分享面板，文本 ${text.length} 字：${text.take(60)}"
        }.getOrNull()

        else -> null
    }
}

object SampleTexts {
    val NOTE_TEMPLATES: List<Triple<String, String, String>> = listOf(
        Triple(
            "就医备忘模板",
            "复诊备忘",
            """复诊备忘
一、时间：____ 月 ____ 日（周__）__ : __，提前 15 分钟到院签到。
二、医院 / 院区 / 科室：
三、接诊医生：
四、必带物品：身份证、医保卡/电子医保码、既往病历与检查报告、正在吃的药清单。
五、本次想问医生的 3 个问题：
  1. 
  2. 
  3. 
六、注意事项与医嘱记录：""",
        ),
        Triple(
            "购物清单模板",
            "购物清单",
            """购物清单
□ 必需品 1：
□ 必需品 2：
□ 日用品：
预算上限：¥
备注：货比三家，超过预算先确认。""",
        ),
        Triple(
            "事项提醒模板",
            "今日重点事项",
            """今日重点事项
1. 
2. 
3. 

截止时间：今天 __ : __
需要准备的东西：""",
        ),
    )

    const val TENG_WANG_GE_XU_TITLE = "滕王阁序"

    const val TENG_WANG_GE_XU: String = """豫章故郡，洪都新府。星分翼轸，地接衡庐。襟三江而带五湖，控蛮荆而引瓯越。物华天宝，龙光射牛斗之墟；人杰地灵，徐孺下陈蕃之榻。雄州雾列，俊采星驰。台隍枕夷夏之交，宾主尽东南之美。都督阎公之雅望，棨戟遥临；宇文新州之懿范，襜帷暂驻。十旬休假，胜友如云；千里逢迎，高朋满座。腾蛟起凤，孟学士之词宗；紫电青霜，王将军之武库。家君作宰，路出名区；童子何知，躬逢胜饯。

时维九月，序属三秋。潦水尽而寒潭清，烟光凝而暮山紫。俨骖騑于上路，访风景于崇阿；临帝子之长洲，得天人之旧馆。层峦耸翠，上出重霄；飞阁流丹，下临无地。鹤汀凫渚，穷岛屿之萦回；桂殿兰宫，即冈峦之体势。

披绣闼，俯雕甍，山原旷其盈视，川泽纡其骇瞩。闾阎扑地，钟鸣鼎食之家；舸舰弥津，青雀黄龙之舳。云销雨霁，彩彻区明。落霞与孤鹜齐飞，秋水共长天一色。渔舟唱晚，响穷彭蠡之滨；雁阵惊寒，声断衡阳之浦。

遥襟甫畅，逸兴遄飞。爽籁发而清风生，纤歌凝而白云遏。睢园绿竹，气凌彭泽之樽；邺水朱华，光照临川之笔。四美具，二难并。穷睇眄于中天，极娱游于暇日。天高地迥，觉宇宙之无穷；兴尽悲来，识盈虚之有数。望长安于日下，目吴会于云间。地势极而南溟深，天柱高而北辰远。关山难越，谁悲失路之人？萍水相逢，尽是他乡之客。怀帝阍而不见，奉宣室以何年？

嗟乎！时运不齐，命途多舛。冯唐易老，李广难封。屈贾谊于长沙，非无圣主；窜梁鸿于海曲，岂乏明时？所赖君子见机，达人知命。老当益壮，宁移白首之心？穷且益坚，不坠青云之志。酌贪泉而觉爽，处涸辙以犹欢。北海虽赊，扶摇可接；东隅已逝，桑榆非晚。孟尝高洁，空余报国之情；阮籍猖狂，岂效穷途之哭！

勃，三尺微命，一介书生。无路请缨，等终军之弱冠；有怀投笔，慕宗悫之长风。舍簪笏于百龄，奉晨昏于万里。非谢家之宝树，接孟氏之芳邻。他日趋庭，叨陪鲤对；今兹捧袂，喜托龙门。杨意不逢，抚凌云而自惜；钟期既遇，奏流水以何惭？

呜呼！胜地不常，盛筵难再；兰亭已矣，梓泽丘墟。临别赠言，幸承恩于伟饯；登高作赋，是所望于群公。敢竭鄙怀，恭疏短引；一言均赋，四韵俱成。请洒潘江，各倾陆海云尔！

滕王高阁临江渚，佩玉鸣鸾罢歌舞。画栋朝飞南浦云，珠帘暮卷西山雨。
闲云潭影日悠悠，物换星移几度秋。阁中帝子今何在？槛外长江空自流。"""
}
