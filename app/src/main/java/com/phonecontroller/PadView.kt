package com.phonecontroller

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// Ek control (button / stick / dpad). x, y, size screen ke hisaab se fraction mein hain.
class Ctl(
    val id: String,
    val kind: Int,
    val dx: Float,      // default x
    val dy: Float,      // default y
    val ds: Float,      // default size
    val label: String,
    val color: Int
) {
    var x = dx
    var y = dy
    var size = ds
    var pid = -1        // kaun si ungli dabi hai (-1 = koi nahi)
    var ox = 0f         // stick ka offset
    var oy = 0f
    var dirs = 0        // dpad: 1 up, 2 down, 4 left, 8 right
}

class PadView(ctx: Context) : View(ctx) {

    companion object {
        const val PORT = 8765
        const val K_BTN = 0
        const val K_WIDE = 1
        const val K_STICK = 2
        const val K_DPAD = 3
    }

    private val prefs: SharedPreferences = ctx.getSharedPreferences("pad", Context.MODE_PRIVATE)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private val gray = 0xFF5F6B76.toInt()
    private val green = 0xFF43A047.toInt()
    private val red = 0xFFE53935.toInt()
    private val blue = 0xFF1E88E5.toInt()
    private val yellow = 0xFFFDD835.toInt()

    private val bits = mapOf(
        "A" to 0, "B" to 1, "X" to 2, "Y" to 3,
        "LB" to 4, "RB" to 5, "START" to 6, "BACK" to 7,
        "L3" to 8, "R3" to 9
    )

    private val ctls = listOf(
        Ctl("LT", K_WIDE, 0.08f, 0.09f, 0.13f, "LT", gray),
        Ctl("LB", K_WIDE, 0.08f, 0.24f, 0.13f, "LB", gray),
        Ctl("RT", K_WIDE, 0.92f, 0.09f, 0.13f, "RT", gray),
        Ctl("RB", K_WIDE, 0.92f, 0.24f, 0.13f, "RB", gray),
        Ctl("BACK", K_WIDE, 0.40f, 0.20f, 0.11f, "BACK", gray),
        Ctl("START", K_WIDE, 0.60f, 0.20f, 0.11f, "START", gray),
        Ctl("LS", K_STICK, 0.16f, 0.66f, 0.40f, "", gray),
        Ctl("DPAD", K_DPAD, 0.38f, 0.74f, 0.32f, "", gray),
        Ctl("RS", K_STICK, 0.62f, 0.72f, 0.34f, "", gray),
        Ctl("L3", K_BTN, 0.06f, 0.42f, 0.10f, "L3", gray),
        Ctl("R3", K_BTN, 0.74f, 0.45f, 0.10f, "R3", gray),
        Ctl("Y", K_BTN, 0.85f, 0.46f, 0.16f, "Y", yellow),
        Ctl("X", K_BTN, 0.765f, 0.64f, 0.16f, "X", blue),
        Ctl("B", K_BTN, 0.935f, 0.64f, 0.16f, "B", red),
        Ctl("A", K_BTN, 0.85f, 0.82f, 0.16f, "A", green)
    )

    // edit mode
    private var editMode = false
    private var selected: Ctl? = null
    private var editPid = -1
    private var lastX = 0f
    private var lastY = 0f

    // upar wale buttons
    private val menuRect = RectF()
    private val minusRect = RectF()
    private val plusRect = RectF()
    private val doneRect = RectF()

    // bhejne wala thread
    @Volatile
    private var running = false
    private var sender: Thread? = null

    init {
        loadLayout()
    }

    // ---------------------------------------------------------------- layout save/load

    private fun loadLayout() {
        for (c in ctls) {
            c.x = prefs.getFloat("x_" + c.id, c.dx)
            c.y = prefs.getFloat("y_" + c.id, c.dy)
            c.size = prefs.getFloat("s_" + c.id, c.ds)
        }
    }

    private fun saveLayout() {
        val ed = prefs.edit()
        for (c in ctls) {
            ed.putFloat("x_" + c.id, c.x)
            ed.putFloat("y_" + c.id, c.y)
            ed.putFloat("s_" + c.id, c.size)
        }
        ed.apply()
    }

    private fun resetLayout() {
        val ed = prefs.edit()
        for (c in ctls) {
            c.x = c.dx
            c.y = c.dy
            c.size = c.ds
            ed.remove("x_" + c.id)
            ed.remove("y_" + c.id)
            ed.remove("s_" + c.id)
        }
        ed.apply()
    }

    // ---------------------------------------------------------------- menu

    private fun showMenu() {
        val items = arrayOf("PC ka IP badlo", "Layout badlo (edit)", "Layout reset karo", "Cancel")
        AlertDialog.Builder(context)
            .setTitle("Menu")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> askIp()
                    1 -> {
                        editMode = true
                        selected = null
                        invalidate()
                    }
                    2 -> {
                        resetLayout()
                        invalidate()
                    }
                }
            }
            .show()
    }

    private fun askIp() {
        val et = EditText(context)
        et.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        et.setText(prefs.getString("ip", "192.168.") ?: "192.168.")
        AlertDialog.Builder(context)
            .setTitle("PC ka IP address")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("ip", et.text.toString().trim()).apply()
                invalidate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val ip = prefs.getString("ip", "") ?: ""
        if (ip.isEmpty()) post { askIp() }
    }

    override fun onDetachedFromWindow() {
        stopSending()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val d = resources.displayMetrics.density
        val bw = 64f * d
        val bh = 34f * d
        val top = 6f * d
        val cx = w / 2f
        menuRect.set(cx - bw / 2f, top, cx + bw / 2f, top + bh)
        minusRect.set(cx - bw * 1.7f, top, cx - bw * 0.7f, top + bh)
        plusRect.set(cx - bw * 0.5f, top, cx + bw * 0.5f, top + bh)
        doneRect.set(cx + bw * 0.7f, top, cx + bw * 1.7f, top + bh)
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF101418.toInt())
        val w = width.toFloat()
        val h = height.toFloat()
        for (c in ctls) drawCtl(canvas, c, w, h)
        drawTopBar(canvas)
    }

    private fun setFill(color: Int, alpha: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = alpha
    }

    private fun drawLabel(
        cv: Canvas, s: String, cx: Float, cy: Float, size: Float,
        align: Paint.Align = Paint.Align.CENTER, color: Int = Color.WHITE
    ) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = 255
        paint.textSize = size
        paint.textAlign = align
        paint.isFakeBoldText = true
        cv.drawText(s, cx, cy - (paint.descent() + paint.ascent()) / 2f, paint)
        paint.isFakeBoldText = false
    }

    private fun drawBox(cv: Canvas, r: RectF, s: String) {
        setFill(0xFF2A323A.toInt(), 255)
        cv.drawRoundRect(r, 14f, 14f, paint)
        drawLabel(cv, s, r.centerX(), r.centerY(), r.height() * 0.45f)
    }

    private fun drawTopBar(cv: Canvas) {
        val d = resources.displayMetrics.density
        if (editMode) {
            drawBox(cv, minusRect, "-")
            drawBox(cv, plusRect, "+")
            drawBox(cv, doneRect, "Done")
            val s = selected
            val msg = if (s == null) "Button ko kheench kar hilao" else "Chuna: " + s.id + "  (+ / - se size)"
            drawLabel(cv, msg, 12f * d, minusRect.centerY(), 13f * d, Paint.Align.LEFT, Color.YELLOW)
        } else {
            drawBox(cv, menuRect, "MENU")
            val ip = prefs.getString("ip", "") ?: ""
            val msg = if (ip.isEmpty()) "Pehle MENU dabao aur PC ka IP daalo" else "PC: " + ip
            drawLabel(
                cv, msg, menuRect.right + 12f * d, menuRect.centerY(), 13f * d,
                Paint.Align.LEFT, 0xFFB0BAC4.toInt()
            )
        }
    }

    private fun drawCtl(cv: Canvas, c: Ctl, w: Float, h: Float) {
        val cx = c.x * w
        val cy = c.y * h
        val r = c.size * h / 2f
        val on = c.pid != -1
        when (c.kind) {
            K_BTN -> {
                setFill(c.color, if (on) 255 else 160)
                cv.drawCircle(cx, cy, r, paint)
                drawLabel(cv, c.label, cx, cy, r * 0.95f)
            }
            K_WIDE -> {
                setFill(c.color, if (on) 255 else 160)
                rect.set(cx - r * 1.8f, cy - r * 0.8f, cx + r * 1.8f, cy + r * 0.8f)
                cv.drawRoundRect(rect, r * 0.4f, r * 0.4f, paint)
                drawLabel(cv, c.label, cx, cy, r * 0.8f)
            }
            K_STICK -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = r * 0.06f
                paint.color = gray
                paint.alpha = 200
                cv.drawCircle(cx, cy, r, paint)
                setFill(gray, if (on) 255 else 140)
                cv.drawCircle(cx + c.ox * r * 0.6f, cy + c.oy * r * 0.6f, r * 0.4f, paint)
            }
            K_DPAD -> {
                val aw = r * 0.32f
                for (i in 0 until 4) {
                    val pressed = (c.dirs and (1 shl i)) != 0
                    setFill(if (pressed) Color.WHITE else gray, if (pressed) 255 else 170)
                    when (i) {
                        0 -> rect.set(cx - aw, cy - r, cx + aw, cy - r * 0.1f)
                        1 -> rect.set(cx - aw, cy + r * 0.1f, cx + aw, cy + r)
                        2 -> rect.set(cx - r, cy - aw, cx - r * 0.1f, cy + aw)
                        else -> rect.set(cx + r * 0.1f, cy - aw, cx + r, cy + aw)
                    }
                    cv.drawRoundRect(rect, aw * 0.4f, aw * 0.4f, paint)
                }
                setFill(gray, 170)
                rect.set(cx - aw, cy - aw, cx + aw, cy + aw)
                cv.drawRect(rect, paint)
            }
        }
        if (editMode && c === selected) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4f
            paint.color = Color.YELLOW
            paint.alpha = 255
            cv.drawCircle(cx, cy, r * 1.2f, paint)
        }
    }

    // ---------------------------------------------------------------- touch

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                onDown(e.getPointerId(i), e.getX(i), e.getY(i), w, h)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) {
                    onMove(e.getPointerId(i), e.getX(i), e.getY(i), w, h)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                onUp(e.getPointerId(e.actionIndex))
            }
            MotionEvent.ACTION_CANCEL -> {
                for (c in ctls) releaseCtl(c)
                editPid = -1
            }
        }
        invalidate()
        return true
    }

    private fun isHit(c: Ctl, x: Float, y: Float, w: Float, h: Float): Boolean {
        val cx = c.x * w
        val cy = c.y * h
        return if (c.kind == K_WIDE) {
            abs(x - cx) <= c.size * h * 0.9f && abs(y - cy) <= c.size * h * 0.5f
        } else {
            hypot(x - cx, y - cy) <= c.size * h / 2f * 1.1f
        }
    }

    private fun findCtl(x: Float, y: Float, w: Float, h: Float): Ctl? {
        for (i in ctls.indices.reversed()) {
            if (isHit(ctls[i], x, y, w, h)) return ctls[i]
        }
        return null
    }

    private fun applyTouch(c: Ctl, x: Float, y: Float, w: Float, h: Float) {
        val cx = c.x * w
        val cy = c.y * h
        val r = c.size * h / 2f
        if (c.kind == K_STICK) {
            var nx = (x - cx) / (r * 0.8f)
            var ny = (y - cy) / (r * 0.8f)
            val len = hypot(nx, ny)
            if (len > 1f) {
                nx /= len
                ny /= len
            }
            c.ox = nx
            c.oy = ny
        } else if (c.kind == K_DPAD) {
            val ddx = x - cx
            val ddy = y - cy
            val t = r * 0.22f
            var d = 0
            if (abs(ddy) > t && abs(ddy) >= abs(ddx) * 0.45f) d = d or (if (ddy < 0f) 1 else 2)
            if (abs(ddx) > t && abs(ddx) >= abs(ddy) * 0.45f) d = d or (if (ddx < 0f) 4 else 8)
            c.dirs = d
        }
    }

    private fun releaseCtl(c: Ctl) {
        c.pid = -1
        c.ox = 0f
        c.oy = 0f
        c.dirs = 0
    }

    private fun onDown(pid: Int, x: Float, y: Float, w: Float, h: Float) {
        if (editMode) {
            if (minusRect.contains(x, y)) {
                val s = selected
                if (s != null) s.size = max(0.07f, s.size - 0.015f)
                return
            }
            if (plusRect.contains(x, y)) {
                val s = selected
                if (s != null) s.size = min(0.70f, s.size + 0.015f)
                return
            }
            if (doneRect.contains(x, y)) {
                editMode = false
                selected = null
                saveLayout()
                return
            }
            val c = findCtl(x, y, w, h)
            if (c != null) {
                selected = c
                editPid = pid
                lastX = x
                lastY = y
            }
            return
        }
        if (menuRect.contains(x, y)) {
            showMenu()
            return
        }
        val c = findCtl(x, y, w, h) ?: return
        c.pid = pid
        applyTouch(c, x, y, w, h)
    }

    private fun onMove(pid: Int, x: Float, y: Float, w: Float, h: Float) {
        if (editMode) {
            val s = selected
            if (s != null && pid == editPid) {
                s.x = (s.x + (x - lastX) / w).coerceIn(0.02f, 0.98f)
                s.y = (s.y + (y - lastY) / h).coerceIn(0.05f, 0.98f)
                lastX = x
                lastY = y
            }
            return
        }
        for (c in ctls) {
            if (c.pid == pid) {
                applyTouch(c, x, y, w, h)
                break
            }
        }
    }

    private fun onUp(pid: Int) {
        if (editMode) {
            if (pid == editPid) editPid = -1
            return
        }
        for (c in ctls) {
            if (c.pid == pid) {
                releaseCtl(c)
                break
            }
        }
    }

    // ---------------------------------------------------------------- PC ko bhejna (UDP)

    private fun f(v: Float): String = String.format(Locale.US, "%.3f", v)

    private fun packet(): String {
        var mask = 0
        var lx = 0f
        var ly = 0f
        var rx = 0f
        var ry = 0f
        var lt = 0
        var rt = 0
        for (c in ctls) {
            val on = c.pid != -1
            when (c.id) {
                "LS" -> {
                    lx = c.ox
                    ly = -c.oy
                }
                "RS" -> {
                    rx = c.ox
                    ry = -c.oy
                }
                "DPAD" -> mask = mask or (c.dirs shl 10)
                "LT" -> if (on) lt = 1
                "RT" -> if (on) rt = 1
                else -> {
                    val bit = bits[c.id]
                    if (on && bit != null) mask = mask or (1 shl bit)
                }
            }
        }
        return "P," + mask + "," + f(lx) + "," + f(ly) + "," + f(rx) + "," + f(ry) + "," + lt + "," + rt
    }

    fun startSending() {
        if (running) return
        running = true
        val t = Thread {
            var socket: DatagramSocket? = null
            try {
                val sock = DatagramSocket()
                socket = sock
                var lastPkt = ""
                var lastTime = 0L
                var addr: InetAddress? = null
                var addrIp = ""
                while (running) {
                    val ip = (prefs.getString("ip", "") ?: "").trim()
                    if (ip.isEmpty()) {
                        Thread.sleep(300)
                        continue
                    }
                    if (ip != addrIp) {
                        addr = try {
                            InetAddress.getByName(ip)
                        } catch (e: Exception) {
                            null
                        }
                        addrIp = ip
                    }
                    val a = addr
                    if (a != null) {
                        val pkt = packet()
                        val now = System.currentTimeMillis()
                        if (pkt != lastPkt || now - lastTime > 100) {
                            try {
                                val data = pkt.toByteArray()
                                sock.send(DatagramPacket(data, data.size, a, PORT))
                                lastPkt = pkt
                                lastTime = now
                            } catch (e: Exception) {
                                Thread.sleep(200)
                            }
                        }
                    }
                    Thread.sleep(8)
                }
            } catch (e: Exception) {
                // thread band ho gaya
            } finally {
                socket?.close()
                running = false
            }
        }
        sender = t
        t.start()
    }

    fun stopSending() {
        running = false
        sender = null
    }
}
