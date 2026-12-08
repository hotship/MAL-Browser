package com.shixu.minibrowser


import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity

internal object TopGap {
    fun show(activity: AppCompatActivity) {
        val ui = MalUi(activity)
        val content = ui.column()
        val value = ui.label("", 14)
        val sample = ui.label("网页顶部预览", 14, true).apply { background = ui.shape(ui.gray, 12) }
        val slider = SeekBar(activity).apply {
            max = BrowserPrefs.MAX_TOP_GAP
            progress = BrowserPrefs.topGap(activity)
            contentDescription = "网页顶部留白"
        }
        fun update(gap: Int) {
            value.text = "顶部留白   $gap dp"
            sample.setPadding(ui.dp(12), ui.dp(gap + 8), 0, ui.dp(8))

        }
        ui.append(content, ui.label("全屏会自动避开摄像头；这里可设置更大的顶部间距。", 13))
        ui.append(content, value, 8)
        ui.append(content, sample, 8)
        content.addView(slider, LinearLayout.LayoutParams(-1, ui.dp(48)))
        ui.append(content, ui.action("归零").apply { setOnClickListener { slider.progress = 0 } })
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) = update(progress)
            override fun onStartTrackingTouch(view: SeekBar) {}
            override fun onStopTrackingTouch(view: SeekBar) {}
        })
        update(slider.progress)
        MalDialog(activity).setTitle("网页顶部留白").setView(content)
            .setPositiveButton("保存") { _, _ -> BrowserPrefs.setTopGap(activity, slider.progress) }
            .show()
    }
}
