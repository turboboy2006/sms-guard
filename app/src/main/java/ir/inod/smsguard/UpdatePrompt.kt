package ir.inod.smsguard

import android.app.Activity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * پرسش به‌روزرسانی، یک‌بار و بی‌آزار.
 *
 * «یک‌بار» یعنی هر نسخه فقط یک پرسش دارد: رد اول سه روز سکوت، رد دوم آن
 * نسخه را برای همیشه خاموش می‌کند (منطقش در [UpdateChecker.decline] است).
 * «بی‌آزار» یعنی هیچ‌کدام از این‌ها روی مسیر لود شدن پیام‌ها نیست: بررسی در
 * رشتهٔ پس‌زمینه انجام شده و این کلاس فقط زمانی صدا زده می‌شود که فهرست
 * پیام‌ها روی صفحه نشسته باشد.
 */
object UpdatePrompt {

    fun show(activity: Activity, info: UpdateChecker.Info) {
        if (activity.isFinishing || activity.isDestroyed) return
        val label = info.version.removePrefix("v").removePrefix("V")
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_available, label))
            .setMessage(R.string.update_download_question)
            .setNegativeButton(R.string.later) { _, _ ->
                UpdateChecker.decline(activity, info.version)
            }
            .setPositiveButton(R.string.update_now) { _, _ -> download(activity, info) }
            .show()
    }

    private fun download(activity: Activity, info: UpdateChecker.Info) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val caption = TextView(activity).apply {
            text = activity.getString(R.string.update_downloading)
            textSize = 13f
            setTextColor(activity.getColor(R.color.text_muted))
        }
        box.addView(bar, LinearLayout.LayoutParams(-1, -2))
        box.addView(caption, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6) })

        val dialog: AlertDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.update_downloading_title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.show()

        UpdateChecker.downloadAndInstall(
            activity = activity,
            info = info,
            onProgress = { percent ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    bar.progress = percent
                    caption.text = "$percent٪"
                }
            },
            onError = { message ->
                runCatching { dialog.dismiss() }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    android.widget.Toast.makeText(
                        activity,
                        activity.getString(R.string.update_failed, message),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }
}
