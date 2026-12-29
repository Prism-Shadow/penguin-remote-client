package ooo.penguin.remote

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.DynamicDrawableSpan
import android.text.style.ImageSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class RemoteScreen(
    private val activity: Activity,
    private val webView: WebView,
    private val openBrowser: (Uri) -> Unit,
    private val updates: AppUpdateManager,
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
        // Disable the outer edge effect only. Login documents and Harness content can still scroll.
        webView.overScrollMode = View.OVER_SCROLL_NEVER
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
        content.addView(Space(activity), LinearLayout.LayoutParams(MATCH, dimension(R.dimen.penguin_space_3), 1f))
        addMark(content, 104)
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
        content.addView(Space(activity), LinearLayout.LayoutParams(MATCH, dimension(R.dimen.penguin_space_6), 1f))
        content.addView(privacyLink(), LinearLayout.LayoutParams(MATCH, WRAP))
    }

    fun unavailable(title: Int, detail: Int?, sessionConfirmed: Boolean, retry: () -> Unit, signOut: () -> Unit) {
        val content = connectionPanel(title, failed = true)
        if (detail != null) {
            val message = label(detail).apply { gravity = Gravity.CENTER }
            content.addView(message, marginTop(R.dimen.penguin_space_2))
        }
        content.addView(connectionButton(R.string.retry, R.drawable.ic_retry, retry), marginTop(R.dimen.penguin_space_6))
        addAccountActions(content, sessionConfirmed, signOut)
    }

    fun progress(messageId: Int = R.string.connecting, headerTitle: Int = R.string.sign_in, cancel: (() -> Unit)? = null) {
        if (cancel != null) showProgressHeader(headerTitle, cancel) else bar.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        overlay.visibility = View.VISIBLE
        dismissAbout()
        overlay.removeAllViews()
        val content = column().apply { gravity = Gravity.CENTER }
        val indicator = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(activity.getColor(R.color.penguin_accent))
        }
        content.addView(indicator, LinearLayout.LayoutParams(dp(26), dp(26)))
        val message = label(messageId).apply {
            gravity = Gravity.CENTER
        }
        content.addView(message, marginTop(R.dimen.penguin_space_3, width = WRAP))
        overlay.addView(content, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
    }

    fun showLogin(cancel: () -> Unit) {
        showProgressHeader(R.string.sign_in, cancel)
        showPage()
    }

    fun showHarness() {
        bar.visibility = View.GONE
        showPage()
    }

    fun connectionOptions(sessionConfirmed: Boolean, resume: () -> Unit, reconnect: () -> Unit, signOut: () -> Unit) {
        val content = connectionPanel(R.string.connection_options, failed = false)
        content.addView(connectionButton(R.string.resume_harness, R.drawable.ic_continue, resume), marginTop(R.dimen.penguin_space_6))
        content.addView(button(R.string.reconnect, ButtonVariant.SECONDARY, reconnect), marginTop(R.dimen.penguin_space_2))
        addAccountActions(content, sessionConfirmed, signOut)
    }

    private fun addMark(content: LinearLayout, size: Int) {
        val image = ImageView(activity).apply { setImageResource(R.drawable.penguin_remote) }
        content.addView(image, LinearLayout.LayoutParams(dp(size), dp(size)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
    }

    private fun connectionPanel(title: Int, failed: Boolean): LinearLayout {
        val content = showPanel()
        val brand = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            addMark(this, 32)
            val name = label(R.string.app_name, color = R.color.penguin_foreground).apply {
                typeface = mediumTypeface
            }
            addView(name, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginStart = dimension(R.dimen.penguin_space_2)
            })
        }
        val header = FrameLayout(activity)
        // Symmetric margins leave the brand centered even when the name wraps.
        header.addView(brand, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER).apply {
            marginStart = dp(48)
            marginEnd = marginStart
        })
        val info = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_about)
            contentDescription = activity.getString(R.string.about_app)
            background = RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.penguin_control_feedback)), null, null)
            setPadding(0, 0, 0, 0)
            setOnClickListener { showAbout() }
        }
        header.addView(info, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END).apply {
            marginEnd = -dp(5)
        })
        content.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
        content.addView(Space(activity), LinearLayout.LayoutParams(MATCH, dimension(R.dimen.penguin_space_3), 1f))

        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val theme = if (night == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
        val state = if (failed) "failure" else "options"
        val illustration = object : ImageView(activity) {
            // Reserve the artwork's aspect ratio before the first background decode completes.
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = resolveSize(dp(275), widthMeasureSpec)
                val height = (width * 582f / 828f).roundToInt()
                setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
            }
        }
        ConnectionArtwork.bind(illustration, "connection-$state-$theme.png")
        content.addView(illustration, LinearLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        val heading = heading(title).apply { gravity = Gravity.CENTER }
        content.addView(heading, marginTop(R.dimen.penguin_space_3))
        return content
    }

    private fun connectionButton(id: Int, icon: Int, action: () -> Unit) =
        button(id, ButtonVariant.PRIMARY, action).apply {
            val image = activity.getDrawable(icon)!!.mutate()
            image.setTint(currentTextColor)
            val retry = id == R.string.retry
            val glyph = if (retry) {
                val gap = dimension(R.dimen.penguin_space_1)
                val size = dimension(R.dimen.penguin_inline_glyph)
                InsetDrawable(image, 0, 0, gap, 0).apply { setBounds(0, 0, size + gap, size) }
            } else {
                image.apply { setBounds(0, 0, dp(17), dp(17)) }
            }
            val alignment = if (android.os.Build.VERSION.SDK_INT >= 29) DynamicDrawableSpan.ALIGN_CENTER
                else DynamicDrawableSpan.ALIGN_BASELINE
            val title = activity.getString(id)
            contentDescription = title
            text = SpannableString(if (retry) "\uFFFC$title" else "$title  \uFFFC").apply {
                val start = if (retry) 0 else length - 1
                setSpan(ImageSpan(glyph, alignment), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

    private var aboutSheet: Dialog? = null
    private var checkButton: Button? = null

    fun dismissAbout() {
        aboutSheet?.dismiss()
        aboutSheet = null
        checkButton = null
    }

    private fun showAbout() {
        if (aboutSheet != null || activity.isFinishing || activity.isDestroyed) return
        val sheet = Dialog(activity, R.style.Theme_PenguinRemote)
        aboutSheet = sheet
        val panel = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(27), 0, dp(27), dp(33))
            accessibilityPaneTitle = activity.getString(R.string.about_app)
            background = GradientDrawable().apply {
                setColor(activity.getColor(R.color.penguin_surface))
                val radius = dp(25).toFloat()
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            }
        }
        val grip = FrameLayout(activity).apply {
            val bar = View(activity).apply {
                background = shape(R.color.penguin_line_emphasis, R.dimen.penguin_control_radius)
            }
            addView(bar, FrameLayout.LayoutParams(dp(34), dp(4), Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(12)
            })
            contentDescription = activity.getString(R.string.about_close)
            setOnClickListener { sheet.dismiss() }
            var startY = 0f
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> startY = event.rawY
                    MotionEvent.ACTION_MOVE -> panel.translationY = (event.rawY - startY).coerceAtLeast(0f)
                    MotionEvent.ACTION_UP -> {
                        val delta = event.rawY - startY
                        if (delta > dp(40) || kotlin.math.abs(delta) < dp(5)) view.performClick()
                        else panel.animate().translationY(0f).setDuration(150).start()
                    }
                    MotionEvent.ACTION_CANCEL -> panel.translationY = 0f
                }
                true
            }
        }
        panel.addView(grip, LinearLayout.LayoutParams(MATCH, dp(40)))
        addMark(panel, 58)
        panel.addView(label(R.string.app_name, color = R.color.penguin_foreground).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            typeface = mediumTypeface
        }, marginTop(R.dimen.penguin_space_3))
        panel.addView(label(R.string.update_version).apply {
            gravity = Gravity.CENTER
            text = activity.getString(R.string.update_version, updates.version)
            textSize = 14f
        }, marginTop(R.dimen.penguin_space_1))
        val check = button(R.string.update_check, ButtonVariant.PRIMARY) { updates.check(true) }
        checkButton = check
        updateChecking(updates.checking)
        panel.addView(check, marginTop(R.dimen.penguin_space_6))
        sheet.setContentView(ScrollView(activity).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(panel, FrameLayout.LayoutParams(MATCH, WRAP))
        })
        sheet.setCanceledOnTouchOutside(true)
        sheet.setOnDismissListener {
            if (aboutSheet === sheet) {
                aboutSheet = null
                checkButton = null
            }
        }
        sheet.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setLayout(MATCH, WRAP)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.36f)
            setWindowAnimations(android.R.style.Animation_InputMethod)
        }
        sheet.show()
    }

    fun updateChecking(active: Boolean) {
        checkButton?.apply {
            isEnabled = !active
            setText(if (active) R.string.update_checking else R.string.update_check)
        }
    }

    private fun addAccountActions(content: LinearLayout, sessionConfirmed: Boolean, signOut: () -> Unit) {
        content.addView(button(R.string.sign_out, ButtonVariant.GHOST, signOut), marginTop(R.dimen.penguin_space_2))
        content.addView(Space(activity), LinearLayout.LayoutParams(MATCH, dimension(R.dimen.penguin_space_6), 1f))
        val divider = View(activity).apply { setBackgroundResource(R.color.penguin_line) }
        content.addView(divider, LinearLayout.LayoutParams(MATCH, dimension(R.dimen.penguin_line_width)))
        val privacy = privacyLink()
        val separator = View(activity).apply { setBackgroundResource(R.color.penguin_line_emphasis) }
        val delete = button(R.string.delete_account, ButtonVariant.DANGER_LINK) {
            openBrowser(Uri.parse("https://qying.site/account-deletion"))
        }
        val links = object : LinearLayout(activity) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val required = desiredWidth(privacy) + if (sessionConfirmed) desiredWidth(delete) + dp(19) else 0f
                orientation = if (required > MeasureSpec.getSize(widthSpec)) VERTICAL else HORIZONTAL
                separator.visibility = if (orientation == HORIZONTAL) VISIBLE else GONE
                super.onMeasure(widthSpec, heightSpec)
            }

            private fun desiredWidth(button: Button) =
                Layout.getDesiredWidth(button.text, button.paint) + button.paddingLeft + button.paddingRight
        }.apply {
            gravity = Gravity.CENTER
            addView(privacy, LinearLayout.LayoutParams(WRAP, WRAP))
            if (sessionConfirmed) {
                addView(separator, LinearLayout.LayoutParams(dimension(R.dimen.penguin_line_width), dp(13)).apply {
                    marginStart = dimension(R.dimen.penguin_space_2)
                    marginEnd = marginStart
                })
                addView(delete, LinearLayout.LayoutParams(WRAP, WRAP))
            }
        }
        content.addView(links, marginTop(R.dimen.penguin_space_2))
    }

    private fun privacyLink() = button(R.string.privacy_policy, ButtonVariant.GHOST) {
        openBrowser(Uri.parse("https://go.penguin.ooo/privacy/remote"))
    }

    private fun showProgressHeader(titleId: Int, cancel: () -> Unit) {
        bar.visibility = View.VISIBLE
        bar.removeAllViews()
        val horizontalPadding = dimension(R.dimen.penguin_space_2)
        val cancelButton = button(R.string.cancel, ButtonVariant.GHOST, cancel).apply {
            setPadding(horizontalPadding, paddingTop, horizontalPadding, paddingBottom)
        }
        val cancelTextWidth = ceil(Layout.getDesiredWidth(cancelButton.text, cancelButton.paint)).toInt()
        val sideWidth = maxOf(dp(72), cancelTextWidth + 2 * horizontalPadding)
        val title = label(titleId, color = R.color.penguin_foreground).apply {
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
        dismissAbout()
        overlay.removeAllViews()
        webView.visibility = View.VISIBLE
    }

    private fun showPanel(configureForWidth: ((Int) -> Unit)? = null): LinearLayout {
        bar.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        overlay.visibility = View.VISIBLE
        dismissAbout()
        overlay.removeAllViews()
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val inset = dimension(R.dimen.penguin_space_6)
        val vertical = dimension(R.dimen.penguin_space_3)
        val center = FrameLayout(activity).apply { setPadding(inset, vertical, inset, 0) }
        val content = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = minOf(MeasureSpec.getSize(widthMeasureSpec), dimension(R.dimen.penguin_panel_max_width))
                configureForWidth?.invoke(width)
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply { orientation = LinearLayout.VERTICAL }
        center.addView(content, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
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
        val link = id == R.string.privacy_policy || id == R.string.delete_account
        if (link) setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        val horizontal = dimension(if (link) R.dimen.penguin_space_3 else R.dimen.penguin_space_4)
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
        DANGER_LINK(android.R.color.transparent, R.color.penguin_danger_foreground, R.color.penguin_danger_feedback),
        GHOST(android.R.color.transparent, R.color.penguin_muted, R.color.penguin_control_feedback)
    }

    private fun dimension(id: Int) = activity.resources.getDimensionPixelSize(id)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private companion object {
        const val MATCH = -1
        const val WRAP = -2
    }
}

// Shared across screen recreation. Keep at most the options and failure images for one theme.
private object ConnectionArtwork {
    private val cache = LruCache<String, Bitmap>(2)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun bind(view: ImageView, asset: String) {
        cache.get(asset)?.let {
            view.setImageBitmap(it)
            return
        }
        val target = WeakReference(view)
        val assets = view.context.applicationContext.assets
        worker.execute {
            // A previous request may have populated the cache while this one was queued.
            val bitmap = cache.get(asset) ?: assets.open(asset).use {
                BitmapFactory.decodeStream(it)
            }?.also { cache.put(asset, it) } ?: return@execute
            main.post {
                target.get()?.takeIf { it.isAttachedToWindow }?.setImageBitmap(bitmap)
            }
        }
    }
}
