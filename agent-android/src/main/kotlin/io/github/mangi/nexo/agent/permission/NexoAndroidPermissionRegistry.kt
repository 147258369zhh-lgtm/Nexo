package io.github.mangi.nexo.agent.permission

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings

/**
 * Single source of truth for Android capability authorization.
 *
 * A manifest declaration is only a prerequisite.  Every native/package tool
 * still checks the live state before it is exposed or executed.
 */
data class IndividualRuntimePermissionSpec(
    val permission: String,
    val title: String,
    val summary: String,
)

interface AndroidPermissionChecks {
    val individualRuntimeSpecs: List<IndividualRuntimePermissionSpec>
    val runtimePermissions: List<String>
    fun isGranted(context: Context, permission: String): Boolean
    fun isWriteSettingsGranted(context: Context): Boolean
    fun isExactAlarmGranted(context: Context): Boolean
    fun isAllFilesGranted(): Boolean
    fun isNotificationPolicyGranted(context: Context): Boolean
}

object NexoAndroidPermissionRegistry : AndroidPermissionChecks {
    const val RUNTIME_EXTENDED_ID = "runtime_extended"
    const val INDIVIDUAL_PERMISSION_PREFIX = "perm:"

    override val individualRuntimeSpecs: List<IndividualRuntimePermissionSpec> = buildList {
        add(IndividualRuntimePermissionSpec(Manifest.permission.CAMERA, "相机拍摄", "允许拍照、扫码与视觉画面采集工具调用摄像头"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.RECORD_AUDIO, "麦克风录音", "允许语音输入、语音速记与音频录制工具采集声音"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.ACCESS_FINE_LOCATION, "精确位置 (GPS)", "允许获取高精度经纬度与电子围栏触发位置"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.ACCESS_COARSE_LOCATION, "大致位置 (基站/Wi‑Fi)", "允许通过基站与无线网络获取城市或区域级位置"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.READ_CALENDAR, "读取日历日程", "允许查询系统日历中的日程安排与会议事件"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.WRITE_CALENDAR, "新建与修改日历", "允许在系统日历中创建、编辑或删除日程与提醒"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.POST_NOTIFICATIONS, "发送系统通知", "允许后台任务执行进度、定时提醒与消息推送显示在通知栏"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.READ_CONTACTS, "读取通讯录联系人", "允许查询联系人姓名、号码与邮箱信息"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.WRITE_CONTACTS, "新建与修改联系人", "允许向系统通讯录添加或更新联系人条目"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.READ_PHONE_STATE, "读取电话与设备状态", "允许读取通话状态、运营商与蜂窝网络状态"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.READ_PHONE_NUMBERS, "读取本机电话号码", "允许读取当前 SIM 卡关联的本机号码信息"))
            add(IndividualRuntimePermissionSpec(Manifest.permission.ANSWER_PHONE_CALLS, "接听来电", "允许自动化或助手工具代为接听拨入的电话"))
        }
        add(IndividualRuntimePermissionSpec(Manifest.permission.CALL_PHONE, "直接拨打电话", "允许电话工具在获得指令后直接发起呼叫"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.READ_CALL_LOG, "读取通话记录", "允许查询最近来电、去电与未接电话记录"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.WRITE_CALL_LOG, "修改通话记录", "允许维护或清理系统通话记录条目"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.READ_SMS, "读取短信内容", "允许查询收件箱中的短信与验证码信息"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.SEND_SMS, "发送短信", "允许短信工具按用户指令向指定号码发送短信"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.RECEIVE_SMS, "接收短信触发", "允许感知新收到的短信以触发自动化任务"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.RECEIVE_MMS, "接收彩信触发", "允许感知新收到的彩信消息"))
        add(IndividualRuntimePermissionSpec(Manifest.permission.RECEIVE_WAP_PUSH, "接收服务推送 (WAP Push)", "允许接收运营商或系统级 WAP Push 推送消息"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.READ_MEDIA_IMAGES, "读取相册图片", "允许访问设备存储中的照片与图片媒体库"))
            add(IndividualRuntimePermissionSpec(Manifest.permission.READ_MEDIA_VIDEO, "读取视频文件", "允许访问设备存储中的视频媒体文件"))
            add(IndividualRuntimePermissionSpec(Manifest.permission.READ_MEDIA_AUDIO, "读取音频与音乐", "允许访问设备存储中的音乐与录音音频文件"))
        }
        if (Build.VERSION.SDK_INT >= 34) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, "读取已选部分照片与视频", "Android 14+ 按需授权的单张或部分媒体文件访问权限"))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.ACTIVITY_RECOGNITION, "运动与健身活动识别", "允许识别步行、跑步、骑行或乘车等运动状态"))
        }
        add(IndividualRuntimePermissionSpec(Manifest.permission.BODY_SENSORS, "身体传感器", "允许读取心率、步频等穿戴或机身生物传感器数据"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.BLUETOOTH_SCAN, "蓝牙扫描附近设备", "允许搜索并发现周边的蓝牙配件与智能设备"))
            add(IndividualRuntimePermissionSpec(Manifest.permission.BLUETOOTH_CONNECT, "蓝牙连接与配对", "允许与已配对的蓝牙耳机、手表或外设建立通信"))
            add(IndividualRuntimePermissionSpec(Manifest.permission.BLUETOOTH_ADVERTISE, "蓝牙广播可发现", "允许本机对外发送蓝牙信标或被周边设备发现"))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(IndividualRuntimePermissionSpec(Manifest.permission.NEARBY_WIFI_DEVICES, "附近 Wi‑Fi 设备扫描", "允许扫描并连接周边的局域网与 Wi‑Fi Direct 设备"))
        }
    }.distinctBy { it.permission }

    /** Permissions which can be requested through ActivityResultContracts.RequestMultiplePermissions. */
    override val runtimePermissions: List<String> = individualRuntimeSpecs.map { it.permission }

    /** Permissions that require a settings page, role, service binding, or AppOps instead of a dialog. */
    val specialAccessIds: List<String> = listOf(
        "overlay", "usage_stats", "notification_listener", "accessibility", "notification_policy",
        "write_settings", "exact_alarm", "all_files", "battery_optimization_exemption",
    )

    fun missingRuntimePermissions(context: Context): List<String> = runtimePermissions.filterNot { permission -> isGranted(context, permission) }

    fun grantedCount(context: Context): Int = runtimePermissions.count { isGranted(context, it) }

    override fun isGranted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun isWriteSettingsGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context)

    override fun isExactAlarmGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    override fun isAllFilesGranted(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    fun isOverlayGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    override fun isNotificationPolicyGranted(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true

}
