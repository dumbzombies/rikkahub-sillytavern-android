package me.rerere.workspace

import android.content.Context
import android.content.pm.PackageManager

class TermuxIntentAdapter(
    private val context: Context,
) {
    fun isTermuxInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo("com.termux", 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }
}
