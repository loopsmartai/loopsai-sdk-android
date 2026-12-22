package com.loopsai.chat

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.loopsai.chat.internal.LoopsAIChatRegistry

/**
 * Full-screen host activity for [LoopsAIChat.openAsActivity]. The config + host
 * listener are resolved from the in-process registry by token (they cannot be
 * `Parcelable` — they carry analytics closures), mirroring the iOS VC receiving
 * its config + delegate in-process.
 */
class LoopsAIChatActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_TOKEN = "loopsai_token"

        internal fun start(context: Context, token: String) {
            val intent = Intent(context, LoopsAIChatActivity::class.java).apply {
                putExtra(EXTRA_TOKEN, token)
            }
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val token = intent.getStringExtra(EXTRA_TOKEN)
        // If the config didn't survive process death, the registry is empty —
        // close cleanly rather than crash (the host re-launches).
        if (LoopsAIChatRegistry.config(token) == null) {
            super.onCreate(null)
            finish()
            return
        }
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
        setContentView(R.layout.activity_loopsai_chat)
        applySystemInsets(findViewById(R.id.fragmentContainer))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val fragment = supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? LoopsAIChatFragment
                if (fragment?.hasOpenWebOverlay == true) {
                    fragment.closeOverlays()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (savedInstanceState != null) return

        val fragment = LoopsAIChatFragment.forToken(token!!)
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    private fun applySystemInsets(container: View) {
        ViewCompat.setOnApplyWindowInsetsListener(container) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            target.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(container)
    }
}
