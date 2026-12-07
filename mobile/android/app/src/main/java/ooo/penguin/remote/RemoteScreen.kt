package ooo.penguin.remote

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import kotlin.math.ceil

internal class RemoteScreen(
    private val activity: Activity,
    private val webView: WebView,
) {
    private val root = column()
    private val bar = FrameLayout(activity).apply {
        minimumHeight = dp(52)
    }
    private val body = FrameLayout(activity)
    private val overlay = FrameLayout(activity)

    init {
        root.setBackgroundColor(activity.getColor(R.color.penguin_canvas))
        bar.setBackgroundColor(activity.getColor(R.color.penguin_surface))
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))
        body.addView(webView, FrameLayout.LayoutParams(MATCH, MATCH))
        body.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))

        if (android.os.Build.VERSION.SDK_INT >= 30) {
            activity.window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bounds = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                view.setPadding(bounds.left, bounds.top, bounds.right, bounds.bottom)
                insets
            }
        } else {
            @Suppress("DEPRECATION")
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        activity.setContentView(root)
    }

    fun signIn(message: Int?, action: () -> Unit) {
        val title = heading(R.string.app_name, prominent = true).apply { gravity = Gravity.CENTER }
        val tagline = label(R.string.tagline).apply { gravity = Gravity.CENTER }
        val compactPanelWidth = dp(360) - 2 * dimension(R.dimen.penguin_space_6)
        var compactTypography: Boolean? = null
        val content = showPanel { panelWidth ->
            val compact = panelWidth < compactPanelWidth
            if (compact != compactTypography) {
                compactTypography = compact
                title.setSizeResource(if (compact) R.dimen.penguin_section_title else R.dimen.penguin_title)
                title.letterSpacing = if (compact) -0.025f else -0.03f
                tagline.setSizeResource(if (compact) R.dimen.penguin_small else R.dimen.penguin_body)
                val lineHeight = if (compact) R.dimen.penguin_small_line_height else R.dimen.penguin_body_line_height
                tagline.setLineHeight(dimension(lineHeight))
            }
        }
        val image = ImageView(activity).apply { setImageResource(R.drawable.penguin_remote) }
        val logoSize = dp(104)
        val logoLayout = LinearLayout.LayoutParams(logoSize, logoSize).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        content.addView(image, logoLayout)
        content.addView(title, marginTop(R.dimen.penguin_space_4))
        content.addView(tagline, marginTop(R.dimen.penguin_space_2))
        if (message != null) {
            val notice = label(message, R.dimen.penguin_small, R.color.penguin_danger_foreground).apply {
                gravity = Gravity.CENTER
                background = shape(R.color.penguin_danger_surface, R.dimen.penguin_notice_radius)
                val inset = dimension(R.dimen.penguin_space_3)
                setPadding(inset, inset, inset, inset)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            content.addView(notice, marginTop(R.dimen.penguin_space_3))
        }
        content.addView(button(R.string.sign_in, ButtonVariant.PRIMARY, action), marginTop(R.dimen.penguin_space_5))
    }

    fun unavailable(title: Int, detail: Int, retry: () -> Unit, signOut: () -> Unit) {
        val content = showPanel()
        content.addView(heading(title))
        content.addView(label(detail), marginTop(R.dimen.penguin_space_2))
        content.addView(button(R.string.retry, ButtonVariant.PRIMARY, retry), marginTop(R.dimen.penguin_space_5))
        content.addView(button(R.string.sign_out, ButtonVariant.DANGER, signOut), marginTop(R.dimen.penguin_space_2))
    }

    fun progress(isLogin: Boolean, cancel: () -> Unit) {
        if (isLogin) showLoginHeader(cancel) else bar.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        overlay.visibility = View.VISIBLE
        overlay.removeAllViews()
        val content = column().apply { gravity = Gravity.CENTER }
        val indicator = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(activity.getColor(R.color.penguin_accent))
        }
        content.addView(indicator, LinearLayout.LayoutParams(dp(26), dp(26)))
        val message = label(if (isLogin) R.string.opening_login else R.string.connecting).apply {
            gravity = Gravity.CENTER
        }
        content.addView(message, marginTop(R.dimen.penguin_space_3, width = WRAP))
        overlay.addView(content, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
    }

    fun showLogin(cancel: () -> Unit) {
        showLoginHeader(cancel)
        showPage()
    }

    fun showHarness() {
        bar.visibility = View.GONE
        showPage()
    }

    fun connectionOptions(resume: () -> Unit, reconnect: () -> Unit, signOut: () -> Unit) {
        val content = showPanel()
        val title = heading(R.string.connection_options).apply { gravity = Gravity.CENTER }
        content.addView(title)
        content.addView(button(R.string.resume_harness, ButtonVariant.PRIMARY, resume), marginTop(R.dimen.penguin_space_5))
        content.addView(button(R.string.reconnect, ButtonVariant.SECONDARY, reconnect), marginTop(R.dimen.penguin_space_2))
        content.addView(button(R.string.sign_out, ButtonVariant.DANGER, signOut), marginTop(R.dimen.penguin_space_2))
    }

    private fun showLoginHeader(cancel: () -> Unit) {
        bar.visibility = View.VISIBLE
        bar.removeAllViews()
        val horizontalPadding = dimension(R.dimen.penguin_space_2)
        val cancelButton = button(R.string.cancel, ButtonVariant.GHOST, cancel).apply {
            setPadding(horizontalPadding, paddingTop, horizontalPadding, paddingBottom)
        }
        val cancelTextWidth = ceil(Layout.getDesiredWidth(cancelButton.text, cancelButton.paint)).toInt()
        val sideWidth = maxOf(dp(72), cancelTextWidth + 2 * horizontalPadding)
        val title = label(R.string.sign_in, color = R.color.penguin_foreground).apply {
            typeface = mediumTypeface
            gravity = Gravity.CENTER
        }
        val minTitleWidth = ceil(Layout.getDesiredWidth(title.text, title.paint) / 2).toInt()
        val spacer = Space(activity)
        val header = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val stacked = MeasureSpec.getSize(widthMeasureSpec) - 2 * sideWidth < minTitleWidth
                if (stacked != (orientation == VERTICAL)) {
                    orientation = if (stacked) VERTICAL else HORIZONTAL
                    title.layoutParams = if (stacked) {
                        LayoutParams(MATCH, WRAP).apply {
                            setMargins(horizontalPadding, 0, horizontalPadding, horizontalPadding)
                        }
                    } else {
                        LayoutParams(0, WRAP, 1f)
                    }
                    spacer.visibility = if (stacked) View.GONE else View.VISIBLE
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(cancelButton, LinearLayout.LayoutParams(sideWidth, WRAP).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            })
            addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(spacer, LinearLayout.LayoutParams(sideWidth, 0))
        }
        bar.addView(header, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER_VERTICAL))
    }

    private fun showPage() {
        overlay.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun showPanel(configureForWidth: ((Int) -> Unit)? = null): LinearLayout {
        bar.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        overlay.visibility = View.VISIBLE
        overlay.removeAllViews()
        val scroll = ScrollView(activity).apply { isFillViewport = true }
        val inset = dimension(R.dimen.penguin_space_6)
        val center = FrameLayout(activity).apply { setPadding(inset, inset, inset, inset) }
        val content = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = minOf(MeasureSpec.getSize(widthMeasureSpec), dimension(R.dimen.penguin_panel_max_width))
                configureForWidth?.invoke(width)
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply { orientation = LinearLayout.VERTICAL }
        center.addView(content, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        scroll.addView(center, FrameLayout.LayoutParams(MATCH, WRAP))
        overlay.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        return content
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private val mediumTypeface = Typeface.create(Typeface.DEFAULT, 500, false)

    private fun label(id: Int, size: Int = R.dimen.penguin_body, color: Int = R.color.penguin_muted) = TextView(activity).apply {
        setText(id)
        setSizeResource(size)
        setTextColor(activity.getColor(color))
        if (size == R.dimen.penguin_body) setLineHeight(dimension(R.dimen.penguin_body_line_height))
    }

    private fun TextView.setSizeResource(size: Int) {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, activity.resources.getDimension(size))
    }

    private fun heading(id: Int, prominent: Boolean = false) = label(
        id,
        if (prominent) R.dimen.penguin_title else R.dimen.penguin_section_title,
        R.color.penguin_foreground
    ).apply {
        letterSpacing = if (prominent) -0.03f else -0.025f
        isAccessibilityHeading = true
    }

    private fun button(id: Int, variant: ButtonVariant, action: () -> Unit) = Button(activity).apply {
        setText(id)
        isAllCaps = false
        typeface = mediumTypeface
        letterSpacing = 0f
        setTextSize(TypedValue.COMPLEX_UNIT_PX, activity.resources.getDimension(R.dimen.penguin_body))
        setTextColor(activity.getColor(variant.foreground))
        stateListAnimator = null
        backgroundTintList = null
        background = RippleDrawable(
            ColorStateList.valueOf(activity.getColor(variant.feedback)),
            shape(variant.fill, R.dimen.penguin_control_radius, variant.outline),
            shape(R.color.penguin_surface, R.dimen.penguin_control_radius)
        )
        minimumWidth = 0
        minWidth = 0
        minHeight = dimension(R.dimen.penguin_control_min_height)
        val horizontal = dimension(R.dimen.penguin_space_4)
        val vertical = dimension(R.dimen.penguin_space_2)
        setPadding(horizontal, vertical, horizontal, vertical)
        setOnClickListener { action() }
    }

    private fun shape(fill: Int, radius: Int, outline: Int? = null) = GradientDrawable().apply {
        setColor(activity.getColor(fill))
        cornerRadius = activity.resources.getDimension(radius)
        if (outline != null) setStroke(dimension(R.dimen.penguin_line_width), activity.getColor(outline))
    }

    private fun marginTop(gap: Int, width: Int = MATCH) = LinearLayout.LayoutParams(width, WRAP).apply {
        topMargin = dimension(gap)
    }

    private enum class ButtonVariant(val fill: Int, val foreground: Int, val feedback: Int, val outline: Int? = null) {
        PRIMARY(R.color.penguin_accent, R.color.penguin_accent_foreground, R.color.penguin_accent_feedback),
        SECONDARY(R.color.penguin_surface, R.color.penguin_foreground, R.color.penguin_control_feedback, R.color.penguin_line_emphasis),
        DANGER(R.color.penguin_surface, R.color.penguin_danger_foreground, R.color.penguin_danger_feedback, R.color.penguin_line_emphasis),
        GHOST(android.R.color.transparent, R.color.penguin_muted, R.color.penguin_control_feedback)
    }

    private fun dimension(id: Int) = activity.resources.getDimensionPixelSize(id)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private companion object {
        const val MATCH = -1
        const val WRAP = -2
    }
}
