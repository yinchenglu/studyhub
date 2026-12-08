package __PACKAGE__

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.location.Criteria
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.util.DisplayMetrics
import android.util.Size
import android.view.Surface
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.io.File
import java.io.FileOutputStream
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/**
 * 学聚的自定义 MainActivity。四个原生能力都在这个文件里，一次注入到位。
 *
 *   1. `studyhub/display` → `physicalDpi` —— 把**面板真实物理 DPI** 交给 Dart 侧（直尺工具用）。
 *
 *      为什么要这个：
 *        直尺工具要按真实尺寸显示刻度，需要知道「1 个逻辑像素等于多少英寸」。
 *        Flutter 的 `devicePixelRatio` 只给了「逻辑像素 → 物理像素」这一半关系，
 *        另一半「物理像素 → 英寸」必须问系统要 —— 也就是 `DisplayMetrics.xdpi`。
 *        Flutter 框架没有暴露它，所以自己架一个 MethodChannel。
 *
 *      为什么不直接用 `densityDpi`：
 *        那是厂商从 240 / 320 / 420 / 480 这些档位里挑的**标称值**。
 *        真实 6.7 吋 1080x2400 的面板物理密度约 393，厂商很可能填 420，
 *        照它画出来的尺子整套偏小 6.9%，量 30 cm 差 2 cm。
 *        `xdpi / ydpi` 才是驱动上报的真实值。
 *
 *      出错一律返回 null：
 *        Dart 侧会回退到「1 英寸 = 160 逻辑像素」的默认近似。
 *        尺子略微不准可以接受，工具页崩掉不行。
 *
 *   2. `studyhub/display` → `lockOrientation` —— 把屏幕方向钉死在**当前**朝向（播放器 / 图片预览用）。
 *
 *      为什么必须在原生做：
 *        Flutter 只有 `SystemChrome.setPreferredOrientations`，它接受的是一个
 *        「允许方向的集合」，表达不了「就停在这一刻这个方向」。
 *        Dart 侧也拿不到「现在到底是左横屏还是右横屏」（`MediaQuery.orientation`
 *        只分竖 / 横）。靠加速度计自己算左右，符号约定一搞反就是画面倒转 180°。
 *        `SCREEN_ORIENTATION_LOCKED` 的官方定义就是
 *        「Screen is locked to its current rotation, whatever that is.」
 *        —— 交给系统去记，我们不需要知道，也就不会算错。API 18+。
 *
 *   3. `studyhub/display` → `followOrientation` —— 打开「跟着手机转」（v1.5.0 新增，修一个真 bug）。
 *
 *      ⚠️ 这个也必须走原生，原因和 2 是同一类问题：
 *        Flutter 的 `setPreferredOrientations([portraitUp, landscapeLeft,
 *        landscapeRight])` 在 Android 侧映射到 `SCREEN_ORIENTATION_USER`，
 *        而 `USER` 的官方定义是「用户当前的首选方向」——
 *        也就是说**用户在系统里关掉「自动旋转」之后，这个方法就不转了**。
 *        手机上绝大多数人是常年关着自动旋转的，于是视频「跟着手机横竖屏切换」
 *        看起来就跟没做一样。
 *        `SCREEN_ORIENTATION_SENSOR` 的官方说明是
 *        「即使用户锁定基于传感器的旋转，系统仍可使用传感器」，
 *        正好是我们要的语义。而且 `SENSOR` 本身就不含反向竖屏
 *        （和 Flutter 那套「竖屏 + 左右横屏」的意图一致），不用额外排除。
 *
 *      解锁不需要加方法：
 *        Dart 侧再调一次 `SystemChrome.setPreferredOrientations(...)`，
 *        会把 requestedOrientation 覆盖成 `SCREEN_ORIENTATION_USER`。
 *
 *   4. `studyhub/location`（v1.5.0 新增，指南针用）—— 走 EventChannel 持续推位置。
 *
 *      为什么不用第三方定位包：
 *        这个项目对依赖极其敏感（历史上被 win32 / mime / xml 三条链锁死过好几轮）。
 *        指南针只要「经纬度 + 海拔 + 精度」，`LocationManager` 十几行就够了，
 *        没必要为此再引一个包和它背后的权限框架。
 *
 *      为什么用 EventChannel 而不是 MethodChannel 轮询：
 *        定位是**持续变化**的东西，回调推送比分频道，Dart 侧 `StreamBuilder` 直接消费。
 *        `onListen` 里开定位、`onCancel` 里关定位 —— 页面销毁自动停，
 *        不会像轮询那样忘了关就一直啃电。
 *
 *      一次同时挂 GPS 与网络定位：
 *        GPS 精度高但要等、室内常拿不到；网络定位快但粗。
 *        两个都挂上，谁先来算谁的，室外几秒内就能收敛到 5 米级。
 *        先把手里的 `getLastKnownLocation` 推一次，界面不用空着等。
 *
 *   5. `studyhub/recorder`（v1.5.0 新增，后台录音用）—— 前台服务 + MediaRecorder。
 *
 *      ⚠️ 为什么要前台服务，不能直接在页面里录：
 *        Android 9（API 28）起，**后台应用拿不到麦克风**。
 *        没有前台服务的话，一息屏 / 一切到后台，录音会被系统掐掉 ——
 *        而「后台录音」正是这个工具存在的理由。
 *        带 `foregroundServiceType="microphone"` 的前台服务 + 常驻通知，
 *        才是唯一合规且真的能一直录的做法（Android 14 强制要求声明类型）。
 *
 *      为什么服务写成 MainActivity 的**嵌套类**：
 *        云端构建只注入这一个 .kt 文件（工作流里 `cat android_custom/MainActivity.kt
 *        > 骨架的 MainActivity.kt`）。写成嵌套类就不用改工作流去拷第二个文件。
 *        嵌套类在 Kotlin 里是 static 的，框架用反射能实例化，
 *        清单里写成 `.MainActivity$RecorderService` 即可。
 *
 *      录像走 Dart 侧的 camera 插件（前台录），不在这里做：
 *        后台录视频要 Camera2 + Surface 手写一遍，代码量大且没法在本地验证；
 *        而系统本身也限制后台访问摄像头。这里只把「后台」这件最难的事做扎实。
 */
class MainActivity : FlutterActivity() {

    private var locationSink: EventChannel.EventSink? = null
    private var locationManager: LocationManager? = null

    /**
     * 正开着系统文件选择器时，那个等着结果的回调。
     * 同一时刻只允许一个 —— 用户手快连点两下时，后一个会被直接拒掉，
     * 否则两个 result 会互相覆盖，Dart 侧永远等不到回调。
     */
    private var pendingPick: MethodChannel.Result? = null

    // ---- 屏幕坐标悬浮十字（v2.4.1）----
    private var crosshairLineView: CrosshairLineView? = null
    private var crosshairHandleView: CrosshairHandleView? = null
    private var crosshairWm: WindowManager? = null
    private var crosshairSink: EventChannel.EventSink? = null
    private var crossX = 0
    private var crossY = 0

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            emitLocation(location)
        }

        @Deprecated("Java 接口要求实现；Android 已经不再回调它了")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {}
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        // ---- 本地偏好存储（v2.0.0+49 新增，替代 shared_preferences 插件）----
        //
        // 背景：插件的 Dart 侧与 Android 侧 Pigeon 绑定必须严格同版本。
        // 本仓库 pubspec.lock 没入库，CI 每次 flutter pub get 都重新解析，
        // 一旦解析出「Dart 新 / 原生旧」的组合，运行期就抛
        //   NoSuchMethodError: no non-static method
        //   SharedPreferencesApiRegistrar.getAll(String, List, Continuation)
        // 启动直接白屏（v69 那次的真正原因）。
        //
        // 这里直接用系统 SharedPreferences，键名沿用插件的 "flutter." 前缀，
        // 所以老用户存的数据原样还在，不需要迁移、也不会丢。
        // 通道名刻意用 studyhub/prefs，和插件的插件注册完全无关。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, PREFS_CHANNEL)
            .setMethodCallHandler { call, result ->
                try {
                    when (call.method) {
                        "getAll" -> result.success(prefsGetAll())
                        "set" -> {
                            val k = call.argument<String>("key")
                            if (k == null) {
                                result.error("bad_args", "key 不能为空", null)
                            } else {
                                result.success(prefsSet(k, call.argument<Any>("value")))
                            }
                        }
                        "remove" -> result.success(prefsRemove(call.argument<String>("key") ?: ""))
                        "clear" -> result.success(prefsClear())
                        else -> result.notImplemented()
                    }
                } catch (t: Throwable) {
                    result.error("prefs_failed", t.message ?: t.toString(), null)
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "physicalDpi" -> result.success(readPhysicalDpi())
                    "lockOrientation" -> result.success(lockCurrentOrientation())
                    "followOrientation" -> result.success(followOrientation())
                    "landscapeOrientation" -> result.success(landscapeOrientation())
                    else -> result.notImplemented()
                }
            }

        // ---- 屏幕坐标悬浮十字（v2.4.1）----
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CROSSHAIR_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "hasPermission" -> result.success(Settings.canDrawOverlays(this))
                    "requestPermission" -> {
                        if (!Settings.canDrawOverlays(this)) {
                            try {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:$packageName")
                                )
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivity(intent)
                            } catch (_: Throwable) {
                            }
                        }
                        result.success(null)
                    }
                    "start" -> result.success(startCrosshair())
                    "stop" -> {
                        stopCrosshair()
                        result.success(null)
                    }
                    "recenter" -> {
                        val dm = resources.displayMetrics
                        crossX = dm.widthPixels / 2
                        crossY = dm.heightPixels / 2
                        crosshairLineView?.update(crossX, crossY)
                        crosshairHandleView?.let { h ->
                            val hs = h.width
                            val lp = h.layoutParams as WindowManager.LayoutParams
                            lp.x = crossX - hs / 2
                            lp.y = crossY - hs / 2
                            try {
                                (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                                    .updateViewLayout(h, lp)
                            } catch (_: Throwable) {
                            }
                        }
                        crosshairSink?.success(mapOf("x" to crossX, "y" to crossY))
                        result.success(null)
                    }
                    "getPosition" -> result.success(
                        mapOf("x" to crossX, "y" to crossY)
                    )
                    else -> result.notImplemented()
                }
            }
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, CROSSHAIR_EVENTS)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    crosshairSink = events
                }

                override fun onCancel(arguments: Any?) {
                    crosshairSink = null
                }
            })

        // ---- 定位（指南针用）：持续推送 ----
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, LOCATION_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    if (events != null) startLocation(events)
                }

                override fun onCancel(arguments: Any?) {
                    stopLocation()
                }
            })

        // ---- 虚拟定位（v1.9.0+28 新增）----
        //
        // 原理：Android 允许「被选为模拟位置信息应用」的 App
        // 通过 LocationManager.addTestProvider / setTestProviderLocation
        // 往系统注入坐标（其他 App 读到的就是这里给的假坐标）。
        //
        // 前提：用户得先在「开发者选项 → 选择模拟位置信息应用」里选中本 App，
        // 否则 addTestProvider 会抛 SecurityException —— 这时我们把这句提示回给 Dart。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, MOCKLOC_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "status" -> result.success(mockStatus())
                    "requestPermission" -> {
                        requestLocationPermission()
                        result.success(hasLocationPermission())
                    }
                    "start" -> {
                        val lat = (call.argument<Any>("lat") as? Number)?.toDouble()
                        val lng = (call.argument<Any>("lng") as? Number)?.toDouble()
                        val acc = (call.argument<Any>("acc") as? Number)?.toFloat() ?: 5f
                        if (lat == null || lng == null) {
                            result.error("bad_args", "缺少经纬度", null)
                        } else {
                            val err = startMock(lat, lng, acc)
                            if (err == null) result.success(true)
                            else result.error("mock_failed", err, null)
                        }
                    }
                    "stop" -> {
                        stopMock()
                        result.success(true)
                    }
                    "realLocation" -> result.success(lastKnown())
                    "openDevOptions" -> {
                        openDevOptions()
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }

        // ---- 后台录音：开 / 停 / 查状态 ----
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, RECORDER_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "start" -> {
                        val path = call.argument<String>("path")
                        // 用 Any 接再自己转 Number：Dart 传过来的整数在标准编解码器里
                        // 小的是 Int、大的会变 Long，写死 argument<Int> 会在
                        // 「不限时长」传 0 以外的大数时拿到 null。
                        val maxMs = (call.argument<Any>("maxDurationMs") as? Number)?.toLong() ?: 0L
                        if (path.isNullOrBlank()) {
                            result.error("bad_args", "缺少录音文件路径", null)
                        } else {
                            try {
                                RecorderService.start(applicationContext, path, maxMs)
                                result.success(true)
                            } catch (t: Throwable) {
                                result.error("start_failed", t.message ?: "启动录音失败", null)
                            }
                        }
                    }
                    "stop" -> {
                        try {
                            RecorderService.stop(applicationContext)
                            result.success(true)
                        } catch (t: Throwable) {
                            result.error("stop_failed", t.message ?: "停止录音失败", null)
                        }
                    }
                    "status" -> {
                        val out = HashMap<String, Any?>()
                        out["running"] = RecorderService.running
                        out["elapsedMs"] = RecorderService.elapsedMs()
                        out["error"] = RecorderService.lastError
                        result.success(out)
                    }
                    else -> result.notImplemented()
                }
            }

        // ---- 后台录像：开 / 停 / 查状态（v1.6.0 新增）----
        //
        // 和上面那条录音通道长得一样，但走的是完全不同的实现：
        // 录音只是「麦克风 + 前台服务」，录像还要把相机交给服务持有，
        // 所以必须声明 foregroundServiceType="camera"（见 AndroidManifest.xml）。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, VIDEOREC_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "start" -> {
                        val path = call.argument<String>("path")
                        val lens = call.argument<String>("lens") ?: "back"
                        val audio = call.argument<Boolean>("audio") ?: true
                        val maxMs =
                            (call.argument<Any>("maxDurationMs") as? Number)?.toLong() ?: 0L
                        if (path.isNullOrBlank()) {
                            result.error("bad_args", "缺少录像文件路径", null)
                        } else {
                            try {
                                VideoRecorderService.start(
                                    applicationContext, path, lens, audio, maxMs
                                )
                                result.success(true)
                            } catch (t: Throwable) {
                                result.error("start_failed", t.message ?: "启动录像失败", null)
                            }
                        }
                    }
                    "stop" -> {
                        try {
                            VideoRecorderService.stop(applicationContext)
                            result.success(true)
                        } catch (t: Throwable) {
                            result.error("stop_failed", t.message ?: "停止录像失败", null)
                        }
                    }
                    "status" -> {
                        val out = HashMap<String, Any?>()
                        out["running"] = VideoRecorderService.running
                        out["elapsedMs"] = VideoRecorderService.elapsedMs()
                        out["error"] = VideoRecorderService.lastError
                        result.success(out)
                    }
                    else -> result.notImplemented()
                }
            }

        // ---- 系统媒体音量（v1.6.0 新增，播放器用）----
        //
        // 为什么要这么一个通道：media_kit 的 setVolume 是**乘在系统音量之上**的系数，
        // 手机媒体音量只有 30% 时播放器系数调到 100% 也还是 30% 的响度 ——
        // 用户得先去按手机侧面的音量键。用户第 1 条要求「不按音量键也能把音量开到最大」，
        // 所以这里直接改 AudioManager 的 STREAM_MUSIC。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, AUDIO_CHANNEL)
            .setMethodCallHandler { call, result ->
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am == null) {
                    result.success(null)
                    return@setMethodCallHandler
                }
                when (call.method) {
                    "getMusicVolume" -> {
                        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        // 归一化成 0~100 百分比；max 异常时返回 null，让 Dart 侧退回老逻辑
                        result.success(if (max <= 0) null else cur * 100.0 / max)
                    }
                    "setMusicVolume" -> {
                        val pct = call.argument<Int>("percent") ?: 0
                        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        if (max <= 0) {
                            result.success(false)
                        } else {
                            val target = Math.round(pct.coerceIn(0, 100) * max / 100.0).toInt()
                            try {
                                // flags = 0：不弹系统音量条，免得挡画面
                                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                                result.success(true)
                            } catch (t: Throwable) {
                                result.error("set_failed", t.message ?: "设置音量失败", null)
                            }
                        }
                    }
                    else -> result.notImplemented()
                }
            }

        // ---- 视频缩略图（v1.9.0+30 新增）----
        //
        // 需求：视频列表 / 平铺里每个视频都要有自己的封面画面，
        //       而不是清一色的「▶ 占位图标」。
        //
        // 为什么放在原生做：
        //   1) Dart 侧没有纯 Dart 的 mp4 解码器；引一个新插件又要赌它跟
        //      Flutter 3.47.6 / compileSdk 35 的兼容性 —— 这个项目历次翻车
        //      全在依赖上，能不加就不加。
        //   2) Android 自带 `MediaMetadataRetriever`，支持**直接给 http(s)
        //      地址 + 请求头**，正好能吃 WebDAV 的 Basic Auth 鉴权，
        //      不用先把整个视频下载到本地再抽帧。
        //   3) 必须在**子线程**跑：主线程发网络请求直接抛
        //      NetworkOnMainThreadException，而且抽帧是同步阻塞的，
        //      放主线程会把列表卡死。
        //
        // 失败**不是错误**：返回 null，Dart 侧继续显示占位图标。
        // 抽帧踩坑的概率太高（老容器 mkv/rmvb、服务器不支持 Range、
        // 网络抖动、编码不支持），任何一个都不该让整个视频列表崩掉。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, THUMB_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "videoThumb" -> {
                        val url = call.argument<String>("url")
                        if (url.isNullOrEmpty()) {
                            result.error("bad_args", "缺少视频地址", null)
                            return@setMethodCallHandler
                        }
                        // StandardMessageCodec 解出来的 Map 泛型是擦除的，
                        // 这里显式转成 Map<String, String> 再交给系统 API，
                        // 免得 MediaMetadataRetriever 在 native 层拿到非字符串崩。
                        val rawHeaders = call.argument<Map<*, *>>("headers")
                        val headers = HashMap<String, String>()
                        rawHeaders?.forEach { (k, v) ->
                            if (k != null && v != null) headers["$k"] = "$v"
                        }
                        val timeMs = call.argument<Number>("timeMs")?.toLong() ?: 0L
                        val maxWidth = call.argument<Number>("maxWidth")?.toInt() ?: 320

                        val main = Handler(Looper.getMainLooper())
                        Thread {
                            val bytes = try {
                                extractVideoFrame(url, headers, timeMs, maxWidth)
                            } catch (_: Throwable) {
                                null
                            }
                            // result 必须回在主线程，否则 Flutter 侧回调顺序会乱
                            main.post { result.success(bytes) }
                        }.start()
                    }
                    else -> result.notImplemented()
                }
            }

        // ---- 选「任意文件」上传（v1.9.0+31 新增）----
        //
        // 背景：原来的「上传」走 image_picker，**只能选图片和视频** ——
        // 想传个 PDF、压缩包、安装包上去完全没办法。
        // file_picker 这个包进不了本项目的依赖树（pubspec 里写了原因），
        // 于是直接用 Android 系统自带的文件选择器（SAF）：
        //
        //   * ACTION_OPEN_DOCUMENT 能选任意类型，还能一次多选；
        //   * SAF 不需要任何存储权限 —— 用户点了哪个文件就只授权哪个文件的
        //     读权限，比申请「所有文件访问」干净得多；
        //   * 代价：SAF 交出来的是 content:// URI，Dart 侧 dart:io 读不了。
        //     所以这里先把内容复制到 App 私有缓存（cacheDir/uploads/…），
        //     把真实文件路径交给 Dart，Dart 上传完自己删掉缓存副本。
        //
        // 返回：List<Map>（name / path / size）；用户取消返回 null。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, FILES_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "pickFiles" -> pickAnyFiles(result)
                    // v2.0.0+35：精准跳转本 App 的「所有文件访问」系统设置页。
                    // permission_handler 的 manageExternalStorage.request() 在很多
                    // ROM 上只返回 denied 并不跳转，用户根本没机会授权 →
                    // 「设置 → 下载目录」永远探针失败。这里直接发 Intent：
                    // Android 11+ 用 ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                    // （带 package uri，直达本 App 的开关）；
                    // 更低版本没有这个页面，退到应用详情页让用户自己找权限。
                    "openAllFilesAccess" -> {
                        try {
                            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                            } else {
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:$packageName")
                                )
                            }
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                            result.success(true)
                        } catch (t: Throwable) {
                            // 个别定制 ROM 不认这个 action，退到应用详情
                            try {
                                startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:$packageName")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                                result.success(true)
                            } catch (t2: Throwable) {
                                result.success(false)
                            }
                        }
                    }
                    else -> result.notImplemented()
                }
            }

        // ============================================================ 通话记录
        // v2.0.0+37：批量写入通话记录（「通话记录生成」工具）。
        //
        // 为什么放原生：CallLog 是系统 ContentProvider，Dart 没有对等能力。
        // 权限：WRITE_CALL_LOG（危险权限，普通应用可申请）；
        //       读通讯录走 READ_CONTACTS。
        // 注意：Android 并不校验号码是否真实存在，只按字段写库；
        //       部分 ROM 上 phone_account_id / simid 会被忽略，卡号标记可能不生效
        //       （不影响记录写入，只影响「卡1/卡2」那个小标签）。
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CALLLOG_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "status" -> result.success(callLogStatus())
                    "requestPermissions" -> {
                        requestCallLogPermissions()
                        result.success(callLogStatus())
                    }
                    "contacts" -> readContacts(result)
                    "sims" -> result.success(simInfos())
                    "insert" -> {
                        val raw = call.argument<List<Any?>>("items") ?: emptyList()
                        val items = ArrayList<Map<String, Any?>>()
                        for (x in raw) {
                            @Suppress("UNCHECKED_CAST")
                            if (x is Map<*, *>) items.add(x as Map<String, Any?>)
                        }
                        insertCallLogs(items, result)
                    }
                    else -> result.notImplemented()
                }
            }

        // ============================================================ 水印相机辅助
        // v2.0.0+37：给「水印相机」工具提供三件事
        //   1) saveImage：把 Dart 用 RepaintBoundary 合成好的 JPEG 存进相册
        //      （Android 10+ 走 MediaStore + RELATIVE_PATH，不需要存储权限）
        //   2) location：取一次当前定位（含海拔/精度），室内拿不到时给失败文案
        //   3) geocode：经纬度 → 中文地址（Geocoder，需要网络；失败返回空串）
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CAMERA_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "saveImage" -> {
                        val bytes = call.argument<ByteArray>("bytes")
                        val name = call.argument<String>("name") ?: "watermark.jpg"
                        val mime = call.argument<String>("mime") ?: "image/jpeg"
                        if (bytes == null || bytes.isEmpty()) {
                            result.error("bad_args", "缺少图片数据", null)
                        } else {
                            saveImageToGallery(bytes, name, mime, result)
                        }
                    }
                    "location" -> currentLocationOnce(result)
                    "geocode" -> {
                        val lat = (call.argument<Any>("lat") as? Number)?.toDouble()
                        val lng = (call.argument<Any>("lng") as? Number)?.toDouble()
                        if (lat == null || lng == null) {
                            result.success("")
                        } else {
                            reverseGeocode(lat, lng, result)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
    }

    override fun onDestroy() {
        stopLocation()
        // 选择器还开着就被销毁了，把回调清掉，别拿着一个死掉的 result
        pendingPick = null
        super.onDestroy()
    }

    // ---------------------------------------------------------- 通话记录生成

    private fun hasCallLogWrite(): Boolean =
        checkSelfPermission(android.Manifest.permission.WRITE_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasReadContacts(): Boolean =
        checkSelfPermission(android.Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private fun callLogStatus(): Map<String, Any?> = mapOf(
        "writeCallLog" to hasCallLogWrite(),
        "readContacts" to hasReadContacts(),
        "sims" to simInfos()
    )

    private fun requestCallLogPermissions() {
        val need = ArrayList<String>()
        if (!hasCallLogWrite()) need.add(android.Manifest.permission.WRITE_CALL_LOG)
        if (!hasReadContacts()) need.add(android.Manifest.permission.READ_CONTACTS)
        if (need.isEmpty()) return
        requestPermissions(need.toTypedArray(), CALLLOG_PERM_CODE)
    }

    /// 双卡信息。activeSubscriptionInfoList 在部分 ROM / 未授权时直接抛
    /// SecurityException，所以整段 try 住，拿不到就返回空（Dart 侧只有「默认卡」）。
    @SuppressLint("MissingPermission")
    private fun simInfos(): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        try {
            val sm = getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                as? SubscriptionManager ?: return out
            val list = sm.activeSubscriptionInfoList ?: return out
            for (si in list) {
                out.add(
                    mapOf(
                        "id" to si.subscriptionId,
                        "label" to (si.displayName?.toString() ?: "卡${out.size + 1}"),
                        "slot" to (si.simSlotIndex + 1)
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /// 读通讯录（姓名 + 号码）。最多 3000 条，够批量选号用；
    /// 号码里除数字和 + 以外的字符（空格、横线、括号）全部剥掉，
    /// 否则写进 CallLog 会显示成「138-1234-5678」这种。
    private fun readContacts(result: MethodChannel.Result) {
        if (!hasReadContacts()) {
            result.error("no_perm", "还没给通讯录权限", null)
            return
        }
        Thread {
            val out = ArrayList<Map<String, Any?>>()
            try {
                val proj = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    proj,
                    null,
                    null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                )?.use { c ->
                    while (c.moveToNext() && out.size < 3000) {
                        val n = c.getString(0) ?: ""
                        val p = c.getString(1) ?: ""
                        if (p.isBlank()) continue
                        out.add(mapOf("name" to n, "number" to p.replace(Regex("[^0-9+]"), "")))
                    }
                }
            } catch (_: Throwable) {
            }
            Handler(Looper.getMainLooper()).post { result.success(out) }
        }.start()
    }

    /// 批量写通话记录。
    ///
    /// items 每项：number / type（1 呼入, 2 呼出, 3 未接）/ date(ms) /
    ///            duration(秒) / name / simId（-1 = 不标卡）
    ///
    /// 起子线程：ContentResolver 批量 insert 是 IO，几十条在主线程会明显卡顿。
    @SuppressLint("MissingPermission")
    private fun insertCallLogs(items: List<Map<String, Any?>>, result: MethodChannel.Result) {
        if (!hasCallLogWrite()) {
            result.error("no_perm", "还没给「写入通话记录」权限", null)
            return
        }
        Thread {
            var ok = 0
            var fail = 0
            val errs = ArrayList<String>()
            val cr = contentResolver
            for (a in items) {
                try {
                    val number = a["number"]?.toString()?.trim() ?: ""
                    if (number.isEmpty()) {
                        fail++
                        continue
                    }
                    val type = (a["type"] as? Number)?.toInt() ?: CallLog.Calls.OUTGOING_TYPE
                    val date = (a["date"] as? Number)?.toLong() ?: System.currentTimeMillis()
                    val duration = (a["duration"] as? Number)?.toLong() ?: 0L
                    val name = a["name"]?.toString()
                    val simId = (a["simId"] as? Number)?.toInt() ?: -1

                    val values = ContentValues()
                    values.put(CallLog.Calls.NUMBER, number)
                    values.put(CallLog.Calls.TYPE, type)
                    values.put(CallLog.Calls.DATE, date)
                    values.put(CallLog.Calls.DURATION, duration)
                    values.put(CallLog.Calls.NEW, if (type == CallLog.Calls.MISSED_TYPE) 1 else 0)
                    values.put(CallLog.Calls.IS_READ, 1)
                    if (!name.isNullOrBlank()) values.put(CallLog.Calls.CACHED_NAME, name)
                    if (simId >= 0) {
                        // AOSP 的 simid 列 + 部分 ROM 的 phone_account_id；
                        // 都不是公开 API，写不进去会被忽略，不影响整条记录。
                        try {
                            values.put("simid", simId)
                        } catch (_: Throwable) {
                        }
                        try {
                            values.put("phone_account_id", simId.toString())
                        } catch (_: Throwable) {
                        }
                    }
                    val uri = cr.insert(CallLog.Calls.CONTENT_URI, values)
                    if (uri != null) ok++ else fail++
                } catch (t: Throwable) {
                    fail++
                    if (errs.size < 3) errs.add(t.message ?: t.toString())
                }
            }
            val out = mapOf("ok" to ok, "fail" to fail, "errors" to errs)
            Handler(Looper.getMainLooper()).post { result.success(out) }
        }.start()
    }

    // ---------------------------------------------------------- 水印相机辅助

    /// 存一张 JPEG 到相册。
    ///
    /// Android 10+ 用 MediaStore + RELATIVE_PATH（Pictures/学聚水印），
    /// **不需要任何存储权限**；9 及以下走老的 external 目录（清单里已有
    /// WRITE_EXTERNAL_STORAGE）。
    private fun saveImageToGallery(
        bytes: ByteArray,
        name: String,
        mime: String,
        result: MethodChannel.Result
    ) {
        Thread {
            try {
                val cr = contentResolver
                val values = ContentValues()
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name)
                values.put(MediaStore.Images.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/学聚水印")
                    values.put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw RuntimeException("相册里创建条目失败（存储不可用？）")
                val os = cr.openOutputStream(uri)
                    ?: throw RuntimeException("打开相册条目失败")
                os.use { it.write(bytes) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues()
                    done.put(MediaStore.Images.Media.IS_PENDING, 0)
                    cr.update(uri, done, null, null)
                }
                Handler(Looper.getMainLooper()).post { result.success(uri.toString()) }
            } catch (t: Throwable) {
                Handler(Looper.getMainLooper())
                    .post { result.error("save_failed", t.message ?: "保存失败", null) }
            }
        }.start()
    }

    /// 取一次当前定位。
    ///
    /// 先看缓存（getLastKnownLocation，秒回）；没有就注册一次更新，
    /// 拿到第一条立即返回，10 秒还没拿到就报失败（室内 GPS 弱时很正常，
    /// 让用户手输地点比一直转圈强）。
    @SuppressLint("MissingPermission")
    private fun currentLocationOnce(result: MethodChannel.Result) {
        if (!hasLocationPermission()) {
            result.error("no_perm", "还没给定位权限", null)
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val last = lastKnown(lm)
        if (last != null) {
            result.success(locToMap(last))
            return
        }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val listener = object : LocationListener {
            override fun onLocationChanged(l: Location) {
                if (done.compareAndSet(false, true)) {
                    try {
                        lm.removeUpdates(this)
                    } catch (_: Throwable) {
                    }
                    result.success(locToMap(l))
                }
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try {
            lm.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER, 0L, 0f, listener, Looper.getMainLooper()
            )
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper()
                )
            }
        } catch (t: Throwable) {
            if (done.compareAndSet(false, true)) {
                result.success(mapOf("ok" to false, "msg" to (t.message ?: "定位不可用")))
            }
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (done.compareAndSet(false, true)) {
                try {
                    lm.removeUpdates(listener)
                } catch (_: Throwable) {
                }
                result.success(mapOf("ok" to false, "msg" to "10 秒内没拿到定位，可以手动输入地点"))
            }
        }, 10000L)
    }

    private fun locToMap(l: Location): Map<String, Any?> = mapOf(
        "ok" to true,
        "lat" to l.latitude,
        "lng" to l.longitude,
        "alt" to if (l.hasAltitude()) l.altitude else null,
        "acc" to if (l.hasAccuracy()) l.accuracy.toDouble() else null
    )

    /// 经纬度 → 中文地址。Geocoder 要联网，且是阻塞调用，放子线程；
    /// 失败 / 没网统一返回空串，Dart 侧就当用户没填地址。
    private fun reverseGeocode(lat: Double, lng: Double, result: MethodChannel.Result) {
        Thread {
            var addr = ""
            try {
                val g = Geocoder(this, java.util.Locale.CHINA)
                val list = g.getFromLocation(lat, lng, 1)
                val a = list?.firstOrNull()
                if (a != null) {
                    val sb = StringBuilder()
                    for (p in listOf(a.adminArea, a.locality, a.subLocality, a.thoroughfare)) {
                        if (!p.isNullOrBlank() && !sb.contains(p)) sb.append(p)
                    }
                    addr = sb.toString()
                }
            } catch (_: Throwable) {
            }
            val out = addr
            Handler(Looper.getMainLooper()).post { result.success(out) }
        }.start()
    }

    // ---------------------------------------------------------- 视频缩略图

    // 从视频里抽一帧出来、压成 JPEG 字节。抽不到返回 null。
    //
    // [timeMs] 传 0（或负数）时自动取「时长的 10%」——
    // 视频开头往往是黑场 / 台标 / 版权页，拿第 0 帧当封面基本都是全黑，
    // 那就等于白做了。
    private fun extractVideoFrame(
        url: String,
        headers: Map<String, String>,
        timeMs: Long,
        maxWidth: Int
    ): ByteArray? {
        val mmr = MediaMetadataRetriever()
        try {
            if (url.startsWith("http://") || url.startsWith("https://")) {
                mmr.setDataSource(url, headers)
            } else {
                mmr.setDataSource(url)
            }

            var t = timeMs
            if (t <= 0L) {
                val dur = mmr
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                t = if (dur > 1000L) dur / 10 else 0L
            }
            val usec = t * 1000L

            // getScaledFrameAtTime 是 API 27 才有的 —— 直接取缩放好的位图，
            // 省掉一次 createScaledBitmap 的大内存分配（4K 视频一帧就是 30 MB）。
            val bmp: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                val h = (maxWidth * 9 / 16).coerceAtLeast(1)
                mmr.getScaledFrameAtTime(
                    usec,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidth,
                    h
                ) ?: mmr.getFrameAtTime(usec, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } else {
                mmr.getFrameAtTime(usec, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            val b = bmp ?: return null

            val out = java.io.ByteArrayOutputStream()
            // 质量 75 对 320px 宽的封面完全够，一张 10~20 KB ——
            // 几百个视频的封面加起来也就几 MB，不会把手机塞满。
            b.compress(Bitmap.CompressFormat.JPEG, 75, out)
            val bytes = out.toByteArray()
            out.close()
            b.recycle()
            return if (bytes.isEmpty()) null else bytes
        } finally {
            try {
                mmr.release()
            } catch (_: Throwable) {
            }
        }
    }

    // -------------------------------------------------------------- 选文件

    /**
     * 打开系统文件选择器，让用户挑任意一个或多个文件。
     *
     * 用老的 startActivityForResult 而不是 ActivityResultLauncher：
     * FlutterActivity 本身就是靠 onActivityResult 把结果转给插件的，
     * 这里跟着走同一条路，不会和 Flutter 的转发打架。
     */
    @Suppress("DEPRECATION")
    private fun pickAnyFiles(result: MethodChannel.Result) {
        if (pendingPick != null) {
            result.error("busy", "文件选择器已经打开了", null)
            return
        }
        pendingPick = result
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQ_PICK_FILES)
        } catch (t: Throwable) {
            // 极少数精简 ROM 里没有 DocumentsUI，别让 App 崩在这儿
            pendingPick = null
            result.error("no_picker", "这台设备没有可用的文件选择器：${t.message}", null)
        }
    }

    @Deprecated("FlutterActivity 走的就是老的 onActivityResult 通道")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_FILES) return
        val r = pendingPick ?: return
        pendingPick = null

        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            r.success(null) // 用户取消
            return
        }

        // 多选的结果放在 clipData 里，单选才在 data 上
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) {
            r.success(null)
            return
        }

        // 复制是纯 IO，必须离开主线程，否则大文件直接把 UI 冻住
        Thread {
            val out = ArrayList<Map<String, Any>>()
            for (u in uris) {
                copyUriToCache(u)?.let { out.add(it) }
            }
            Handler(Looper.getMainLooper()).post { r.success(out) }
        }.start()
    }

    /**
     * 把 content:// 指向的内容复制到 cacheDir/uploads/<时间戳>/ 下。
     * 失败返回 null（Dart 侧跳过这个文件，继续处理后面的）。
     */
    private fun copyUriToCache(uri: Uri): Map<String, Any>? {
        return try {
            val name = queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}"
            // 文件名里混进路径分隔符的话 File() 会当成子目录，先换掉
            val safe = name.replace('/', '_').replace('\\', '_')

            // 每次选择单独一个子目录：同名文件反复传也不会互相覆盖，
            // Dart 上传完直接删整个目录就行。
            val dir = File(File(cacheDir, "uploads"), System.currentTimeMillis().toString())
            if (!dir.exists() && !dir.mkdirs()) return null
            val target = File(dir, safe)

            val input = contentResolver.openInputStream(uri) ?: return null
            input.use { ins ->
                FileOutputStream(target).use { outs ->
                    ins.copyTo(outs, 64 * 1024)
                }
            }
            if (!target.exists() || target.length() <= 0L) return null

            HashMap<String, Any>().apply {
                put("name", name)
                put("path", target.absolutePath)
                put("size", target.length())
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** SAF 的 URI 里没有文件名字段，得问 ContentResolver 要。 */
    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0) c.getString(i) else null
                    } else {
                        null
                    }
                }
        } catch (t: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------- 定位

    private fun startLocation(sink: EventChannel.EventSink) {
        stopLocation()
        locationSink = sink
        val lm = try {
            getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        } catch (t: Throwable) {
            null
        }
        if (lm == null) {
            safeError(sink, "no_service", "这台设备没有定位服务")
            return
        }
        locationManager = lm
        try {
            // 先把系统缓存里的最后位置推一次，界面不用空着等
            lastKnown(lm)?.let { emitLocation(it) }

            var started = false
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper()
                )
                started = true
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 2000L, 0f, locationListener, Looper.getMainLooper()
                )
                started = true
            }
            if (!started) {
                safeError(sink, "provider_off", "系统的定位开关没打开（去「设置 → 位置信息」里打开）")
            }
        } catch (t: Throwable) {
            // 最常见的就是 SecurityException：用户没给定位权限
            safeError(sink, "denied", t.message ?: "定位权限不可用")
        }
    }

    private fun stopLocation() {
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (t: Throwable) {
            // 忽略：本来就没挂上
        }
        locationManager = null
        locationSink = null
    }

    private fun lastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (t: Throwable) {
                // 没有权限时这里会抛，直接跳过
            }
        }
        return best
    }

    private fun emitLocation(l: Location) {
        val sink = locationSink ?: return
        val out = HashMap<String, Any?>()
        out["lat"] = l.latitude
        out["lon"] = l.longitude
        if (l.hasAltitude()) out["alt"] = l.altitude
        if (l.hasAccuracy()) out["accuracy"] = l.accuracy.toDouble()
        if (l.hasSpeed()) out["speed"] = l.speed.toDouble()
        if (l.hasBearing()) out["bearing"] = l.bearing.toDouble()
        out["provider"] = if (l.provider == LocationManager.GPS_PROVIDER) "gps" else "network"
        out["time"] = l.time
        try {
            sink.success(out)
        } catch (t: Throwable) {
            // 通道已经关了（页面退出）—— 停掉定位就行
            stopLocation()
        }
    }

    private fun safeError(sink: EventChannel.EventSink, code: String, msg: String) {
        try {
            sink.error(code, msg, null)
        } catch (t: Throwable) {
            // 通道可能已经不在了
        }
    }

    /**
     * Android 11 起 `resources.displayMetrics` 返回的是「当前窗口」的 metrics，
     * 但 xdpi / ydpi 描述的是**面板本身**，不随窗口大小变化，所以仍然可用。
     * 落在这个区间外的值基本可以确定是乱报：
     *   下界 100 dpi —— 1985 年的显示器都比这高；
     *   上界 1200 dpi —— 索尼那台 4K 手机约 806，已经很极端了。
     */
    private fun readPhysicalDpi(): Map<String, Double>? {
        return try {
            val dm: DisplayMetrics = resources.displayMetrics
            val x = dm.xdpi.toDouble()
            val y = dm.ydpi.toDouble()
            val sane = x.isFinite() && y.isFinite() &&
                x > 100.0 && x < 1200.0 && y > 100.0 && y < 1200.0
            if (sane) mapOf("xdpi" to x, "ydpi" to y) else null
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 锁定到当前朝向。返回 true 表示调用成功（方向本身是否立刻生效由系统决定）；
     * 抛异常时返回 false，Dart 侧会退到「只允许当前那一族方向」的近似方案。
     *
     * 必须跑在主线程：`setRequestedOrientation` 是 View/Activity 的 API。
     * Flutter 的 MethodCallHandler 默认就在平台主线程回调，所以直接调没问题。
     */
    private fun lockCurrentOrientation(): Boolean {
        return try {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            true
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 打开「跟着手机方向自动翻转」。返回 true 表示原生这条路走通了。
     *
     * 用 `SCREEN_ORIENTATION_SENSOR` 而不是 `USER`：只有 SENSOR 才不管用户
     * 有没有在系统设置里关掉「自动旋转」。详见文件顶部第 3 点的说明。
     *
     * 为什么不用 `FULL_SENSOR`：那玩意连「倒着拿手机」（反向竖屏）也认，
     * 用户躺着看视频时画面会莫名其妙上下颠倒，体验很差。SENSOR 不含反向竖屏，
     * 正好对应 Flutter 那套「竖屏 + 左横屏 + 右横屏」。
     *
     * 抛异常时返回 false，Dart 侧会退到 `setPreferredOrientations` 的老路
     * （在系统自动旋转开着的时候仍然好用）。
     */
    private fun followOrientation(): Boolean {
        return try {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
            true
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * v1.8.0 新增：切到横屏并**保持在横屏**（左右两个横屏都行）。
     *
     * 场景：播放器打开一个「宽 > 高」的视频时，用户要求「默认横屏」——
     * 竖着拿手机看横屏视频，画面只占中间一条，上下全是黑边，很难受。
     *
     * 为什么用 `SCREEN_ORIENTATION_SENSOR_LANDSCAPE` 而不是
     * `SCREEN_ORIENTATION_LANDSCAPE`：
     *   LANDSCAPE 把方向钉死在「左横屏」那一个物理方向，手机往另一侧转
     *   画面就直接倒过来 180°；SENSOR_LANDSCAPE 允许左右两个横屏，
     *   系统按传感器选最近的那个，转来转去都不会倒。
     *
     * 想回竖屏：点播放器右上角的「锁定」→ 再点一次「解锁」，
     * 就回到跟随手机方向（`followOrientation`）了。
     */
    private fun landscapeOrientation(): Boolean {
        return try {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            true
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 后台录音服务。
     *
     * 状态全放在 companion object 上（进程内单例）：Dart 侧每秒钟问一次 `status`，
     * 拿的就是这几个值。用 @Volatile 是因为写它的是服务线程、读它的是平台主线程。
     *
     * 出错不抛给 Dart，而是写进 `lastError`：
     *   录音是「开了就该一直跑」的东西，中途某次 prepare 失败要让用户看到原因
     *   （比如麦克风被别的应用占着），而不是整个工具页崩掉。
     */
    class RecorderService : Service() {

        private var recorder: MediaRecorder? = null
        private var wakeLock: PowerManager.WakeLock? = null

        /**
         * 「最长录多久」的定时器（v1.6.0 新增）。
         *
         * 用 Handler 而不是 Dart 侧的 Timer：服务必须自己收尾 ——
         * 用户设置了「最多录 30 分钟」然后切后台，Dart 侧早就被冻结了，
         * 只有原生这条定时器能保证到点真的停下来并把文件写完。
         */
        private val main = Handler(Looper.getMainLooper())
        private var stopRunnable: Runnable? = null

        override fun onBind(intent: Intent?): IBinder? = null

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            val path = intent?.getStringExtra(EXTRA_PATH)
            if (path.isNullOrBlank()) {
                stopSelf()
                return START_NOT_STICKY
            }
            val maxMs = intent.getLongExtra(EXTRA_MAX_MS, 0L)
            // 已经在录了就别重开：会盖掉上一段
            if (running) return START_STICKY
            return try {
                startForegroundCompat()
                acquireWakeLock()
                startRecorder(path)
                running = true
                lastError = null
                startedAt = System.currentTimeMillis()
                scheduleAutoStop(maxMs)
                START_STICKY
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                running = false
                releaseAll()
                stopSelf()
                START_NOT_STICKY
            }
        }

        /**
         * 到点自动停。`maxMs <= 0` 表示不限时长。
         *
         * 走 `stopSelf()` 而不是直接 release：让 onDestroy 里那条收尾路径
         * 统一处理（停止 / 释放 / 撤通知），只有一处逻辑才不容易漏。
         */
        private fun scheduleAutoStop(maxMs: Long) {
            cancelAutoStop()
            if (maxMs <= 0L) return
            val r = Runnable {
                // 到点了：把录音停掉，通知也随之收掉
                stopSelf()
            }
            stopRunnable = r
            main.postDelayed(r, maxMs)
        }

        private fun cancelAutoStop() {
            val r = stopRunnable ?: return
            main.removeCallbacks(r)
            stopRunnable = null
        }

        override fun onDestroy() {
            releaseAll()
            running = false
            startedAt = 0L
            try {
                stopForeground(true)
            } catch (t: Throwable) {
                // 忽略：有的 ROM 在这时候已经自己收了
            }
            super.onDestroy()
        }

        private fun startForegroundCompat() {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "后台录音", NotificationManager.IMPORTANCE_LOW
                )
                ch.description = "录音进行中显示的常驻通知"
                nm.createNotificationChannel(ch)
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif: Notification = builder
                .setContentTitle("学聚正在录音")
                .setContentText("息屏、切到后台都会继续录")
                .setSmallIcon(applicationInfo.icon)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10 起可以显式声明前台服务类型；
                // Android 14 起「麦克风」这一类是硬要求，必须声明。
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }

        private fun acquireWakeLock() {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "studyhub:recorder")
                lock.setReferenceCounted(false)
                lock.acquire()
                wakeLock = lock
            } catch (t: Throwable) {
                // 拿不到唤醒锁也继续录 —— 只是息屏久了可能被系统降频
                wakeLock = null
            }
        }

        private fun startRecorder(path: String) {
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            // MPEG_4 + AAC = 手机和电脑都能直接播的 .m4a，体积也合适
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(96000)
            r.setOutputFile(path)
            r.prepare()
            r.start()
            recorder = r
        }

        private fun releaseAll() {
            cancelAutoStop()
            try {
                recorder?.stop()
            } catch (t: Throwable) {
                // 还没真正开始录就 stop 会抛 IllegalStateException —— 正常现象。
                // 这种情况下文件可能只有个空壳，交给 Dart 侧按大小判断。
            }
            try {
                recorder?.release()
            } catch (t: Throwable) {
                // 忽略
            }
            recorder = null
            try {
                val lock = wakeLock
                if (lock != null && lock.isHeld) lock.release()
            } catch (t: Throwable) {
                // 忽略
            }
            wakeLock = null
        }

        companion object {
            const val EXTRA_PATH = "path"
            const val EXTRA_MAX_MS = "maxMs"
            private const val CHANNEL_ID = "studyhub_recorder"
            private const val NOTIF_ID = 4101

            @Volatile
            var running: Boolean = false

            @Volatile
            var lastError: String? = null

            @Volatile
            var startedAt: Long = 0L

            fun start(context: Context, path: String, maxDurationMs: Long = 0L) {
                lastError = null
                val i = Intent(context, RecorderService::class.java)
                i.putExtra(EXTRA_PATH, path)
                i.putExtra(EXTRA_MAX_MS, maxDurationMs)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            }

            fun stop(context: Context) {
                try {
                    context.stopService(Intent(context, RecorderService::class.java))
                } catch (t: Throwable) {
                    // 忽略：本来就没在跑
                }
            }

            fun elapsedMs(): Long {
                val t0 = startedAt
                if (!running || t0 <= 0L) return 0L
                return System.currentTimeMillis() - t0
            }
        }
    }

    /**
     * 后台录像服务（v1.6.0 新增）。
     *
     * ── 为什么值得单独写一个服务 ────────────────────────────
     * 原来的录像走 Flutter 的 `camera` 插件，只能在**前台**录：
     * 一退到后台，Android 9 起会直接把相机会话掐掉，文件写不完。
     * 但「退到后台也能录」是完全可以做到的 —— 关键是把相机放进一个
     * `foregroundServiceType="camera"` 的**前台服务**里（这也是 Alibi 的做法：
     * 它的 VideoRecorderService 用的就是 android:foregroundServiceType="camera"）。
     * 官方文档写得很清楚：camera 类型的前台服务可以「继续在后台访问相机」，
     * 唯一的限制是**必须在前台启动**这个服务 —— 用户正是在前台点的「开始录像」，
     * 完全满足。
     *
     * ── 为什么没有预览画面 ──────────────────────────────────
     * 相机只能有一个持有者。前台服务的相机句柄一旦交给服务，Activity 这边
     * 就没有画面可显示了（要么服务录、要么页面预览，二选一）。
     * 好在「后台录像」这个场景本来就不需要盯着看（放兜里、当行车记录仪）。
     * 想要画面的话，页面上还有一条「前台录像（有画面）」的路。
     *
     * ── 用 Camera2 而不是 CameraX ──────────────────────────
     * Camera2 是系统框架自带的（`android.hardware.camera2.*`），
     * 不需要往 build.gradle 里加任何依赖 —— 这个项目的云端构建流程
     * 只注入一个 MainActivity.kt 和一个 AndroidManifest.xml，
     * 加 Gradle 依赖意味着还要改工作流，多一处可能失败的环节。
     *
     * ── 录制链路 ────────────────────────────────────────────
     * CameraManager.openCamera → MediaRecorder.prepare → 拿 `recorder.surface`
     * 当作 capture target → 开一个 TEMPLATE_RECORD 的重复请求。
     * 另外挂了一块**假 Surface**（`SurfaceTexture(10)`）当第二个 target：
     * 一部分 ROM 在「没有预览 target」时会拒绝开会话，加上它就稳了
     * （这些帧没人消费，直接丢掉，不耗什么）。
     */
    class VideoRecorderService : Service() {

        private var camera: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var recorder: MediaRecorder? = null
        private var dummyTexture: SurfaceTexture? = null
        private var dummySurface: Surface? = null
        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var wakeLock: PowerManager.WakeLock? = null
        private var stopRunnable: Runnable? = null

        /** 「相机开会话」的看门狗定时器（v1.8.0 新增），见 armOpenTimeout()。 */
        private var openTimeout: Runnable? = null

        override fun onBind(intent: Intent?): IBinder? = null

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            val path = intent?.getStringExtra(EXTRA_PATH)
            if (path.isNullOrBlank()) {
                stopSelf()
                return START_NOT_STICKY
            }
            if (running) return START_STICKY
            val front = intent.getStringExtra(EXTRA_LENS) == "front"
            val withAudio = intent.getBooleanExtra(EXTRA_AUDIO, true)
            val maxMs = intent.getLongExtra(EXTRA_MAX_MS, 0L)
            return try {
                startForegroundCompat(withAudio)
                acquireWakeLock()
                startBackgroundThread()
                val h = handler ?: throw IllegalStateException("录像线程没起来")
                // ★ v1.8.0 改：running / startedAt / 时长上限**不再在这里设**。
                //   原来这里一返回就 running = true，可相机是**异步**开的 ——
                //   Dart 侧那几秒轮询立刻就看到「在录」，于是真的失败也看不出来，
                //   用户看到的是「点了开始录像、界面说在录、结果没有文件」。
                //   现在要等会话真的配好、rec.start() 真的成功才算在录，
                //   见 openAndRecord() 里的 onConfigured。
                openAndRecord(path, front, withAudio, maxMs, h)
                START_STICKY
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                running = false
                releaseAll()
                stopSelf()
                START_NOT_STICKY
            }
        }

        override fun onDestroy() {
            releaseAll()
            running = false
            startedAt = 0L
            try {
                stopForeground(true)
            } catch (t: Throwable) {
                // 忽略
            }
            super.onDestroy()
        }

        // ------------------------------------------------ 前台通知与唤醒锁

        private fun startForegroundCompat(withAudio: Boolean) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "后台录像", NotificationManager.IMPORTANCE_LOW
                )
                ch.description = "录像进行中显示的常驻通知"
                nm.createNotificationChannel(ch)
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif: Notification = builder
                .setContentTitle("学聚正在录像")
                .setContentText("息屏、切到后台都会继续录")
                .setSmallIcon(applicationInfo.icon)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (withAudio) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notif, types)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }

        private fun acquireWakeLock() {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "studyhub:videorec")
                lock.setReferenceCounted(false)
                lock.acquire()
                wakeLock = lock
            } catch (t: Throwable) {
                wakeLock = null
            }
        }

        // ------------------------------------------------ 线程

        private fun startBackgroundThread() {
            val t = HandlerThread("studyhub-videorec")
            t.start()
            thread = t
            handler = Handler(t.looper)
        }

        private fun stopBackgroundThread() {
            val t = thread
            thread = null
            handler = null
            if (t == null) return
            t.quitSafely()
            try {
                t.join(500)
            } catch (e: InterruptedException) {
                // 忽略：线程本来就要结束了
            }
        }

        // ------------------------------------------------ 录制

        private fun openAndRecord(
            path: String, front: Boolean, withAudio: Boolean, maxMs: Long, h: Handler
        ) {
            val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: throw IllegalStateException("这台设备没有相机服务")
            val wantFacing = if (front) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            val id = pickCameraId(cm, wantFacing)
                ?: throw IllegalStateException("没有找到可用的摄像头")
            val chars = cm.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("读不到摄像头参数")
            val size = pickSize(map.getOutputSizes(MediaRecorder::class.java))
                ?: throw IllegalStateException("这台设备的摄像头不支持录像")

            // ── MediaRecorder 参数配置 ──────────────────────────────
            // ★★ v1.8.0 修的就是这里，也正是「后台录像提示 illegalStateException」的根因 ★★
            //
            //   v1.7.0 发现「设了 setAudioSource 却**没设** setAudioEncoder」是对的
            //   ——音频源和音频编码器必须成对出现，缺一个 prepare() 就废。
            //   但那一行**插错了位置**：插在了 setOutputFormat() **之前**。
            //
            //   官方文档写得很死（AOSP 里 MediaRecorder.setAudioEncoder 的注释原文）：
            //       Call this after setOutputFormat() but before prepare().
            //       @throws IllegalStateException if it is called before
            //               setOutputFormat() or after prepare().
            //   setVideoEncoder 同样有这一条。也就是说这两个编码器 setter
            //   **必须在 setOutputFormat() 之后**。
            //
            //   违反时原生直接抛一个 **message 为空的 IllegalStateException** ——
            //   这就是用户看到那个光秃秃的 "IllegalStateException" 的来源：
            //   lastError 走的是 `t.message ?: t.javaClass.simpleName`，
            //   消息为空时只剩一个类名，看不出是哪一行、也不知道为什么。
            //
            //   正确顺序（官方 Camera2 录像示例是这个顺序；本文件里一直能正常工作
            //   的 RecorderService.startRecorder 也恰好是这个顺序）：
            //       1. setVideoSource / setAudioSource      先定「源」
            //       2. setOutputFormat                      再定「容器」
            //       3. setVideoEncoder / setAudioEncoder    然后才是「编码器」
            //       4. setVideoSize / 帧率 / 码率 / 方向
            //       5. setOutputFile
            //       6. prepare()
            //   ⚠️ 别再调换 2 和 3。
            //
            //   另外每一步都记了名字（`step`）：任何一步失败，抛出来的消息都能
            //   说清「卡在哪一步 + 异常类名 + 原生消息」。之前只有一个类名，
            //   远程根本没法定位——这次的 bug 就是这么被藏了一整版的。
            var step = "创建 MediaRecorder"
            val rec: MediaRecorder = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
            } catch (t: Throwable) {
                throw stepError(step, t)
            }
            // 先记到字段上：万一下面的配置抛了，onStartCommand 的 catch 会走
            // releaseAll()，那条路就是靠这个字段把原生实例释放掉的。
            recorder = rec
            try {
                // 1) 源
                step = "setVideoSource"
                rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                if (withAudio) {
                    step = "setAudioSource"
                    rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                // 2) 容器
                step = "setOutputFormat"
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                // 3) 编码器 —— 必须排在上面那行之后，别往上挪
                step = "setVideoEncoder"
                rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (withAudio) {
                    step = "setAudioEncoder"
                    rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    step = "setAudioChannels"
                    rec.setAudioChannels(1)
                    step = "setAudioSamplingRate"
                    rec.setAudioSamplingRate(44100)
                    step = "setAudioEncodingBitRate"
                    rec.setAudioEncodingBitRate(96000)
                }
                // 4) 画面参数
                step = "setVideoSize"
                rec.setVideoSize(size.width, size.height)
                step = "setVideoFrameRate"
                rec.setVideoFrameRate(30)
                step = "setVideoEncodingBitRate"
                rec.setVideoEncodingBitRate(bitrateFor(size))
                step = "setOrientationHint"
                rec.setOrientationHint(orientationHint(chars, front))
                // 5) 落地路径
                step = "setOutputFile"
                rec.setOutputFile(path)
                // 6) 顺手挂个错误监听（必须在 prepare() 之前挂）。
                //    编码器**中途**抽风（码率不被这台机器支持、麦克风被别的 App
                //    抢走、存储写满…）原来只会静悄悄录出一个坏文件；
                //    现在能写进 lastError，Dart 侧每秒轮询就会把原因显示出来。
                step = "setOnErrorListener"
                rec.setOnErrorListener { _, what, extra ->
                    lastError = "录像器中途报错（what=$what，extra=$extra）"
                    running = false
                }
            } catch (t: Throwable) {
                throw stepError(step, t)
            }
            try {
                rec.prepare()
            } catch (t: Throwable) {
                // v1.7.0：把「哪一步、什么原因、可能是为什么」拼成一句人话再抛。
                // 原来失败时 lastError 只有一个光秃秃的类名（比如
                // "IllegalStateException"），用户和开发者都看不出问题在哪。
                try {
                    rec.release()
                } catch (_: Throwable) {
                    // 忽略
                }
                throw IllegalStateException(
                    "准备录像失败（${t.javaClass.simpleName}" +
                        (if (t.message.isNullOrBlank()) "" else "：${t.message}") +
                        "）。多半是这台设备不支持 ${size.width}x${size.height} 这个录像分辨率，" +
                        "或音频参数组合（有声音时要求 AAC 编码器可用）",
                    t
                )
            }

            // 假 Surface：给会话凑一个「不消费」的 target，见类注释
            val tex = SurfaceTexture(10)
            dummyTexture = tex
            val dummy = Surface(tex)
            dummySurface = dummy
            val targets = listOf<Surface>(rec.surface, dummy)

            // ★ v1.8.0 新增看门狗。
            //   openCamera 的回调「理论上」一定会来，但实测有的 ROM 在相机被别的
            //   App 占着时**永远不回调** —— 那时候 running 一直是 false，
            //   Dart 侧只看到「没起来」，却一个字的原因都没有，跟这次报的
            //   「点了没反应 / 只有个 IllegalStateException」是同一类体验。
            //   6 秒还没配上会话就直接定案，理由写清楚。
            armOpenTimeout(h)

            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    // 看门狗可能已经先定案并收摊了（recorder 被 releaseAll 清成 null）。
                    // 迟到的回调不能再往下走，否则会去 start() 一个已经释放的
                    // MediaRecorder，报出来的错跟真实原因完全无关，反而误导排查。
                    if (recorder == null) {
                        try {
                            dev.close()
                        } catch (_: Throwable) {
                            // 忽略
                        }
                        return
                    }
                    camera = dev
                    try {
                        @Suppress("DEPRECATION")
                        dev.createCaptureSession(
                            targets,
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    if (recorder == null) {
                                        try {
                                            s.close()
                                        } catch (_: Throwable) {
                                            // 忽略
                                        }
                                        return
                                    }
                                    session = s
                                    try {
                                        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                        for (t in targets) req.addTarget(t)
                                        req.set(
                                            CaptureRequest.CONTROL_AF_MODE,
                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                        )
                                        req.set(
                                            CaptureRequest.CONTROL_AE_MODE,
                                            CaptureRequest.CONTROL_AE_MODE_ON
                                        )
                                        s.setRepeatingRequest(req.build(), null, h)
                                        // 会话跑起来了才真正开始写文件
                                        rec.start()
                                        // ★ 到这里才算「真的在录」：会话配好了、
                                        //   MediaRecorder 也进了 Recording 态。
                                        //   running / startedAt / 时长上限都放在这一刻，
                                        //   Dart 侧那几秒轮询等的就是这件真事；
                                        //   任何一步失败都会走 fail()，原因一定落进 lastError。
                                        cancelOpenTimeout()
                                        running = true
                                        lastError = null
                                        startedAt = System.currentTimeMillis()
                                        scheduleAutoStop(maxMs, h)
                                    } catch (t: Throwable) {
                                        fail(t)
                                    }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    fail(IllegalStateException("相机会话配置失败"))
                                }
                            },
                            h
                        )
                    } catch (t: Throwable) {
                        fail(t)
                    }
                }

                override fun onDisconnected(dev: CameraDevice) {
                    dev.close()
                    if (camera === dev) camera = null
                }

                override fun onError(dev: CameraDevice, error: Int) {
                    fail(IllegalStateException("相机打开出错（code=$error）"))
                    dev.close()
                }
            }, h)
        }

        /** 相机侧失败：把原因留下来，让 Dart 侧轮询时能看到，然后收摊。 */
        private fun fail(t: Throwable) {
            // ★ v1.8.0：改成 `isNullOrBlank()` 判断。
            //   MediaRecorder 的不少原生方法抛的是**空消息**异常，`t.message`
            //   是 ""（空字符串、不是 null）时 `?:` 不生效，lastError 就成了一片空白，
            //   等于对用户什么都没说。空消息时至少退回类名。
            val m = t.message
            lastError = if (m.isNullOrBlank()) t.javaClass.simpleName else m
            running = false
            releaseAll()
            stopSelf()
        }

        /**
         * 把「卡在哪一步 + 异常类名 + 原生消息」拼成一句能直接定位的话（v1.8.0 新增）。
         *
         * 为什么非这么做不可：MediaRecorder 违反调用顺序时抛的是**空消息**的
         * IllegalStateException，只看类名完全不知道是哪一行。v1.7.0 到 v1.8.0
         * 之间那个「后台录像报 illegalStateException」就是这么被藏住的 ——
         * 用户手里只有三个字，排查只能靠猜。现在失败会直说到哪一步。
         */
        private fun stepError(step: String, t: Throwable): IllegalStateException =
            IllegalStateException(
                "录像参数配置失败，卡在「$step」这一步（${t.javaClass.simpleName}" +
                    (if (t.message.isNullOrBlank()) "" else "：${t.message}") +
                    "）。这多半是 MediaRecorder 的调用顺序问题，把这句话连同机型一起反馈即可",
                t
            )

        /**
         * 给「相机开会话」上个闹钟（v1.8.0 新增），到点还没配上就定案。
         *
         * 为什么需要：openCamera 的回调理论上一定会来，但有的 ROM 在相机被别的
         * App 占着时**永远不回调**。那时候服务既不成功也不报错，
         * 前台通知挂着、界面一直转圈，用户完全不知道发生了什么。
         */
        private fun armOpenTimeout(h: Handler) {
            cancelOpenTimeout()
            val r = Runnable {
                if (!running) {
                    fail(
                        IllegalStateException(
                            "相机打开超时（6 秒）：多半是相机被别的应用占着，或相机权限没给全"
                        )
                    )
                }
            }
            openTimeout = r
            h.postDelayed(r, OPEN_TIMEOUT_MS)
        }

        private fun cancelOpenTimeout() {
            val r = openTimeout ?: return
            openTimeout = null
            try {
                handler?.removeCallbacks(r)
            } catch (t: Throwable) {
                // 忽略：录像线程可能已经退了
            }
        }

        private fun scheduleAutoStop(maxMs: Long, h: Handler) {
            cancelAutoStop()
            if (maxMs <= 0L) return
            val r = Runnable { stopSelf() }
            stopRunnable = r
            h.postDelayed(r, maxMs)
        }

        private fun cancelAutoStop() {
            val r = stopRunnable ?: return
            handler?.removeCallbacks(r)
            stopRunnable = null
        }

        private fun releaseAll() {
            cancelAutoStop()
            cancelOpenTimeout()
            try {
                session?.stopRepeating()
            } catch (t: Throwable) {
                // 忽略
            }
            try {
                session?.close()
            } catch (t: Throwable) {
                // 忽略
            }
            session = null
            try {
                camera?.close()
            } catch (t: Throwable) {
                // 忽略
            }
            camera = null
            try {
                recorder?.stop()
            } catch (t: Throwable) {
                // 还没真正开始录就 stop 会抛 IllegalStateException —— 正常现象。
                // 这时候文件可能只是个空壳，交给 Dart 侧按大小判断并删掉。
            }
            try {
                recorder?.reset()
            } catch (t: Throwable) {
                // 忽略
            }
            try {
                recorder?.release()
            } catch (t: Throwable) {
                // 忽略
            }
            recorder = null
            try {
                dummySurface?.release()
            } catch (t: Throwable) {
                // 忽略
            }
            dummySurface = null
            try {
                dummyTexture?.release()
            } catch (t: Throwable) {
                // 忽略
            }
            dummyTexture = null
            try {
                val lock = wakeLock
                if (lock != null && lock.isHeld) lock.release()
            } catch (t: Throwable) {
                // 忽略
            }
            wakeLock = null
            stopBackgroundThread()
        }

        private fun pickCameraId(cm: CameraManager, facing: Int): String? {
            return try {
                var fallback: String? = null
                for (id in cm.cameraIdList) {
                    val f = cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING)
                    if (fallback == null) fallback = id
                    if (f != null && f == facing) return id
                }
                // 想要的那一侧不存在（比如很多机器没有前置）→ 退回随便一个能用的，
                // 总比直接失败强
                fallback
            } catch (t: Throwable) {
                null
            }
        }

        /** 从摄像头支持的那堆尺寸里挑一个最接近 1080p 的。 */
        private fun pickSize(sizes: Array<Size>?): Size? {
            if (sizes == null || sizes.isEmpty()) return null
            val target = 1920L * 1080L
            var best = sizes[0]
            var bestDiff = Long.MAX_VALUE
            for (s in sizes) {
                val d = Math.abs(s.width.toLong() * s.height.toLong() - target)
                if (d < bestDiff) {
                    bestDiff = d
                    best = s
                }
            }
            return best
        }

        private fun bitrateFor(size: Size): Int {
            // 约 4 bit/像素/帧 × 30 帧的经验值，再夹到 2~20 Mbps
            val v = size.width.toLong() * size.height.toLong() * 4L
            return v.coerceIn(2_000_000L, 20_000_000L).toInt()
        }

        /**
         * 让录出来的画面是正的。
         *
         * 传感器方向和手机朝向是两回事：竖屏拿着手机时，传感器常常是横的，
         * 不给 orientationHint 的话录出来会躺在那里。这个页面锁竖屏，
         * 所以按竖屏换算即可。
         *
         * v1.9.0+28 修：前置镜头**不要**额外 +180°。
         * 之前写成 `if (front) (so + 180) % 360`，用户实测前摄录出来
         * 就是转了 180° 的倒像 —— 原因是 MediaRecorder 的 setOrientationHint
         * 对前摄本身已经按传感器方向摆正了（镜像归显示层管），再叠 180° 恰好翻倒。
         * 后摄 so=90、前摄 so=270，直接用传感器值，竖屏录出来都是正的。
         */
        private fun orientationHint(chars: CameraCharacteristics, front: Boolean): Int {
            val so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            return so
        }

        companion object {
            const val EXTRA_PATH = "path"
            const val EXTRA_LENS = "lens"
            const val EXTRA_AUDIO = "audio"
            const val EXTRA_MAX_MS = "maxMs"
            private const val CHANNEL_ID = "studyhub_videorec"
            private const val NOTIF_ID = 4102

            /**
             * 相机开会话的看门狗时长（v1.8.0 新增）。
             * 取 6 秒：正常机型开会话在 1 秒以内，留足余量又不会让用户干等。
             * Dart 侧那个「等起来」的轮询窗口必须 ≥ 这个值，否则会在看门狗之前
             * 就误报「没起来」—— 两边都改了记得一起看。
             */
            private const val OPEN_TIMEOUT_MS = 6000L

            @Volatile
            var running: Boolean = false

            @Volatile
            var lastError: String? = null

            @Volatile
            var startedAt: Long = 0L

            fun start(
                context: Context,
                path: String,
                lens: String,
                withAudio: Boolean,
                maxDurationMs: Long
            ) {
                lastError = null
                val i = Intent(context, VideoRecorderService::class.java)
                i.putExtra(EXTRA_PATH, path)
                i.putExtra(EXTRA_LENS, lens)
                i.putExtra(EXTRA_AUDIO, withAudio)
                i.putExtra(EXTRA_MAX_MS, maxDurationMs)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            }

            fun stop(context: Context) {
                try {
                    context.stopService(Intent(context, VideoRecorderService::class.java))
                } catch (t: Throwable) {
                    // 忽略：本来就没在跑
                }
            }

            fun elapsedMs(): Long {
                val t0 = startedAt
                if (!running || t0 <= 0L) return 0L
                return System.currentTimeMillis() - t0
            }
        }
    }

    // ============================================================ 虚拟定位
    //
    // v1.9.0+28 新增。三条链路：
    //   1. 定位权限：checkSelfPermission + requestPermissions（结果由 Dart 侧轮询 status）
    //   2. 模拟位置：addTestProvider → setTestProviderEnabled → setTestProviderLocation
    //      每秒刷一次（很多 App 会丢弃「时间戳太旧」的定位）
    //   3. 真实定位：getLastKnownLocation（用来做「以我现在的位置为起点」）

    private var mockTimer: Handler? = null
    private var mockRunning = false
    private var mockLat = 0.0
    private var mockLng = 0.0
    private var mockAcc = 5f

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestLocationPermission() {
        if (hasLocationPermission()) return
        requestPermissions(
            arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            MOCKLOC_PERM_CODE
        )
    }

    private fun mockStatus(): Map<String, Any?> = mapOf(
        "hasPermission" to hasLocationPermission(),
        // v1.9.0+32：把「本应用有没有被选为模拟位置信息应用」也报给 Dart。
        // 用户最常卡在这一步（列表里找不到学聚 / 选完不知道成没成），
        // 直接读系统的 AppOps 比让他自己猜可靠得多。
        "selected" to isMockLocationApp(),
        "running" to mockRunning,
        "lat" to mockLat,
        "lng" to mockLng,
        "accuracy" to mockAcc.toDouble()
    )

    /**
     * 本应用是否已被选为「模拟位置信息应用」。
     *
     * 开发者选项里那次选择存到系统内部就是一个 AppOps：
     * `android:mock_location = allow`。这里读它来判断。
     */
    private fun isMockLocationApp(): Boolean {
        val appOps = try {
            getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        } catch (t: Throwable) {
            null
        } ?: return false
        return try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_MOCK_LOCATION,
                    android.os.Process.myUid(),
                    packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_MOCK_LOCATION,
                    android.os.Process.myUid(),
                    packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            false
        }
    }

    private fun mockLocationFor(provider: String, lat: Double, lng: Double, acc: Float): Location {
        val loc = Location(provider)
        loc.latitude = lat
        loc.longitude = lng
        loc.accuracy = acc
        loc.altitude = 30.0
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            loc.verticalAccuracyMeters = 1f
            loc.speedAccuracyMetersPerSecond = 1f
            loc.bearingAccuracyDegrees = 1f
        }
        loc.speed = 0f
        loc.bearing = 0f
        return loc
    }

    /** 返回 null = 成功；非 null = 给用户看的错误原因 */
    private fun startMock(lat: Double, lng: Double, acc: Float): String? {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return "系统定位服务不可用"
        mockLat = lat
        mockLng = lng
        mockAcc = acc
        var lastErr: String? = null
        var okAny = false
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                // 已经注册过就先移除，避免 "Provider already exists"
                try {
                    lm.removeTestProvider(provider)
                } catch (_: Throwable) {
                }
                // v1.9.0+29 修：这个重载要 **10 个参数**
                //   (name, requiresNetwork, requiresSatellite, requiresCell,
                //    hasMonetaryCost, supportsAltitude, supportsSpeed,
                //    supportsBearing, powerRequirement, accuracy)
                // 上一版只传了 9 个（漏了 supportsBearing），CI 报
                //   MainActivity.kt:1449 None of the following candidates is applicable
                //   fun addTestProvider(p0: String, … p7: Boolean, p8: Int, p9: Int):
                //     No value passed for parameter 'p9'.
                //   Argument type mismatch: actual type is 'Int', but 'Boolean' was expected.
                lm.addTestProvider(
                    provider,
                    false, // requiresNetwork
                    true,  // requiresSatellite
                    false, // requiresCell
                    false, // hasMonetaryCost
                    true,  // supportsAltitude
                    true,  // supportsSpeed
                    true,  // supportsBearing
                    Criteria.POWER_LOW,
                    Criteria.ACCURACY_FINE
                )
                lm.setTestProviderEnabled(provider, true)
                lm.setTestProviderLocation(provider, mockLocationFor(provider, lat, lng, acc))
                okAny = true
            } catch (e: SecurityException) {
                lastErr = "还没有把学聚选为「模拟位置信息应用」：\n" +
                    "设置 → 开发者选项 → 选择模拟位置信息应用 → 选学聚"
            } catch (t: Throwable) {
                lastErr = t.message ?: "注入坐标失败"
            }
        }
        if (!okAny) return lastErr ?: "注入坐标失败"
        mockRunning = true
        // 每秒刷新，防止定位时间戳过期被上层丢弃
        mockTimer?.removeCallbacksAndMessages(null)
        val h = Handler(Looper.getMainLooper())
        mockTimer = h
        val tick = object : Runnable {
            override fun run() {
                if (!mockRunning) return
                for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                    try {
                        lm.setTestProviderLocation(
                            provider, mockLocationFor(provider, mockLat, mockLng, mockAcc)
                        )
                    } catch (_: Throwable) {
                    }
                }
                h.postDelayed(this, 1000L)
            }
        }
        h.postDelayed(tick, 1000L)
        return null
    }

    private fun stopMock() {
        mockRunning = false
        mockTimer?.removeCallbacksAndMessages(null)
        mockTimer = null
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                lm.setTestProviderEnabled(provider, false)
            } catch (_: Throwable) {
            }
            try {
                lm.removeTestProvider(provider)
            } catch (_: Throwable) {
            }
        }
    }

    /** 真实定位（上次已知位置）：起点用 */
    private fun lastKnown(): Map<String, Any?> {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return mapOf("ok" to false, "msg" to "系统定位服务不可用")
        if (!hasLocationPermission()) return mapOf("ok" to false, "msg" to "还没给定位权限")
        var best: Location? = null
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || l.time > best!!.time) best = l
            } catch (_: Throwable) {
            }
        }
        val b = best ?: return mapOf("ok" to false, "msg" to "拿不到已知位置，先去室外或有网的地方开一下定位")
        return mapOf(
            "ok" to true,
            "lat" to b.latitude,
            "lng" to b.longitude,
            "accuracy" to b.accuracy.toDouble()
        )
    }

    // ---- 本地偏好存储实现（v2.0.0+49 新增）----
    //
    // 用系统 SharedPreferences 直接读写。文件名 "FlutterSharedPreferences"
    // 和键前缀 "flutter." 都是 shared_preferences 插件当年的约定，照抄下来
    // 就能直接接管老数据 —— 用户升级后设置、阅读进度、数独存档全在。
    private fun prefFile() =
        getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)

    private fun prefsGetAll(): Map<String, Any?> {
        val out = HashMap<String, Any?>()
        for ((k, v) in prefFile().all) {
            val key = if (k.startsWith("flutter.")) k.substring(8) else k
            // StandardMessageCodec 不认 Set，插件的字符串列表存的就是 Set，
            // 这里统一摊成 List 再回给 Dart。
            out[key] = if (v is Set<*>) v.map { it.toString() } else v
        }
        return out
    }

    private fun prefsSet(key: String, value: Any?): Boolean {
        val e = prefFile().edit()
        val full = "flutter.$key"
        when (value) {
            null -> e.remove(full)
            is String -> e.putString(full, value)
            is Boolean -> e.putBoolean(full, value)
            is Int -> e.putInt(full, value)
            is Long -> e.putLong(full, value)
            // 和官方插件一致：double 落盘是 float（插件历史行为就是这样，
            // 本 App 里 double 只用于字号/进度这类值，精度足够）。
            is Double -> e.putFloat(full, value.toFloat())
            is Float -> e.putFloat(full, value)
            is List<*> -> e.putStringSet(full, value.map { it.toString() }.toSet())
            else -> e.putString(full, value.toString())
        }
        return e.commit()
    }

    private fun prefsRemove(key: String): Boolean =
        prefFile().edit().remove("flutter.$key").commit()

    private fun prefsClear(): Boolean = prefFile().edit().clear().commit()

    private fun openDevOptions() {
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (_: Throwable) {
            try {
                val i = Intent(Settings.ACTION_SETTINGS)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (_: Throwable) {
            }
        }
    }

    // ================================================================ 屏幕坐标悬浮十字（v2.4.1）
    //
    // 仿 FastStone Capture 的「屏幕十字」：横贯全屏的横线 + 竖线，交叉点即坐标。
    // 系统级悬浮窗（TYPE_APPLICATION_OVERLAY），切到别的 App 仍在最上层。
    //
    // 关键设计 —— 两个 View，互不干扰：
    //   * 画线层（CrosshairLineView）：全屏、透明、FLAG_NOT_TOUCHABLE —— 只画线，
    //     所有触摸都穿透给下面的 App，用户照样正常操作其它 App。
    //   * 手柄层（CrosshairHandleView）：只有一个小圆钮，落在交叉点上，可拖动；
    //     拖动时更新交叉点坐标；长按/点右上角区域退出。手柄自带「×」退出按钮，
    //     这就是用户要的「固定退出方法」——任何时候都能关掉。

    private fun crosshairType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun startCrosshair(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        if (crosshairLineView != null) return true
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = resources.displayMetrics
            if (crossX == 0 || crossY == 0) {
                crossX = dm.widthPixels / 2
                crossY = dm.heightPixels / 2
            }

            // 1) 画线层：全屏、触摸穿透
            val lineView = CrosshairLineView(this)
            val lineLp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                crosshairType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }
            wm.addView(lineView, lineLp)

            // 2) 手柄层：小圆钮，可拖动，带退出
            val handle = CrosshairHandleView(this)
            handle.onMove = { x, y ->
                crossX = x
                crossY = y
                lineView.update(x, y)
                crosshairSink?.success(mapOf("x" to x, "y" to y))
            }
            handle.onExit = { stopCrosshair() }
            val hs = 132 // 手柄尺寸(px)
            val handleLp = WindowManager.LayoutParams(
                hs, hs, crosshairType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // 让手柄中心对准交叉点
                x = crossX - hs / 2
                y = crossY - hs / 2
            }
            handle.setCenter(crossX, crossY, hs)
            wm.addView(handle, handleLp)

            crosshairLineView = lineView
            crosshairHandleView = handle
            crosshairWm = wm
            crosshairSink?.success(mapOf("x" to crossX, "y" to crossY))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopCrosshair() {
        try {
            crosshairHandleView?.let { crosshairWm?.removeView(it) }
            crosshairLineView?.let { crosshairWm?.removeView(it) }
        } catch (_: Throwable) {
        }
        crosshairLineView = null
        crosshairHandleView = null
        crosshairWm = null
        crosshairSink?.success(mapOf("stopped" to true))
    }

    /// 画线层：全屏透明，只画贯穿全屏的红线 + 交叉点坐标框。触摸被穿透。
    private class CrosshairLineView(context: Context) : View(context) {
        private var px = 0f
        private var py = 0f
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            strokeWidth = 2f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.FILL
        }
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 32f
        }

        fun update(x: Int, y: Int) {
            px = x.toFloat()
            py = y.toFloat()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawLine(0f, py, w, py, linePaint)
            canvas.drawLine(px, 0f, px, h, linePaint)
            canvas.drawCircle(px, py, 6f, dotPaint)

            val label = "X: ${px.toInt()} , Y: ${py.toInt()}"
            val tw = textPaint.measureText(label)
            val bw = tw + 28f
            val bh = 56f
            var bx = px + 16f
            var by = py + 16f
            if (bx + bw > w) bx = px - bw - 16f
            if (by + bh > h) by = py - bh - 16f
            if (bx < 0f) bx = 0f
            if (by < 0f) by = 0f
            canvas.drawRect(bx, by, bx + bw, by + bh, boxPaint)
            val fm = textPaint.fontMetrics
            val baseline = by + bh / 2f + (fm.descent - fm.ascent) / 2f - fm.descent
            canvas.drawText(label, bx + 14f, baseline, textPaint)
        }
    }

    /// 手柄层：小圆钮 + 右上角「×」退出圆钮。只有这一小块接收触摸，
    /// 其余屏幕区域全部穿透给其它 App。
    private class CrosshairHandleView(context: Context) : View(context) {
        var onMove: ((Int, Int) -> Unit)? = null
        var onExit: (() -> Unit)? = null
        private var centerX = 0f // 视图内坐标
        private var centerY = 0f
        private var viewSize = 132f
        private var downX = 0f
        private var downY = 0f
        private var startLeft = 0
        private var startTop = 0
        private var dragging = false

        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 220, 40, 40)
            style = Paint.Style.FILL
        }
        private val exitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 30, 30, 30)
            style = Paint.Style.FILL
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
        }
        private val exitTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            textAlign = Paint.Align.CENTER
        }

        /// 让手柄圆心对准屏幕坐标 (cx, cy)（视图内部坐标 = 屏幕 - 视图左上角）
        fun setCenter(cx: Int, cy: Int, size: Int) {
            viewSize = size.toFloat()
            centerX = size / 2f
            centerY = size / 2f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // 主圆钮（圆心在视图中心）
            canvas.drawCircle(centerX, centerY, 26f, knobPaint)
            // 圆钮里的十字准星
            canvas.drawLine(centerX - 12f, centerY, centerX + 12f, centerY, crossPaint)
            canvas.drawLine(centerX, centerY - 12f, centerX, centerY + 12f, crossPaint)
            // 右上角退出圆钮
            val ex = viewSize - 20f
            val ey = 20f
            canvas.drawCircle(ex, ey, 18f, exitPaint)
            val fm = exitTextPaint.fontMetrics
            val base = ey + (fm.descent - fm.ascent) / 2f - fm.descent
            canvas.drawText("×", ex, base, exitTextPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 退出按钮区域
                    val ex = viewSize - 20f
                    val ey = 20f
                    val dx = x - ex
                    val dy = y - ey
                    if (dx * dx + dy * dy <= 26f * 26f) {
                        onExit?.invoke()
                        return true
                    }
                    downX = x
                    downY = y
                    // 用 Window 当前位置（layout params）
                    val lp = layoutParams as WindowManager.LayoutParams
                    startLeft = lp.x
                    startTop = lp.y
                    dragging = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return false
                    val lp = layoutParams as WindowManager.LayoutParams
                    lp.x = (startLeft + (x - downX)).toInt()
                    lp.y = (startTop + (y - downY)).toInt()
                    try {
                        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                            .updateViewLayout(this, lp)
                    } catch (_: Throwable) {
                    }
                    // 交叉点 = 手柄圆心在屏幕上的位置 = lp.x + centerX
                    val cx = lp.x + centerX.toInt()
                    val cy = lp.y + centerY.toInt()
                    onMove?.invoke(cx, cy)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        private const val CHANNEL = "studyhub/display"
        private const val LOCATION_CHANNEL = "studyhub/location"
        private const val RECORDER_CHANNEL = "studyhub/recorder"
        private const val AUDIO_CHANNEL = "studyhub/audio"
        private const val VIDEOREC_CHANNEL = "studyhub/videorec"
        private const val MOCKLOC_CHANNEL = "studyhub/mockloc"
        private const val THUMB_CHANNEL = "studyhub/thumb"
        private const val FILES_CHANNEL = "studyhub/files"
        private const val CALLLOG_CHANNEL = "studyhub/calllog"
        private const val CAMERA_CHANNEL = "studyhub/camera"
        private const val PREFS_CHANNEL = "studyhub/prefs"
        private const val CROSSHAIR_CHANNEL = "studyhub/crosshair"
        private const val CROSSHAIR_EVENTS = "studyhub/crosshair/events"
        private const val MOCKLOC_PERM_CODE = 5201
        private const val CALLLOG_PERM_CODE = 5202
        private const val REQ_PICK_FILES = 5301
    }
}
