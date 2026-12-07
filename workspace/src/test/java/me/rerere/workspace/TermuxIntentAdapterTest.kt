package me.rerere.workspace

import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.Mockito

class TermuxIntentAdapterTest {
    @Test
    fun returnsFalseWhenNotInstalled() {
        val ctx = Mockito.mock(android.content.Context::class.java)
        Mockito.`when`(ctx.packageManager).thenReturn(
            Mockito.mock(android.content.pm.PackageManager::class.java)
        )
        val pm = ctx.packageManager
        Mockito.`when`(
            pm.getPackageInfo("com.termux", 0)
        ).thenThrow(android.content.pm.PackageManager.NameNotFoundException::class.java)
        val adapter = TermuxIntentAdapter(ctx)
        assertFalse(adapter.isTermuxInstalled())
    }
}
