package com.aiandroid.agent.ui

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.aiandroid.agent.R
import com.aiandroid.agent.core.ConfirmationBridge

class ConfirmActionActivity : AppCompatActivity() {

    private var resolved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ConfirmationBridge.attachActivity(this)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.confirm_title)
        val message = intent.getStringExtra(EXTRA_MESSAGE) ?: "Confermi l'azione?"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.confirm_allow) { _, _ -> finishWith(true) }
            .setNegativeButton(R.string.confirm_deny) { _, _ -> finishWith(false) }
            .show()
    }

    private fun finishWith(approved: Boolean) {
        if (!resolved) {
            resolved = true
            ConfirmationBridge.resolve(approved)
        }
        finish()
    }

    override fun onDestroy() {
        if (!resolved) {
            resolved = true
            ConfirmationBridge.resolve(false)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_MESSAGE = "message"
    }
}
