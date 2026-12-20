package app.lawnchair.animation

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.launcher3.BubbleTextView
import com.android.launcher3.CellLayout
import com.android.launcher3.Launcher
import com.android.launcher3.folder.FolderIcon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Angka animasi unlock. Sama dengan `cfg` di prototipe JS.
 */
object UnlockAnimConfig {
    /** Matikan seluruh animasi dengan false. */
    @JvmField var enabled = true

    /** Detik. Makin besar makin lambat dan kalem. */
    @JvmField var response = 0.70f

    /** Zoom awal (kali ukuran normal). */
    @JvmField var zoomDepth = 8.0f

    /** Pengali kedalaman pantulan ke dalam (khusus ikon corner). */
    @JvmField var bounceDepth = 1.05f

    /** Variasi acak kecil per ikon. */
    @JvmField var variance = 0.35f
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
    var txT = 0f
    var txB = 0f
    var kx = 0f

    var logScale = 1f
    var stiffness = 100f
    var damping = 0.5f
    var delayMs = 0L

    val holder = FloatValueHolder(0f)
    var anim: SpringAnimation? = null
    var starter: Runnable? = null
}

/**
 * Animasi unlock per ikon untuk layar utama Lawnchair.
 *
 * - Satu SpringAnimation per ikon/widget di halaman aktif.
 * - Peran ikon (widget, tengah, sisi, 4 corner) dihitung dari posisinya di layar.
 * - Zoom logaritmik dari tengah layar, tanpa fade in.
 * - Dock (hotseat dan kolom pencarian) naik dari bawah tanpa pantulan.
 *
 * Cara pakai: panggil [hide] saat layar mati dan [play] saat unlock.
 */
class UnlockZoomAnimator(private val launcher: Launcher) {

    private val slots = ArrayList<Slot>()
    private val dockViews = ArrayList<View>()
    private val clipState = LinkedHashMap<ViewGroup, Pair<Boolean, Boolean>>()

    private var px = 0f
    private var py = 0f
    private var generation = 0
    private var pending = 0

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

        val g = generation
        pending = slots.size + dockViews.size

        slots.forEach { m ->
            m.holder.value = 0f
            applyScale(m, 0f)
            // Tetap tak terlihat selama jeda, lalu langsung penuh (tanpa fade).
            m.view.alpha = 0f

            val a = SpringAnimation(m.holder)
            a.setSpring(
                SpringForce(1f)
                    .setStiffness(m.stiffness)
                    .setDampingRatio(m.damping),
            )
            a.setStartValue(0f)
            // Rentang nilai cuma 0..1, jadi ambang berhenti default (1) harus diperkecil.
            a.setMinimumVisibleChange(0.0005f)
            a.addUpdateListener { _, value, _ -> applyScale(m, value) }
            a.addEndListener { _, _, _, _ -> pieceDone(g) }
            m.anim = a

            val r = Runnable {
                m.view.alpha = 1f
                a.start()
            }
            m.starter = r
            m.view.postDelayed(r, m.delayMs)
        }

        val offset = dockOffset()
        dockViews.forEach { v ->
            v.animate().cancel()
            v.translationY = offset
            v.animate()
                .translationY(0f)
                .setStartDelay(DOCK_DELAY_MS)
                .setDuration(DOCK_DURATION_MS)
                .setInterpolator(DecelerateInterpolator(2f))
                .withEndAction { pieceDone(g) }
                .start()
        }

        // Pengaman: apa pun yang terjadi, kembalikan semuanya ke keadaan normal.
        dragLayer.postDelayed({
            if (g == generation) finishInternal()
        }, FAILSAFE_MS)
    }

    // ------------------------------------------------------------ internal

    private fun pieceDone(g: Int) {
        if (g != generation) return
        pending--
        if (pending <= 0) finishInternal()
    }

    /** Hentikan semua animasi dan kembalikan semua view ke keadaan normal. */
    private fun finishInternal() {
        generation++
        slots.forEach { m ->
            m.starter?.let { m.view.removeCallbacks(it) }
            m.starter = null
            m.anim?.cancel()
            m.anim = null
            m.view.scaleX = 1f
            m.view.scaleY = 1f
            m.view.translationX = 0f
            m.view.translationY = 0f
            m.view.alpha = 1f
        }
        dockViews.forEach {
            it.animate().cancel()
            it.translationY = 0f
        }
        clipState.forEach { (group, state) ->
            group.clipChildren = state.first
            group.clipToPadding = state.second
        }
        clipState.clear()
        slots.clear()
        dockViews.clear()
        pending = 0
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

    private fun normalize(list: List<Slot>, set: (Slot, Float) -> Unit) {
        if (list.isEmpty()) return
        val a = list.minOf { it.cx }
        val b = list.maxOf { it.cx }
        list.forEach { set(it, if (b > a) (it.cx - a) / (b - a) else 0f) }
    }

    /** Peran tiap ikon dihitung dari posisinya, bukan dari nomor baris/kolom. */
    private fun computeRoles() {
        val widgets = slots.filter { it.isWidget }
        val apps = slots.filter { !it.isWidget }

        if (widgets.isNotEmpty()) {
            val dp = launcher.deviceProfile
            val step = (dp.cellWidthPx + dp.cellLayoutBorderSpacePx.x).toFloat().coerceAtLeast(1f)
            val minX = widgets.minOf { it.x0 }
            widgets.forEach {
                it.role = Role.W
                it.kx = (it.x0 - minX) / step
            }
        }
        if (apps.isEmpty()) return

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
        normalize(apps.filter { it.isTop }) { s, v -> s.txT = v }
        normalize(apps.filter { it.isBottom }) { s, v -> s.txB = v }
    }

    private fun hash(i: Int, s: Int): Float {
        val q = sin(i * 127.1 + s * 311.7) * 43758.5453
        return ((q - floor(q)) * 2.0 - 1.0).toFloat()
    }

    /** Hitung pegas, jeda, dan zoom awal tiap ikon (sama dengan prepare() di prototipe JS). */
    private fun configure(w: Float, h: Float) {
        val resp = UnlockAnimConfig.response
        val zdv = UnlockAnimConfig.zoomDepth
        val dmBase = UnlockAnimConfig.bounceDepth
        val vv = UnlockAnimConfig.variance
        val pi = PI.toFloat()

        slots.forEachIndexed { n, m ->
            val d = min(
                1f,
                hypot((m.cx - px) / (w * 160f / 390f), (m.cy - py) / (h * 300f / 844f)),
            )
            val rnd = hash(n, 7)
            val sj = hash(n, 3)

            var dip = 0.10f
            var s0 = zdv * (1f + 0.10f * d)
            var rr = resp * 1.10f
            var dl = 0.05f
            var zmin = 0.62f

            when (m.role) {
                Role.W -> {
                    dip = 0.035f
                    s0 = zdv * 0.66f
                    rr = resp * 1.22f
                    dl = 0.06f * m.kx
                    zmin = 0.70f
                }
                Role.CTL, Role.CTR, Role.CBL, Role.CBR -> {
                    val top = m.role == Role.CTL || m.role == Role.CTR
                    val left = m.role == Role.CTL || m.role == Role.CBL
                    dip = (if (top) 0.17f else 0.14f) * dmBase
                    s0 = zdv * (1f + 0.22f * d + 0.04f * sj)
                    rr = resp * (if (top) 1.30f else 1.26f)
                    zmin = if (top) 0.50f else 0.54f
                    dl = if (top) 0.02f + 0.08f * m.txT else 0.04f + 0.08f * (1f - m.txB)
                    if (!left) dl += 0.02f
                }
                Role.SIDE -> {
                    dip = 0.12f + 0.05f * m.tH
                    s0 = zdv * (1f + 0.16f * d + 0.03f * sj)
                    rr = resp * 1.16f
                    dl = 0.02f + abs(rnd) * 0.05f + (1f - m.tH) * 0.04f
                    zmin = 0.58f
                }
                Role.MID -> {
                    dip = 0.085f
                    s0 = zdv * (1f + 0.08f * d)
                    rr = resp * 1.08f
                    dl = 0.05f + abs(rnd) * 0.03f
                    zmin = 0.68f
                }
            }

            rr *= (1f + rnd * vv * 0.06f)
            dl += abs(hash(n, 11)) * vv * 0.02f

            dip = dip.coerceIn(0.015f, 0.5f)
            val ls = ln(max(s0, 1.05f))
            val overshoot = (-ln(1f - dip) / ls).coerceIn(0.004f, 0.5f)
            val decay = -ln(overshoot)
            val zeta = (decay / sqrt(pi * pi + decay * decay)).coerceIn(zmin, 0.92f)
            val omega = 2f * pi / rr

            m.logScale = ls
            m.stiffness = omega * omega
            m.damping = zeta
            m.delayMs = (max(dl, 0f) * 1000f).toLong()
        }
    }

    private companion object {
        const val DOCK_DELAY_MS = 50L
        const val DOCK_DURATION_MS = 450L
        const val FAILSAFE_MS = 4000L
    }
}
