package com.ironlog.scale

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView

/** Explains to Health Connect users what this app does with their data, in Iron Log's colours. */
class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        fun text(t: String, size: Float, color: Int) = TextView(this).apply {
            text = t
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            setPadding(0, 0, 0, pad / 2)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad * 2, pad, pad)
            addView(text("How Iron Log uses Health Connect", 22f, Color.parseColor("#F4EFE4")))
            addView(text(
                "Iron Log only writes to Health Connect. When you weigh yourself on your Bluetooth scale, it saves " +
                    "your weight, body fat, lean mass, bone mass, body water and basal metabolic rate. It does not read " +
                    "anything from Health Connect. Your weigh-ins also go into Iron Log, and to your own Google Drive or " +
                    "GitHub only if you turned on Cloud sync.",
                16f, Color.parseColor("#A49C8C"),
            ))
        })
    }
}
