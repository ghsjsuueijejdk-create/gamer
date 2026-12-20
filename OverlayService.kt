package com.example.gamepadmapper

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import kotlin.math.abs
import kotlin.math.max

class OverlayService : Service() {

    enum class Mode { SETUP, PLAY }
    enum class WidgetType { BUTTON, LEFT_STICK, RIGHT_STICK }

    data class WidgetConfig(
        val type: WidgetType,
        var binding: String? = null,
        var x: Int = 0,
        var y: Int = 0,
        var sensitivity: Int = 5
    )

    inner class OverlayWidget(
        val config: WidgetConfig,
        val view: View,
        val params: WindowManager.LayoutParams,
        val pointerId: Int
    )

    private lateinit var windowManager: WindowManager
    private lateinit var profileManager: ProfileManager
    private var inputService: IInputService? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null

    private val widgets = mutableListOf<OverlayWidget>()
    private var nextPointerId = 0

    private var menuButton: View? = null
    private var menuPanel: View? = null
    private var settingsPanel: View? = null
    private var keyCatcherView: View? = null

    private var mode = Mode.SETUP
    private var currentProfileName = "По умолчанию"
    private var currentDeadzone = 0.15f
    private var profileLoaded = false
    private var awaitingBindingWidget: OverlayWidget? = null

    private val gamepadLeftX = RefFloat()
    private val gamepadLeftY = RefFloat()
    private val gamepadRightX = RefFloat()
    private val gamepadRightY = RefFloat()

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var leftStickJob: Job? = null
    private var rightStickJob: Job? = null

    private val activeButtonBindings = mutableSetOf<String>()
    private val activePointerIds = mutableSetOf<Int>()
    private var leftStickActive = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            inputService = IInputService.Stub.asInterface(binder)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            inputService = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        profileManager = ProfileManager(this)

        createNotificationChannel()
        startForegroundWithType()

        bindInputUserService()
        addKeyCatcher()
        addMenuButton()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nameExtra = intent?.getStringExtra("profile_name")
        if (nameExtra != null) {
            currentProfileName = nameExtra
            getSharedPreferences("overlay_state", MODE_PRIVATE).edit()
                .putString("last_profile", nameExtra).apply()
        } else {
            currentProfileName = getSharedPreferences("overlay_state", MODE_PRIVATE)
                .getString("last_profile", "По умолчанию") ?: "По умолчанию"
        }

        if (!profileLoaded) {
            loadCurrentProfile()
            startStickLoops()
            profileLoaded = true
        }
        return START_STICKY
    }

    // ---------- Foreground ----------

    private fun startForegroundWithType() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Gamepad Mapper v0.4")
            .setContentText("Оверлей активен")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Gamepad Mapper", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    // ---------- Shizuku ----------

    private fun bindInputUserService() {
        val args = Shizuku.UserServiceArgs(ComponentName(packageName, InputUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("input_service")
            .debuggable(false)
            // AIDL изменился относительно v0.1 — version(2) заставляет
            // Shizuku пересоздать сервис, иначе pointerDown() не найдёт транзакцию.
            .version(2)
        userServiceArgs = args
        Shizuku.bindUserService(args, serviceConnection)
    }

    // ---------- KeyCatcher ----------

    private inner class KeyCatcherView(context: Context) : View(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (handleKeyEvent(event.keyCode, event)) return true
            return super.dispatchKeyEvent(event)
        }

        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (handleMotionEvent(event)) return true
            return super.onGenericMotionEvent(event)
        }
    }

    private fun addKeyCatcher() {
        val view = KeyCatcherView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
        }
        windowManager.addView(view, params)
        view.post { view.requestFocus() }
        keyCatcherView = view
    }

    // ---------- Menu ----------

    private fun addMenuButton() {
        val btn = TextView(this).apply {
            text = "🎮"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = circleDrawable(Color.parseColor("#CC222222"), Color.parseColor("#FFFFFFFF"))
        }
        val params = WindowManager.LayoutParams(
            dp(56), dp(56),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20; y = 200
        }
        btn.setOnClickListener { togglePanel() }
        windowManager.addView(btn, params)
        menuButton = btn
    }

    private fun togglePanel() {
        if (menuPanel != null) removePanel() else addPanel()
    }

    private fun addPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedRectDrawable(Color.parseColor("#EE111111"), Color.parseColor("#FF444444"), 12)
        }

        fun addBtn(label: String, onClick: () -> Unit): Button {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { onClick() }
            root.addView(b)
            return b
        }

        addBtn("+ Кнопка") { addButtonWidget() }
        addBtn("+ Левый стик") { addStickWidget(WidgetType.LEFT_STICK) }
        addBtn("+ Правый стик") { addStickWidget(WidgetType.RIGHT_STICK) }
        addBtn("Настройки камеры") {
            removePanel()
            showCameraSettings()
        }

        val modeBtn = Button(this).apply {
            text = modeLabel()
            setOnClickListener {
                mode = if (mode == Mode.SETUP) Mode.PLAY else Mode.SETUP
                text = modeLabel()
                applyMode()
            }
        }
        root.addView(modeBtn)

        addBtn("Сохранить") { saveCurrentProfile() }
        addBtn("Закрыть оверлей") { stopSelf() }

        val params = WindowManager.LayoutParams(
            dp(240),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20; y = 300
        }
        windowManager.addView(root, params)
        menuPanel = root
    }

    private fun modeLabel(): String =
        if (mode == Mode.SETUP) "Режим: Настройка" else "Режим: Игра"

    private fun removePanel() {
        menuPanel?.let { runCatching { windowManager.removeView(it) } }
        menuPanel = null
    }

    // ---------- Camera settings ----------

    private fun showCameraSettings() {
        removeSettingsPanel()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRectDrawable(Color.parseColor("#EE222222"), Color.parseColor("#FF666666"), 16)
            minimumWidth = dp(280)
        }

        val rightStick = widgets.firstOrNull { it.config.type == WidgetType.RIGHT_STICK }
        val currentSens = rightStick?.config?.sensitivity ?: 5

        root.addView(TextView(this).apply {
            text = "Чувствительность правого стика"
            setTextColor(Color.WHITE)
            textSize = 14f
        })

        val sensValueLabel = TextView(this).apply {
            text = currentSens.toString()
            setTextColor(Color.parseColor("#00FFAA"))
            textSize = 20f
        }
        root.addView(sensValueLabel)

        val sensSlider = SeekBar(this).apply {
            max = 19
            progress = (currentSens - 1).coerceIn(0, 19)
            isEnabled = rightStick != null
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    sensValueLabel.text = (p + 1).toString()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(sensSlider)

        if (rightStick == null) {
            root.addView(TextView(this).apply {
                text = "Добавьте правый стик, чтобы настроить"
                setTextColor(Color.GRAY)
                textSize = 10f
            })
        }

        root.addView(TextView(this).apply {
            text = "Мёртвая зона стиков"
            setTextColor(Color.WHITE)
            textSize = 14f
        })

        val dzValueLabel = TextView(this).apply {
            text = "%.2f".format(currentDeadzone)
            setTextColor(Color.parseColor("#00FFAA"))
            textSize = 20f
        }
        root.addView(dzValueLabel)

        val dzSlider = SeekBar(this).apply {
            max = 35
            progress = ((currentDeadzone - 0.05f) * 100).toInt().coerceIn(0, 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 0.05f + p * 0.01f
                    dzValueLabel.text = "%.2f".format(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(dzSlider)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }

        btnRow.addView(Button(this).apply {
            text = "Отмена"
            setOnClickListener { removeSettingsPanel() }
        })

        btnRow.addView(Button(this).apply {
            text = "OK"
            setOnClickListener {
                val newSens = sensSlider.progress + 1
                val newDz = 0.05f + dzSlider.progress * 0.01f
                rightStick?.config?.sensitivity = newSens
                currentDeadzone = newDz
                removeSettingsPanel()
                Toast.makeText(this@OverlayService, "Настройки применены", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(btnRow)

        val params = WindowManager.LayoutParams(
            dp(300),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        windowManager.addView(root, params)
        settingsPanel = root
    }

    private fun removeSettingsPanel() {
        settingsPanel?.let { runCatching { windowManager.removeView(it) } }
        settingsPanel = null
    }

    // ---------- Widgets ----------

    private fun addButtonWidget() {
        val cx = resources.displayMetrics.widthPixels / 2
        val cy = resources.displayMetrics.heightPixels / 2
        createButtonWidget(WidgetConfig(WidgetType.BUTTON, null, cx, cy, 5))
    }

    private fun addStickWidget(type: WidgetType) {
        if (widgets.any { it.config.type == type }) {
            Toast.makeText(this, "Такой стик уже есть", Toast.LENGTH_SHORT).show()
            return
        }
        val cx = resources.displayMetrics.widthPixels / 2
        val cy = resources.displayMetrics.heightPixels / 2
        createStickWidget(WidgetConfig(type, null, cx, cy, 5))
    }

    private fun createButtonWidget(config: WidgetConfig) {
        val size = dp(56)
        val tv = TextView(this).apply {
            text = config.binding ?: "?"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = circleDrawable(Color.parseColor("#CC444444"), Color.parseColor("#FFFFFFFF"))
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = config.x - size / 2
            y = config.y - size / 2
        }
        val widget = OverlayWidget(config, tv, params, nextPointerId++)
        attachWidgetTouch(widget)
        windowManager.addView(tv, params)
        widgets.add(widget)
    }

    private fun createStickWidget(config: WidgetConfig) {
        val size = dp(140)
        val tv = TextView(this).apply {
            text = if (config.type == WidgetType.LEFT_STICK) "◐" else "◎"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = circleDrawable(Color.parseColor("#33333333"), Color.parseColor("#FFAAAAAA"))
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = config.x - size / 2
            y = config.y - size / 2
        }
        val widget = OverlayWidget(config, tv, params, nextPointerId++)
        attachWidgetTouch(widget)
        windowManager.addView(tv, params)
        widgets.add(widget)
    }

    private fun attachWidgetTouch(widget: OverlayWidget) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var downTime = 0L
        var moved = false

        widget.view.setOnTouchListener { v, event ->
            if (mode != Mode.SETUP) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = widget.params.x
                    startY = widget.params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    downTime = SystemClock.uptimeMillis()
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true

                    val screenW = resources.displayMetrics.widthPixels
                    val screenH = resources.displayMetrics.heightPixels
                    widget.params.x = (startX + dx.toInt()).coerceIn(0, max(0, screenW - v.width))
                    widget.params.y = (startY + dy.toInt()).coerceIn(0, max(0, screenH - v.height))
                    windowManager.updateViewLayout(v, widget.params)
                    widget.config.x = widget.params.x + v.width / 2
                    widget.config.y = widget.params.y + v.height / 2
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val elapsed = SystemClock.uptimeMillis() - downTime
                        if (elapsed > 500) {
                            confirmDeleteWidget(widget)
                        } else if (widget.config.type == WidgetType.BUTTON && widget.config.binding == null) {
                            awaitingBindingWidget = widget
                            Toast.makeText(this, "Нажмите кнопку или курок на геймпаде", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun confirmDeleteWidget(widget: OverlayWidget) {
        if (widget.pointerId in activePointerIds) {
            inputService?.pointerUp(widget.pointerId)
            activePointerIds.remove(widget.pointerId)
        }
        if (widget.config.type == WidgetType.LEFT_STICK) leftStickActive = false
        widget.config.binding?.let { activeButtonBindings.remove(it) }

        widgets.remove(widget)
        windowManager.removeView(widget.view)
    }

    // ---------- Profile save/load ----------

    private fun loadCurrentProfile() {
        widgets.forEach { runCatching { windowManager.removeView(it.view) } }
        widgets.clear()
        activeButtonBindings.clear()
        activePointerIds.clear()
        leftStickActive = false

        val profile = profileManager.loadProfile(currentProfileName) ?: return
        currentDeadzone = profile.deadzone

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        profile.widgets.forEach { wd ->
            val type = when (wd.type) {
                "button" -> WidgetType.BUTTON
                "left_stick" -> WidgetType.LEFT_STICK
                "right_stick" -> WidgetType.RIGHT_STICK
                else -> WidgetType.BUTTON
            }
            val px = (wd.x * screenW).toInt().coerceIn(0, screenW)
            val py = (wd.y * screenH).toInt().coerceIn(0, screenH)
            val cfg = WidgetConfig(type, wd.binding, px, py, wd.sensitivity)
            if (type == WidgetType.BUTTON) createButtonWidget(cfg) else createStickWidget(cfg)
        }
        applyMode()
    }

    private fun saveCurrentProfile() {
        val screenW = resources.displayMetrics.widthPixels.toFloat()
        val screenH = resources.displayMetrics.heightPixels.toFloat()
        val data = widgets.map {
            WidgetData(
                type = when (it.config.type) {
                    WidgetType.BUTTON -> "button"
                    WidgetType.LEFT_STICK -> "left_stick"
                    WidgetType.RIGHT_STICK -> "right_stick"
                },
                binding = it.config.binding,
                x = it.config.x / screenW,
                y = it.config.y / screenH,
                sensitivity = it.config.sensitivity
            )
        }
        profileManager.saveProfile(Profile(currentProfileName, data, currentDeadzone))
        Toast.makeText(this, "Профиль сохранён: $currentProfileName", Toast.LENGTH_SHORT).show()
    }

    // ---------- Mode ----------

    private fun applyMode() {
        val play = (mode == Mode.PLAY)
        widgets.forEach { w ->
            w.params.flags = if (play) {
                w.params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                w.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            w.view.alpha = if (play) 0.45f else 1f
            windowManager.updateViewLayout(w.view, w.params)
        }
        if (!play) releaseAllActivePointers()
    }

    private fun releaseAllActivePointers() {
        if (activePointerIds.isNotEmpty()) {
            activePointerIds.toList().forEach { id ->
                inputService?.pointerUp(id)
            }
            activePointerIds.clear()
        }
        activeButtonBindings.clear()
        leftStickActive = false
    }

    // ---------- Gamepad key events ----------

    private fun handleKeyEvent(keyCode: Int, event: KeyEvent): Boolean {
        if (awaitingBindingWidget != null && event.action == KeyEvent.ACTION_DOWN) {
            val binding = keycodeToBinding(keyCode)
            if (binding != null) {
                bindWidget(awaitingBindingWidget!!, binding)
                awaitingBindingWidget = null
                return true
            }
        }

        if (mode != Mode.PLAY) return false

        val binding = keycodeToBinding(keyCode) ?: return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> setButtonState(binding, true)
            KeyEvent.ACTION_UP -> setButtonState(binding, false)
        }
        return true
    }

    private fun keycodeToBinding(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> "A"
        KeyEvent.KEYCODE_BUTTON_B -> "B"
        KeyEvent.KEYCODE_BUTTON_X -> "X"
        KeyEvent.KEYCODE_BUTTON_Y -> "Y"
        KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
        KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
        KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
        KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
        KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
        KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
        KeyEvent.KEYCODE_BUTTON_START -> "START"
        KeyEvent.KEYCODE_BUTTON_SELECT -> "SELECT"
        KeyEvent.KEYCODE_DPAD_UP -> "D-UP"
        KeyEvent.KEYCODE_DPAD_DOWN -> "D-DOWN"
        KeyEvent.KEYCODE_DPAD_LEFT -> "D-LEFT"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "D-RIGHT"
        else -> null
    }

    private fun bindWidget(widget: OverlayWidget, binding: String) {
        widget.config.binding = binding
        if (widget.view is TextView) (widget.view as TextView).text = binding
    }

    private fun setButtonState(binding: String, pressed: Boolean) {
        if (pressed && binding in activeButtonBindings) return
        if (!pressed && binding !in activeButtonBindings) return

        val widget = widgets.firstOrNull {
            it.config.type == WidgetType.BUTTON && it.config.binding == binding
        } ?: run {
            if (pressed) activeButtonBindings.add(binding) else activeButtonBindings.remove(binding)
            return
        }

        if (pressed) {
            activeButtonBindings.add(binding)
            activePointerIds.add(widget.pointerId)
            inputService?.pointerDown(widget.pointerId, widget.config.x.toFloat(), widget.config.y.toFloat())
        } else {
            activeButtonBindings.remove(binding)
            activePointerIds.remove(widget.pointerId)
            inputService?.pointerUp(widget.pointerId)
        }
    }

    // ---------- Gamepad motion ----------

    private fun handleMotionEvent(event: MotionEvent): Boolean {
        gamepadLeftX.value = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        gamepadLeftY.value = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        gamepadRightX.value = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        gamepadRightY.value = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))

        val l2 = max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val r2 = max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

        awaitingBindingWidget?.let { w ->
            val binding = when {
                l2 > 0.5f -> "L2"
                r2 > 0.5f -> "R2"
                hatX < -0.5f -> "D-LEFT"
                hatX > 0.5f -> "D-RIGHT"
                hatY < -0.5f -> "D-UP"
                hatY > 0.5f -> "D-DOWN"
                else -> null
            }
            if (binding != null) {
                bindWidget(w, binding)
                awaitingBindingWidget = null
                return true
            }
        }

        if (mode == Mode.PLAY) {
            setButtonState("L2", l2 > 0.5f)
            setButtonState("R2", r2 > 0.5f)
            setButtonState("D-LEFT", hatX < -0.5f)
            setButtonState("D-RIGHT", hatX > 0.5f)
            setButtonState("D-UP", hatY < -0.5f)
            setButtonState("D-DOWN", hatY > 0.5f)
        }
        return true
    }

    private fun applyDeadzone(value: Float): Float =
        if (abs(value) < currentDeadzone) 0f else value

    // ---------- Sticks ----------

    private fun startStickLoops() {
        leftStickJob?.cancel()
        rightStickJob?.cancel()

        leftStickJob = serviceScope.launch {
            while (isActive) {
                updateLeftStick()
                delay(16)
            }
        }
        rightStickJob = serviceScope.launch {
            while (isActive) {
                updateRightStick()
            }
        }
    }

    private fun updateLeftStick() {
        if (mode != Mode.PLAY) return
        val widget = widgets.firstOrNull { it.config.type == WidgetType.LEFT_STICK } ?: return

        val lx = gamepadLeftX.value
        val ly = gamepadLeftY.value

        if (lx != 0f || ly != 0f) {
            val radius = dp(56).toFloat()
            val px = widget.config.x + lx * radius
            val py = widget.config.y + ly * radius

            if (!leftStickActive) {
                inputService?.pointerDown(widget.pointerId, px, py)
                activePointerIds.add(widget.pointerId)
                leftStickActive = true
            } else {
                inputService?.pointerMove(widget.pointerId, px, py)
            }
        } else if (leftStickActive) {
            inputService?.pointerUp(widget.pointerId)
            activePointerIds.remove(widget.pointerId)
            leftStickActive = false
        }
    }

    private suspend fun updateRightStick() {
        if (mode != Mode.PLAY) { delay(16); return }
        val widget = widgets.firstOrNull { it.config.type == WidgetType.RIGHT_STICK }
        if (widget == null) { delay(16); return }
        val rx = gamepadRightX.value
        val ry = gamepadRightY.value
        if (rx == 0f && ry == 0f) { delay(16); return }

        performRightStickSwipe(widget, rx, ry)
    }

    private suspend fun performRightStickSwipe(widget: OverlayWidget, rx: Float, ry: Float) {
        val sensitivity = widget.config.sensitivity.toFloat()
        val dist = sensitivity * 25f
        val cx = widget.config.x.toFloat()
        val cy = widget.config.y.toFloat()

        val jitterX = ((Math.random() - 0.5) * 8.0).toFloat()
        val jitterY = ((Math.random() - 0.5) * 8.0).toFloat()

        val endX = cx + rx * dist + jitterX
        val endY = cy + ry * dist + jitterY

        inputService?.pointerDown(widget.pointerId, cx, cy)
        activePointerIds.add(widget.pointerId)

        try {
            val steps = 3
            val ctrl1X = cx + (endX - cx) * 0.33f
            val ctrl1Y = cy + (endY - cy) * 0.33f + ((Math.random() - 0.5) * 15.0).toFloat()
            val ctrl2X = cx + (endX - cx) * 0.66f
            val ctrl2Y = cy + (endY - cy) * 0.66f + ((Math.random() - 0.5) * 15.0).toFloat()

            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val mt = 1f - t
                val px = mt*mt*mt*cx + 3*mt*mt*t*ctrl1X + 3*mt*t*t*ctrl2X + t*t*t*endX
                val py = mt*mt*mt*cy + 3*mt*mt*t*ctrl1Y + 3*mt*t*t*ctrl2Y + t*t*t*endY
                inputService?.pointerMove(widget.pointerId, px, py)
                delay((4..10).random().toLong())
            }
        } finally {
            inputService?.pointerUp(widget.pointerId)
            activePointerIds.remove(widget.pointerId)
        }

        delay((5..15).random().toLong())
    }

    // ---------- Lifecycle ----------

    override fun onDestroy() {
        serviceScope.cancel()
        releaseAllActivePointers()
        removeSettingsPanel()
        removePanel()
        widgets.forEach { runCatching { windowManager.removeView(it.view) } }
        widgets.clear()
        menuButton?.let { runCatching { windowManager.removeView(it) } }
        keyCatcherView?.let { runCatching { windowManager.removeView(it) } }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        userServiceArgs?.let { runCatching { Shizuku.unbindUserService(it, serviceConnection, true) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- Helpers ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun circleDrawable(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(2), stroke)
        }

    private fun roundedRectDrawable(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(2), stroke)
        }

    private class RefFloat(var value: Float = 0f)

    companion object {
        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIFICATION_ID = 1
    }
}
