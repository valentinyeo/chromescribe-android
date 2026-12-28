package org.crolab.chromescribe

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.IBinder
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Screen for [ListenService]. Opening it loads the list and attaches to a running session. */
class ListenActivity : Activity() {

    private var service: ListenService? = null
    private var upNext: List<TranscriptMeta> = emptyList()

    private lateinit var heading: TextView
    private lateinit var channel: TextView
    private lateinit var status: TextView
    private lateinit var previous: ImageButton
    private lateinit var play: ImageButton
    private lateinit var next: ImageButton
    private lateinit var speed: Button
    private lateinit var upNextHeader: TextView
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<TranscriptMeta>

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val bound = (binder as ListenService.LocalBinder).service
            service = bound
            bound.listener = ::render
            if (bound.state.current == null) bound.load()
            render(bound.state)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ListenService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        service?.listener = null
        service = null
        unbindService(connection)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val now = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(8))
        }
        heading = text(20f, Color.WHITE).apply {
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        channel = text(14f, SECONDARY).apply { setPadding(0, dp(4), 0, 0) }
        status = text(13f, SECONDARY).apply {
            setPadding(0, dp(12), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        now.addView(heading)
        now.addView(channel)
        now.addView(status)
        root.addView(now)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(16))
        }
        speed = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { service?.cycleSpeed() }
        }
        previous = control(R.drawable.ic_previous, R.string.listen_previous, 12) {
            service?.dispatch(ListenEvent.Previous)
        }
        play = control(R.drawable.ic_play, R.string.listen_play, 16) { service?.playPause() }
        next = control(R.drawable.ic_next, R.string.listen_next, 12) { service?.dispatch(ListenEvent.Next) }
        controls.addView(speed, LinearLayout.LayoutParams(dp(64), dp(56)))
        controls.addView(previous, LinearLayout.LayoutParams(dp(64), dp(64)))
        controls.addView(play, LinearLayout.LayoutParams(dp(80), dp(80)))
        controls.addView(next, LinearLayout.LayoutParams(dp(64), dp(64)))
        controls.addView(View(this), LinearLayout.LayoutParams(dp(64), 1))
        root.addView(controls)

        upNextHeader = text(12f, SECONDARY).apply {
            text = getString(R.string.listen_up_next)
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        root.addView(upNextHeader)

        adapter = object : ArrayAdapter<TranscriptMeta>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                val item = getItem(position)
                row.findViewById<TextView>(android.R.id.text1).apply {
                    text = item?.title
                    textSize = 15f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                row.findViewById<TextView>(android.R.id.text2).apply {
                    text = item?.channel
                    setTextColor(SECONDARY)
                }
                row.minimumHeight = dp(56)
                return row
            }
        }
        list = ListView(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            upNext.getOrNull(position)?.let { service?.dispatch(ListenEvent.Jump(it.id)) }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    private fun render(s: ListenState) {
        val current = s.current
        heading.text = current?.title ?: getString(R.string.btn_listen)
        channel.text = current?.channel.orEmpty()
        status.text = listenStatus(this, s)

        val active = s.isActive
        play.setImageResource(if (active) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = getString(if (active) R.string.listen_pause else R.string.listen_play)
        enable(previous, s.index > 0 && s.items.isNotEmpty())
        enable(next, current != null)

        val label = speedLabel(service?.speed ?: 1f)
        speed.text = label
        speed.contentDescription = getString(R.string.listen_speed, label)

        val rest = s.items.drop(s.index + 1)
        if (rest != upNext) {
            upNext = rest
            adapter.clear()
            adapter.addAll(rest)
        }
        upNextHeader.visibility = if (rest.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun speedLabel(value: Float): String =
        (if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()) + "x"

    private fun enable(button: ImageButton, on: Boolean) {
        button.isEnabled = on
        button.alpha = if (on) 1f else 0.35f
    }

    private fun control(icon: Int, description: Int, inset: Int, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = getString(description)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setPadding(dp(inset), dp(inset), dp(inset), dp(inset))
        val ripple = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
        setBackgroundResource(ripple.resourceId)
        setOnClickListener { onClick() }
    }

    private fun text(size: Float, color: Int) = TextView(this).apply {
        textSize = size
        setTextColor(color)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        val SECONDARY = Color.parseColor("#B0B0B0")
    }
}
