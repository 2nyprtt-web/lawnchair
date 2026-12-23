package app.lawnchair.animation

import android.graphics.Rect
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import com.android.launcher3.BubbleTextView
import com.android.launcher3.CellLayout
import com.android.launcher3.Launcher
import com.android.launcher3.folder.FolderIcon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Angka animasi unlock. Sama dengan `finalCfg` di prototipe JS (versi baru).
 */
object UnlockAnimConfig {
    /** Matikan seluruh animasi dengan false. */
    @JvmField var enabled = true

    /** Detik. Makin besar makin lambat dan kalem. */
    @JvmField var response = 0.75f

    /** Zoom awal (kali ukuran normal). */
    @JvmField var zoomDepth = 14.0f

    /** Pengali kedalaman pantulan ke dalam. */
    @JvmField var bounceDepth = 1.0f

    /** Pengali redaman minimum. Makin kecil makin bouncy. */
    @JvmField var bouncyBoost = 0.30f

    /** Jeda antar baris (detik): baris bawah duluan, atas belakangan. */
    @JvmField var rowDelay = 0.26f

    /** Jeda antar kolom (detik). */
    @JvmField var colDelay = 0.0f

    /** Variasi acak kecil per ikon. */
    @JvmField var variance = 1.0f

    /** Pelunak zoom (0..1). */
    @JvmField var zoomSoftness = 0.60f

    /** Lama fade in singkat (detik). */
    @JvmField var fadeIn = 0.12f

    /** Kecepatan unlock 0..1.25. 1.0 = preset FINAL, kecil = kalem, besar = super. */
    @JvmField var velocity = 1.0f
}

private enum class Role { MID, SIDE, CTL, CTR, CBL, CBR, W }

private class Slot(val view: View, val isWidget: Boolean) {
    var x0 = 0f
    var y0 = 0f
    var x1 = 0f
    var y1 = 0f
    val cx: Float get() = (x0 + x1) / 2f
    val cy: Float get() = (y0 + y1) / 2f

    var role = Role.MID
    var isTop = false
    var isBottom = false
    var tH = 0.5f
    var tX = 0.5f

    var logScale = 1f
    var omega = 1f
    var zeta = 0.5f
    var delay = 0f
    var endTime = 0f
}

/**
 * Animasi unlock per ikon untuk layar utama Lawnchair.
 *
 * - Satu loop Choreographer untuk semua ikon (bukan satu animator per ikon), jadi mulus.
 * - Pegas dihitung dengan rumus tertutup dari waktu frame, jadi tidak tergantung jumlah frame.
 * - Peran ikon (widget, tengah, sisi, 4 corner) dihitung dari posisinya di layar.
 * - Zoom logaritmik dari tengah layar dengan fade in singkat.
 * - Dock (hotseat dan kolom pencarian) naik dari bawah tanpa pantulan.
 *
 * Cara pakai: panggil [hide] saat layar mati dan [play] saat unlock.
 */
class UnlockZoomAnimator(private val launcher: Launcher) {

    private val slots = ArrayList<Slot>()
    private val dockViews = ArrayList<View>()
    private val clipState = LinkedHashMap<ViewGroup, Pair<Boolean, Boolean>>()
    private val choreographer = Choreographer.getInstance()

    private var px = 0f
    private var py = 0f
    private var dockFrom = 0f
    private var totalTime = 0f
    private var startNanos = 0L
    private var running = false
    private var generation = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (startNanos == 0L) startNanos = frameTimeNanos
            val t = (frameTimeNanos - startNanos) / 1_000_000_000f
            render(t)
            if (t >= totalTime) {
                finishInternal()
            } else {
                choreographer.postFrameCallback(this)
            }
        }
    }

    /** True kalau isi layar utama sedang disembunyikan menunggu animasi unlock. */
    var hidden = false
        private set

    /** Sembunyikan isi layar utama (dipanggil saat layar mati). */
    fun hide() {
        finishInternal()
        if (!UnlockAnimConfig.enabled) return
        val grid = collectGrid()
        val dock = collectDock()
        if (grid.isEmpty() && dock.isEmpty()) return
        slots.addAll(grid)
        dockViews.addAll(dock)
        slots.forEach { it.view.alpha = 0f }
        val offset = dockOffset()
        dockViews.forEach { it.translationY = offset }
        hidden = true
    }

    /** Kembalikan semuanya ke tampilan normal tanpa animasi. */
    fun restore() {
        finishInternal()
    }

    /** Putar animasi unlock. */
    fun play() {
        finishInternal()
        hidden = false
        if (!UnlockAnimConfig.enabled) return

        val dragLayer = launcher.dragLayer ?: return
        if (dragLayer.width == 0 || dragLayer.height == 0) return

        val grid = collectGrid()
        val dock = collectDock()
        if (grid.isEmpty() && dock.isEmpty()) return
        slots.addAll(grid)
        dockViews.addAll(dock)

        px = dragLayer.width / 2f
        py = dragLayer.height / 2f

        measure()
        computeRoles()
        configure(dragLayer.width.toFloat(), dragLayer.height.toFloat())
        unclip()

        dockFrom = dockOffset()
        totalTime = max(
            slots.maxOfOrNull { it.endTime } ?: 0f,
            if (dockViews.isEmpty()) 0f else (DOCK_DELAY_S + DOCK_DURATION_S),
        ) + 0.05f

        // Keadaan awal dipasang sebelum frame pertama supaya tidak ada kedipan.
        render(0f)

        val g = generation
        running = true
        startNanos = 0L
        choreographer.postFrameCallback(frameCallback)

        // Pengaman: apa pun yang terjadi, kembalikan semuanya ke keadaan normal.
        dragLayer.postDelayed({
            if (g == generation) finishInternal()
        }, FAILSAFE_MS)
    }

    // ------------------------------------------------------------ internal

    private fun render(t: Float) {
        val fade = max(UnlockAnimConfig.fadeIn, 0.001f)
        for (m in slots) {
            val tt = t - m.delay
            if (tt <= 0f) {
                // Belum mulai: tetap tak terlihat.
                m.view.alpha = 0f
                applyScale(m, 0f)
                continue
            }
            val x = if (t >= m.endTime) 1f else springValue(m, tt)
            applyScale(m, x)
            m.view.alpha = (tt / fade).coerceIn(0f, 1f)
        }
        if (dockViews.isNotEmpty()) {
            val p = ((t - DOCK_DELAY_S) / DOCK_DURATION_S).coerceIn(0f, 1f)
            val q = 1f - p
            val eased = 1f - q * q * q * q
            val ty = dockFrom * (1f - eased)
            dockViews.forEach { it.translationY = ty }
        }
    }

    /** Pegas teredam kurang (zeta < 1) dari x(0)=0, v(0)=0 menuju 1. Rumus tertutup. */
    private fun springValue(m: Slot, t: Float): Float {
        val z = m.zeta
        val w = m.omega
        val wd = w * sqrt(1f - z * z)
        val e = exp(-z * w * t)
        return 1f - e * (cos(wd * t) + (z * w / wd) * sin(wd * t))
    }

    /** Hentikan semua animasi dan kembalikan semua view ke keadaan normal. */
    private fun finishInternal() {
        generation++
        running = false
        choreographer.removeFrameCallback(frameCallback)
        slots.forEach { m ->
            m.view.scaleX = 1f
            m.view.scaleY = 1f
            m.view.translationX = 0f
            m.view.translationY = 0f
            m.view.alpha = 1f
        }
        dockViews.forEach { it.translationY = 0f }
        clipState.forEach { (group, state) ->
            group.clipChildren = state.first
            group.clipToPadding = state.second
        }
        clipState.clear()
        slots.clear()
        dockViews.clear()
        hidden = false
    }

    private fun collectGrid(): List<Slot> {
        val ws = launcher.workspace ?: return emptyList()
        val page = ws.getChildAt(ws.currentPage) as? CellLayout ?: return emptyList()
        val container = page.shortcutsAndWidgets
        val out = ArrayList<Slot>()
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v.visibility != View.VISIBLE || v.width == 0 || v.height == 0) continue
            out.add(Slot(v, !(v is BubbleTextView || v is FolderIcon)))
        }
        return out
    }

    private fun collectDock(): List<View> {
        val hs = launcher.hotseat ?: return emptyList()
        val out = ArrayList<View>()
        val container = hs.shortcutsAndWidgets
        if (container != null) {
            for (i in 0 until container.childCount) {
                val v = container.getChildAt(i)
                if (v.visibility == View.VISIBLE) out.add(v)
            }
        }
        val qsb = hs.qsb
        if (qsb != null && qsb.visibility == View.VISIBLE) out.add(qsb)
        return out
    }

    /** Jarak dari posisi dock ke bawah layar. */
    private fun dockOffset(): Float {
        val dragLayer = launcher.dragLayer ?: return 0f
        val hs = launcher.hotseat ?: return 0f
        val r = Rect()
        dragLayer.getDescendantRectRelativeToSelf(hs, r)
        return max(dragLayer.height - r.top, r.height()).toFloat() + 8f
    }

    /** Matikan pemotongan di semua induk supaya ikon yang membesar tidak terpotong. */
    private fun unclip() {
        val dragLayer = launcher.dragLayer ?: return
        val all = ArrayList<View>()
        slots.forEach { all.add(it.view) }
        all.addAll(dockViews)
        for (v in all) {
            var p = v.parent
            while (p is ViewGroup) {
                if (!clipState.containsKey(p)) {
                    clipState[p] = Pair(p.clipChildren, p.clipToPadding)
                    p.clipChildren = false
                    p.clipToPadding = false
                }
                if (p === dragLayer) break
                p = p.parent
            }
        }
    }

    private fun measure() {
        val dragLayer = launcher.dragLayer ?: return
        val r = Rect()
        slots.forEach { m ->
            dragLayer.getDescendantRectRelativeToSelf(m.view, r)
            m.x0 = r.left.toFloat()
            m.y0 = r.top.toFloat()
            m.x1 = r.right.toFloat()
            m.y1 = r.bottom.toFloat()
        }
    }

    private fun applyScale(m: Slot, x: Float) {
        val sc = exp(m.logScale * (1f - x))
        m.view.scaleX = sc
        m.view.scaleY = sc
        m.view.translationX = (m.cx - px) * (sc - 1f)
        m.view.translationY = (m.cy - py) * (sc - 1f)
    }

    /** Peran tiap ikon dihitung dari posisinya, bukan dari nomor baris/kolom. */
    private fun computeRoles() {
        if (slots.isEmpty()) return
        val widgets = slots.filter { it.isWidget }
        val apps = slots.filter { !it.isWidget }

        // Tinggi relatif (0 = paling bawah, 1 = paling atas) terhadap seluruh isi grid.
        val gy0 = slots.minOf { it.y0 }
        val gy1 = slots.maxOf { it.y1 }
        val gh = gy1 - gy0
        slots.forEach {
            it.tH = if (gh > 1f) ((gy1 - it.cy) / gh).coerceIn(0f, 1f) else 0.5f
        }
        widgets.forEach { it.role = Role.W }

        if (apps.isNotEmpty()) {
            val ax0 = apps.minOf { it.x0 }
            val ax1 = apps.maxOf { it.x1 }
            val ay0 = apps.minOf { it.y0 }
            val ay1 = apps.maxOf { it.y1 }
            val ex = ax1 - ax0 > 1f
            val ey = ay1 - ay0 > 1f

            apps.forEach {
                val l = ex && it.x0 <= ax0 + 1f
                val r = ex && it.x1 >= ax1 - 1f
                it.isTop = ey && it.y0 <= ay0 + 1f
                it.isBottom = ey && it.y1 >= ay1 - 1f
                it.tH = if (ey) ((ay1 - it.cy) / (ay1 - ay0)).coerceIn(0f, 1f) else 0.5f
                val edge = l || r
                val corner = edge && (it.isTop || it.isBottom)
                it.role = when {
                    corner && it.isTop -> if (l) Role.CTL else Role.CTR
                    corner -> if (l) Role.CBL else Role.CBR
                    edge -> Role.SIDE
                    else -> Role.MID
                }
            }
            val minC = apps.minOf { it.cx }
            val maxC = apps.maxOf { it.cx }
            apps.forEach { it.tX = if (maxC > minC) (it.cx - minC) / (maxC - minC) else 0f }
        }
    }

    private fun hash(i: Int, s: Int): Float {
        val q = sin(i * 127.1 + s * 311.7) * 43758.5453
        return ((q - floor(q)) * 2.0 - 1.0).toFloat()
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Hitung pegas, jeda, dan zoom awal tiap ikon (sama dengan prepare() di prototipe JS). */
    private fun configure(w: Float, h: Float) {
        val c = UnlockAnimConfig
        val vel = c.velocity.coerceIn(0f, 1.25f)

        // Preset calm / final / super, diinterpolasi menurut kecepatan unlock.
        var resp = c.response
        var zdv = c.zoomDepth
        var dmBase = c.bounceDepth
        var boost = c.bouncyBoost
        if (vel <= 1f) {
            resp = lerp(0.82f, resp, vel)
            zdv = lerp(6f, zdv, vel)
            dmBase = lerp(0.85f, dmBase, vel)
            boost = lerp(1.05f, boost, vel)
        } else {
            val t = (vel - 1f) / 0.25f
            resp = lerp(resp, 0.68f, t)
            zdv = lerp(zdv, 18f, t)
            dmBase = lerp(dmBase, 1.18f, t)
            boost = lerp(boost, 0.16f, t)
        }
        val zScale = 1f - 0.35f * vel
        val dipScale = 1f + 0.35f * vel
        val vv = c.variance
        val rowD = c.rowDelay
        val colD = c.colDelay
        val pi = PI.toFloat()

        slots.forEachIndexed { n, m ->
            val d = min(
                1f,
                hypot((m.cx - px) / (w * 160f / 390f), (m.cy - py) / (h * 300f / 844f)),
            )
            val rnd = hash(n, 7)
            val sj = hash(n, 3)
            val tV = if (m.isTop) 1f else if (m.isBottom) 0f else m.tH
            val tX = m.tX

            var dip: Float
            var s0: Float
            var rr: Float
            var dl: Float
            var zmin: Float

            when (m.role) {
                Role.W -> {
                    dip = 0.035f
                    s0 = zdv * 0.66f
                    rr = resp * 1.18f
                    dl = 0.04f + rowD * tV
                    zmin = 0.70f
                }
                Role.CTL, Role.CTR -> {
                    dip = (0.16f + 0.04f * tV) * dmBase
                    s0 = zdv * (1f + 0.22f * d + 0.04f * sj)
                    rr = resp * 1.34f
                    dl = 0.04f + rowD * tV + colD * tX + (if (m.role == Role.CTR) 0.02f else 0f)
                    zmin = 0.50f
                }
                Role.CBL, Role.CBR -> {
                    dip = 0.11f * dmBase
                    s0 = zdv * (1f + 0.18f * d + 0.03f * sj)
                    rr = resp * 1.16f
                    dl = 0.015f + rowD * tV + colD * tX + (if (m.role == Role.CBR) 0.02f else 0f)
                    zmin = 0.60f
                }
                Role.SIDE -> {
                    dip = (0.09f + 0.07f * tV) * dmBase
                    s0 = zdv * (1f + 0.16f * d + 0.03f * sj)
                    rr = resp * (1.10f + 0.12f * tV)
                    dl = 0.015f + rowD * tV + colD * tX + abs(rnd) * 0.03f
                    zmin = 0.62f - 0.06f * tV
                }
                Role.MID -> {
                    dip = (0.075f + 0.05f * tV) * dmBase
                    s0 = zdv * (1f + 0.08f * d)
                    rr = resp * (1.06f + 0.08f * tV)
                    dl = 0.02f + rowD * tV + colD * tX + abs(rnd) * 0.025f
                    zmin = 0.70f - 0.05f * tV
                }
            }

            zmin *= boost
            zmin = (zmin * zScale).coerceIn(0.10f, 0.95f)
            dip = (dip * dipScale).coerceIn(0.015f, 0.65f)

            rr *= (1f + rnd * vv * 0.06f)
            dl += abs(hash(n, 11)) * vv * 0.02f

            val ls = ln(max(s0, 1.05f)) * c.zoomSoftness
            val overshoot = (-ln(1f - dip) / ls).coerceIn(0.004f, 0.5f)
            val decay = -ln(overshoot)
            val zeta = (decay / sqrt(pi * pi + decay * decay)).coerceIn(zmin, 0.92f)
            val omega = 2f * pi / rr

            m.logScale = ls
            m.omega = omega
            m.zeta = zeta
            m.delay = max(dl, 0f)
            // Waktu sampai amplitudo sisa < 0.1% (lalu dikunci ke 1 supaya tak ada sisa getar).
            val settle = ln(1000f / sqrt(1f - zeta * zeta)) / (zeta * omega)
            m.endTime = m.delay + settle
        }
    }

    private companion object {
        const val DOCK_DELAY_S = 0.05f
        const val DOCK_DURATION_S = 0.45f
        const val FAILSAFE_MS = 6000L
    }
}
