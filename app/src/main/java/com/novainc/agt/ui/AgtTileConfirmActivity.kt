package com.novainc.agt.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.novainc.agt.R
import com.novainc.agt.core.AgtService
import com.novainc.agt.core.AgtTilePolicy

/**
 * Hold to stop landing screen for the Control Center tile,
 * also used by the Home stop button so app and tile share one
 * confirm surface. Opening this screen changes nothing.
 * Cancel, back, and dismissal stop nothing. Only the explicit
 * Stop AGT tap stops the host.
 */
class AgtTileConfirmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render()
    }

    private fun render() {
        val running = AgtService.running.value
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val title = TextView(this).apply {
            text = getString(
                if (running) R.string.tile_stop_title else R.string.tile_stopped_title
            )
            textSize = 22f
        }
        val body = TextView(this).apply {
            text = getString(
                if (running) R.string.tile_stop_body else R.string.tile_stopped_body
            )
            textSize = 16f
            setPadding(0, pad / 2, 0, pad)
        }
        root.addView(title)
        root.addView(body)
        if (running) {
            root.addView(Button(this).apply {
                text = getString(R.string.tile_keep_running)
                setOnClickListener { finish() }
            })
            root.addView(Button(this).apply {
                text = getString(R.string.tile_stop_confirm)
                setOnClickListener {
                    if (AgtTilePolicy.confirmStop(
                            explicitConfirm = true,
                            actualRunning = AgtService.running.value
                        )
                    ) {
                        AgtService.stopByOwner(applicationContext)
                    }
                    finish()
                }
            })
        } else {
            root.addView(Button(this).apply {
                text = getString(R.string.tile_start)
                setOnClickListener {
                    AgtService.startByOwner(applicationContext)
                    finish()
                }
            })
            root.addView(Button(this).apply {
                text = getString(R.string.tile_close)
                setOnClickListener { finish() }
            })
        }
        setContentView(root)
    }
}
