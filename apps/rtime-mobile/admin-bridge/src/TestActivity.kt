// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class TestActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(50, 130, 50, 80) }
        val label = TextView(this).apply { text = "远控测试页 · 尚未点击"; textSize = 24f }
        val input = EditText(this).apply { hint = "远控输入测试"; isSingleLine = true }
        var clicks = 0
        panel.addView(label)
        panel.addView(Button(this).apply { text = "测试按钮"; setOnClickListener { clicks++; label.text = "远控测试页 · 已点击 $clicks 次" } })
        panel.addView(input)
        panel.addView(Button(this).apply { text = "返回远控首页"; setOnClickListener { finish() } })
        setContentView(panel)
    }
}
