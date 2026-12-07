package `in`.unsigned.keyboard.panels

import android.content.Context
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import `in`.unsigned.keyboard.R
import `in`.unsigned.keyboard.sign.SignInput
import `in`.unsigned.keyboard.sign.SignStep
import `in`.unsigned.keyboard.theme.KeyboardColorScheme
import kotlin.math.roundToInt

/**
 * Keyboard-height sign language input panel: live on-device camera preview, current recognized
 * sign label, hold-to-commit progress bar, quick space/backspace controls, and camera flip.
 */
internal class SignPanel(
    context: Context,
    private val palette: KeyboardColorScheme,
    private val onFlipCamera: () -> Unit,
    private val onSpace: () -> Unit,
    private val onBackspace: () -> Unit,
    private val onAction: () -> Unit,
    private val onClose: () -> Unit,
    private val onSurfaceChanged: (SurfaceTexture?) -> Unit,
) : LinearLayout(context) {

    private val previewView: TextureView
    private val labelText: TextView
    private val statusText: TextView
    private val holdProgress: ProgressBar
    private val actionButton: TextView
    private val flipButton: TextView
    private var actionVisible = false

    init {
        orientation = VERTICAL
        setBackgroundColor(palette.keyboardBackground)
        val pad = dp(10)
        setPadding(pad, dp(8), pad, dp(8))

        // Top row: camera preview + live recognition readout
        val contentRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        previewView = TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    onSurfaceChanged(surface)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    onSurfaceChanged(null)
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        contentRow.addView(previewView, LayoutParams(dp(120), dp(120)).apply {
            marginEnd = dp(12)
        })

        val readoutCol = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        labelText = TextView(context).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            text = "—"
            maxLines = 1
        }
        statusText = TextView(context).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, dp(6))
            maxLines = 2
        }
        holdProgress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        actionButton = TextView(context).apply {
            setTextColor(palette.textOnAction)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pill(palette.keyAction)
            visibility = GONE
            setOnClickListener { onAction() }
        }
        readoutCol.addView(labelText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        readoutCol.addView(statusText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        readoutCol.addView(holdProgress, LayoutParams(LayoutParams.MATCH_PARENT, dp(8)))
        readoutCol.addView(actionButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        contentRow.addView(readoutCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(contentRow, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom controls: Flip camera, Space, Backspace, Close
        val controls = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        flipButton = chipButton(context.getString(R.string.sign_flip_camera)) { onFlipCamera() }
        val spaceButton = chipButton(context.getString(R.string.sign_space)) { onSpace() }
        val backButton = chipButton(context.getString(R.string.sign_backspace)) { onBackspace() }
        val closeButton = TextView(context).apply {
            text = "✕"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            background = pill(palette.keyFunctional)
            contentDescription = context.getString(R.string.sign_close)
            setOnClickListener { onClose() }
        }
        controls.addView(flipButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        controls.addView(spaceButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        controls.addView(backButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        controls.addView(closeButton, LayoutParams(dp(48), dp(40)))
        addView(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun currentSurfaceTexture(): SurfaceTexture? =
        if (previewView.isAvailable) previewView.surfaceTexture else null

    fun renderState(state: SignInput.State) {
        when (state) {
            SignInput.State.Idle -> {
                statusText.text = ""
                hideAction()
            }
            is SignInput.State.Loading -> {
                labelText.text = "—"
                statusText.text = context.getString(R.string.sign_loading, state.modelName)
                holdProgress.progress = 0
                hideAction()
            }
            is SignInput.State.Active -> {
                statusText.text = context.getString(R.string.sign_active, state.modelName)
                hideAction()
            }
            SignInput.State.NoPermission -> {
                labelText.text = "—"
                statusText.text = context.getString(R.string.sign_permission_needed)
                holdProgress.progress = 0
                showAction(context.getString(R.string.sign_allow_camera))
            }
            SignInput.State.NoModel -> {
                labelText.text = "—"
                statusText.text = context.getString(R.string.sign_no_model)
                holdProgress.progress = 0
                showAction(context.getString(R.string.sign_open_settings))
            }
            is SignInput.State.Error -> {
                labelText.text = "—"
                statusText.text = state.message
                holdProgress.progress = 0
                hideAction()
            }
        }
    }

    fun renderStep(step: SignStep) {
        labelText.text = step.displayLabel ?: "—"
        holdProgress.progress = (step.holdProgress * 100f).roundToInt().coerceIn(0, 100)
        if (step.displayLabel != null && !actionVisible) {
            val pct = (step.confidence * 100f).roundToInt().coerceIn(0, 100)
            statusText.text = context.getString(R.string.sign_confidence_readout, pct)
        }
    }

    private fun showAction(label: String) {
        actionVisible = true
        actionButton.text = label
        actionButton.visibility = View.VISIBLE
    }

    private fun hideAction() {
        actionVisible = false
        actionButton.visibility = View.GONE
    }

    private fun chipButton(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextColor(palette.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        background = pill(palette.keyFunctional)
        setOnClickListener { onClick() }
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(10).toFloat()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
